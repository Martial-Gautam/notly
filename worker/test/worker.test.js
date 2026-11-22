import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import worker, { validate, telegramText, safeEqual, LIMITS } from "../src/index.js";

// Minimal D1 over node:sqlite with the real schema, so UNIQUE / INSERT OR IGNORE behave as in production.
function d1() {
  const db = new DatabaseSync(":memory:");
  db.exec(readFileSync(new URL("../schema.sql", import.meta.url), "utf8"));
  const stmt = (sql, args = []) => ({
    bind: (...a) => stmt(sql, a),
    run: async () => db.prepare(sql).run(...args),
    all: async () => ({ results: db.prepare(sql).all(...args) }),
    first: async () => db.prepare(sql).get(...args) ?? null,
  });
  const batch = async (stmts) => { db.exec("BEGIN"); try { const r = []; for (const st of stmts) r.push(await st.run()); db.exec("COMMIT"); return r; } catch (e) { db.exec("ROLLBACK"); throw e; } };
  return { prepare: (sql) => stmt(sql), batch, raw: db };
}

const DEFAULT_LIMITS = { ...LIMITS };
let env, ctx, sent, groqReply, ytCalls;
const CATS = [{ id: "food.recipes", path: "Food & Cooking › Recipes" }, { id: "tech.ai.ml", path: "Technology › AI › Machine Learning" }];

beforeEach(() => {
  Object.assign(LIMITS, DEFAULT_LIMITS);
  env = {
    DB: d1(), TG_SECRET: "tg-secret", TG_BOT_TOKEN: "bot", TG_BOT_USERNAME: "notly_bot", YOUTUBE_API_KEY: "yt-key",
    GROQ_API_KEY: "gk", GROQ_MODEL: "openai/gpt-oss-20b", CF_MODEL: "@cf/meta/llama-3.1-8b-instruct-fp8",
    AI: { run: async () => ({ response: '{"categories":[{"id":"food.recipes","confidence":0.7}],"tags":["paneer"]}' }) },
  };
  ctx = { waitUntil: (p) => p };
  sent = [];
  ytCalls = [];
  groqReply = () => new Response(JSON.stringify({ choices: [{ message: { content: '{"categories":[{"id":"tech.ai.ml","confidence":0.9}],"tags":["ml"]}' } }] }));
  globalThis.fetch = async (url, init) => {
    if (String(url).includes("api.telegram.org")) { sent.push(JSON.parse(init.body)); return new Response("{}"); }
    if (String(url).includes("api.groq.com")) return groqReply();
    if (String(url).includes("googleapis.com")) { ytCalls.push(String(url)); return new Response('{"items":[{"snippet":{"title":"T","channelId":"UC1"}}]}'); }
    throw new Error("unexpected fetch " + url);
  };
});

const call = (method, path, { body, headers = {} } = {}) =>
  worker.fetch(new Request("https://w.example" + path, { method, headers, body: body && JSON.stringify(body) }), env, ctx);
const register = async (ip = "1.2.3.4") => {
  const r = await (await call("POST", "/register", { headers: { "cf-connecting-ip": ip } })).json();
  return { ...r, auth: { authorization: `Bearer ${r.token}` } };
};
const tg = (update) => call("POST", "/telegram", { body: update, headers: { "x-telegram-bot-api-secret-token": "tg-secret" } });
const msg = (update_id, chatId, text, extra = {}) => ({ update_id, message: { chat: { id: chatId }, text, ...extra } });
const inbox = async (dev) => (await (await call("GET", "/inbox", { headers: dev.auth })).json()).items;
const link = async (dev, chatId, updateId = 1) => {
  const { url } = await (await call("POST", "/telegram/link", { headers: dev.auth })).json();
  await tg(msg(updateId, chatId, "/start " + new URL(url).searchParams.get("start")));
  return url;
};

test("register gives each install its own token; phone endpoints need one", async () => {
  const a = await register(), b = await register();
  assert.ok(a.token && a.save_token && a.token !== b.token);
  assert.equal((await call("GET", "/inbox")).status, 401);
  assert.equal((await call("GET", "/inbox", { headers: { authorization: "Bearer nope" } })).status, 401);
  assert.equal((await call("GET", "/inbox", { headers: a.auth })).status, 200);
  // Only hashes are stored.
  assert.ok(!JSON.stringify(env.DB.raw.prepare("SELECT * FROM devices").all()).includes(a.token));
});

test("register is rate-limited per IP", async () => {
  LIMITS.registerPerIp = 2;
  await register("9.9.9.9"); await register("9.9.9.9");
  assert.equal((await call("POST", "/register", { headers: { "cf-connecting-ip": "9.9.9.9" } })).status, 429);
  assert.ok((await register("8.8.8.8")).token);
  // IPv6 addresses in one /64 count as one.
  await register("2001:db8:1:2::1"); await register("2001:db8:1:2::2");
  assert.equal((await call("POST", "/register", { headers: { "cf-connecting-ip": "2001:db8:1:2:abcd::9" } })).status, 429);
  LIMITS.registerPerIp = 100; LIMITS.allRegister = 5; // 5 registered so far
  assert.equal((await call("POST", "/register", { headers: { "cf-connecting-ip": "7.7.7.7" } })).status, 429); // overall cap
});

test("saves are capped per device per day", async () => {
  LIMITS.save = 1;
  const a = await register();
  await link(a, 42, 1);
  await tg(msg(2, 42, "https://a.com/1"));
  await tg(msg(3, 42, "https://a.com/2"));
  assert.equal((await inbox(a)).length, 1);
  assert.equal((await call("GET", `/save?t=${a.save_token}&url=https://a.com/3`)).status, 429);
});

test("health is public and shows only on/off", async () => {
  assert.deepEqual(await (await call("GET", "/health")).json(), { ok: true, groq: true, youtube: true, telegram: true });
});

test("telegram: wrong secret header is rejected", async () => {
  const r = await call("POST", "/telegram", { body: msg(1, 5, "hi"), headers: { "x-telegram-bot-api-secret-token": "x" } });
  assert.equal(r.status, 401);
});

test("telegram: link code connects a chat to one device, once", async () => {
  const a = await register(), b = await register();
  const url = await link(a, 42, 1);
  assert.match(url, /^https:\/\/t\.me\/notly_bot\?start=[0-9a-f]{32}$/);
  assert.ok(!url.includes(a.token));
  await tg(msg(2, 999, "/start " + new URL(url).searchParams.get("start"))); // reused code: no link
  await tg(msg(3, 42, "https://youtu.be/dQw4w9WgXcQ"));
  await tg(msg(4, 999, "https://evil.example"));
  assert.deepEqual((await inbox(a)).map((i) => i.text), ["https://youtu.be/dQw4w9WgXcQ"]);
  assert.equal((await inbox(b)).length, 0);
  assert.ok(sent.some((m) => m.chat_id === "999" && m.text.includes("Connect Telegram")));
});

test("telegram: expired code is ignored, unlinked chats get 200", async () => {
  const a = await register();
  const { url } = await (await call("POST", "/telegram/link", { headers: a.auth })).json();
  env.DB.raw.exec("UPDATE devices SET link_expires = 0");
  assert.equal((await tg(msg(1, 42, "/start " + new URL(url).searchParams.get("start")))).status, 200);
  assert.equal((await tg(msg(2, 42, "https://a.com"))).status, 200);
  assert.equal((await inbox(a)).length, 0);
});

test("telegram: relinking moves the chat to the new device", async () => {
  const a = await register(), b = await register();
  await link(a, 42, 1);
  await link(b, 42, 2);
  await tg(msg(3, 42, "https://a.com/x"));
  assert.equal((await inbox(a)).length, 0);
  assert.equal((await inbox(b)).length, 1);
});

test("telegram: repeated delivery of one update makes one row", async () => {
  const a = await register();
  await link(a, 42);
  await tg(msg(7, 42, "https://a.com/x"));
  await tg(msg(7, 42, "https://a.com/x"));
  assert.equal((await inbox(a)).length, 1);
  assert.ok(sent.some((m) => m.text === "Saved"));
});

test("telegram: hidden text_link urls are kept", () => {
  const text = telegramText({ text: "Great read", entities: [{ type: "text_link", offset: 0, length: 10, url: "https://blog.example/post" }] });
  assert.equal(text, "Great read\nhttps://blog.example/post");
});

test("inbox: each device sees and acks only its own rows", async () => {
  const a = await register(), b = await register();
  await link(a, 42, 1);
  await tg(msg(2, 42, "one"));
  await tg(msg(3, 42, "two"));
  const [first] = await inbox(a);
  await call("POST", "/inbox/ack", { body: { ids: [first.id] }, headers: b.auth }); // not b's row
  assert.equal((await inbox(a)).length, 2);
  await call("POST", "/inbox/ack", { body: { ids: [first.id] }, headers: a.auth });
  assert.deepEqual((await inbox(a)).map((i) => i.text), ["two"]);
});

test("bookmarklet: per-device write-only token, url required, title escaped", async () => {
  const a = await register(), b = await register();
  assert.equal((await call("GET", "/save?t=wrong&url=https://a.com")).status, 401);
  assert.equal((await call("GET", "/save?url=https://a.com")).status, 401);
  assert.equal((await call("GET", `/save?t=${a.save_token}&url=javascript:alert(1)`)).status, 400);
  const r = await call("GET", `/save?t=${a.save_token}&url=` + encodeURIComponent("https://a.com/p") + "&title=" + encodeURIComponent("<script>x</script>"));
  assert.equal(r.status, 200);
  const html = await r.text();
  assert.ok(html.includes("&lt;script&gt;x&lt;/script&gt;"));
  assert.ok(!html.includes("<script>x</script>"));
  assert.equal((await call("GET", "/inbox", { headers: { authorization: `Bearer ${a.save_token}` } })).status, 401);
  assert.equal((await inbox(a))[0].source, "bookmarklet");
  assert.equal((await inbox(b)).length, 0);
});

test("classify: groq answer is validated and returned", async () => {
  const a = await register();
  const r = await (await call("POST", "/classify", { body: { text: "neural nets", categories: CATS }, headers: a.auth })).json();
  assert.equal(r.origin, "groq");
  assert.deepEqual(r.categories, [{ id: "tech.ai.ml", confidence: 0.9 }]);
});

test("classify: groq 429 falls back to Workers AI", async () => {
  const a = await register();
  groqReply = () => new Response("rate limited", { status: 429 });
  const r = await (await call("POST", "/classify", { body: { text: "paneer", categories: CATS }, headers: a.auth })).json();
  assert.equal(r.origin, "workers-ai");
  assert.equal(r.categories[0].id, "food.recipes");
});

test("classify: groq junk or invented ids fall back too", async () => {
  const a = await register();
  groqReply = () => new Response(JSON.stringify({ choices: [{ message: { content: '{"categories":[{"id":"made.up","confidence":1}]}' } }] }));
  const r = await (await call("POST", "/classify", { body: { text: "paneer", categories: CATS }, headers: a.auth })).json();
  assert.equal(r.origin, "workers-ai");
});

test("classify: both down returns empty, not an error", async () => {
  const a = await register();
  groqReply = () => new Response("down", { status: 503 });
  env.AI.run = async () => { throw new Error("ai down"); };
  const r = await (await call("POST", "/classify", { body: { text: "x", categories: CATS }, headers: a.auth })).json();
  assert.deepEqual(r, { categories: [], tags: [], origin: "none" });
});

test("classify: daily limits per device and overall", async () => {
  LIMITS.classify = 1; LIMITS.allClassify = 2;
  const a = await register(), b = await register(), c = await register();
  const go = (d) => call("POST", "/classify", { body: { text: "x", categories: CATS }, headers: d.auth });
  assert.equal((await go(a)).status, 200);
  assert.equal((await go(a)).status, 429); // a's own limit
  assert.equal((await go(b)).status, 200);
  assert.equal((await go(c)).status, 429); // everyone's limit
});

test("youtube: proxied with the server's key, which never reaches the phone", async () => {
  const a = await register();
  const r = await call("GET", "/youtube?id=dQw4w9WgXcQ", { headers: a.auth });
  assert.equal(r.status, 200);
  const body = await r.text();
  assert.equal(JSON.parse(body).items[0].snippet.channelId, "UC1");
  assert.ok(!body.includes("yt-key"));
  assert.ok(ytCalls[0].includes("key=yt-key") && ytCalls[0].includes("id=dQw4w9WgXcQ"));
  assert.equal((await call("GET", "/youtube?id=../../x", { headers: a.auth })).status, 400);
  assert.equal((await call("GET", "/youtube?id=dQw4w9WgXcQ")).status, 401);
  delete env.YOUTUBE_API_KEY;
  assert.equal((await call("GET", "/youtube?id=dQw4w9WgXcQ", { headers: a.auth })).status, 503);
});

test("youtube: daily limit", async () => {
  LIMITS.youtube = 1;
  const a = await register();
  assert.equal((await call("GET", "/youtube?id=dQw4w9WgXcQ", { headers: a.auth })).status, 200);
  assert.equal((await call("GET", "/youtube?id=dQw4w9WgXcQ", { headers: a.auth })).status, 429);
});

test("validate: clamps, caps and parses loosely", () => {
  const r = validate('Sure! {"categories":[{"id":"a","confidence":7},{"id":"b","confidence":-1},{"id":"c"}],"tags":["1","2","3","4","5","6"]}', ["a", "b", "c"]);
  assert.deepEqual(r.categories, [{ id: "a", confidence: 1 }, { id: "b", confidence: 0 }]);
  assert.equal(r.tags.length, 5);
  assert.equal(validate("no json here", ["a"]), null);
  assert.equal(validate('{"categories":[{"id":"a","confidence":0.8},{"id":"a","confidence":0.8}]}', ["a"]).categories.length, 1);
});

test("safeEqual", () => {
  assert.ok(safeEqual("abc", "abc"));
  assert.ok(!safeEqual("abc", "abd"));
  assert.ok(!safeEqual("", ""));
  assert.ok(!safeEqual("abc", undefined));
});

test("instagram spike: verify token and HMAC signature checked", async () => {
  env.IG_VERIFY_TOKEN = "vt"; env.IG_APP_SECRET = "s3";
  assert.equal(await (await call("GET", "/ig?hub.mode=subscribe&hub.verify_token=vt&hub.challenge=42")).text(), "42");
  assert.equal((await call("GET", "/ig?hub.mode=subscribe&hub.verify_token=no&hub.challenge=42")).status, 403);
  const body = '{"entry":[]}';
  const { createHmac } = await import("node:crypto");
  const sig = "sha256=" + createHmac("sha256", "s3").update(body).digest("hex");
  const post = (s) => worker.fetch(new Request("https://w.example/ig", { method: "POST", body, headers: { "x-hub-signature-256": s } }), env, ctx);
  assert.equal((await post(sig)).status, 200);
  assert.equal((await post("sha256=bad")).status, 401);
});
