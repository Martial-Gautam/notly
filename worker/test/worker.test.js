import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import worker, { validate, validateChat, telegramText, safeEqual, LIMITS, instagramEvents } from "../src/index.js";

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

test("chat: answers with only the ids the phone sent; limit applies", async () => {
  const a = await register();
  groqReply = () => new Response(JSON.stringify({ choices: [{ message: { content: '{"answer":"Your paneer reel is here.","ids":["i2","made-up","i2"]}' } }] }));
  const body = { question: "paneer reel", items: [{ id: "i1", platform: "youtube", title: "LLMs" }, { id: "i2", platform: "instagram", title: "Paneer", text: "dhaba style" }] };
  const r = await (await call("POST", "/chat", { body, headers: a.auth })).json();
  assert.deepEqual(r, { answer: "Your paneer reel is here.", ids: ["i2"], origin: "groq" });
  assert.equal((await call("POST", "/chat", { body })).status, 401);
  LIMITS.chat = 1;
  assert.equal((await call("POST", "/chat", { body, headers: a.auth })).status, 429);
});

test("chat: junk from both models returns an empty answer, not an error", async () => {
  const a = await register();
  groqReply = () => new Response("down", { status: 503 });
  env.AI.run = async () => ({ response: "no json" });
  const r = await (await call("POST", "/chat", { body: { question: "x", items: [] }, headers: a.auth })).json();
  assert.deepEqual(r, { answer: "", ids: [], origin: "none" });
  assert.equal(validateChat('{"answer":"  ","ids":[]}', []), null);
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

// The Instagram payload below is the ASSUMED shape (see instagramEvents); the spike confirms it.
const igMsg = (sender, message) => ({ object: "instagram", entry: [{ id: "notly", messaging: [{ sender: { id: sender }, recipient: { id: "notly" }, message }] }] });
const igLink = async (dev, sender) => {
  const r = await (await call("POST", "/instagram/link", { headers: dev.auth })).json();
  await instagramEvents(igMsg(sender, { mid: "m-link", text: `here: ${r.code.toLowerCase()}` }), env);
  return r;
};

test("instagram: link code by DM connects the sender to one device", async () => {
  env.IG_USERNAME = "notly.saves";
  const a = await register(), b = await register();
  assert.equal((await (await call("GET", "/instagram/status", { headers: a.auth })).json()).linked, false);
  const r = await igLink(a, "igsid-1");
  assert.match(r.code, /^NOTLY-[A-HJ-NP-Z2-9]{8}$/);
  assert.equal(r.url, "https://ig.me/m/notly.saves");
  assert.equal((await (await call("GET", "/instagram/status", { headers: a.auth })).json()).linked, true);
  assert.equal((await (await call("GET", "/instagram/status", { headers: b.auth })).json()).linked, false);
  await instagramEvents(igMsg("igsid-1", { mid: "m2", text: `again ${r.code}` }), env); // code is single-use
  const r2 = await (await call("POST", "/instagram/link", { headers: b.auth })).json(); // changes[] shape links too
  await instagramEvents({ object: "instagram", entry: [{ id: "notly", changes: [{ field: "messages", value: { sender: { id: "igsid-2" }, recipient: { id: "notly" }, message: { mid: "m9", text: r2.code } } }] }] }, env);
  assert.equal((await (await call("GET", "/instagram/status", { headers: b.auth })).json()).linked, true);
  delete env.IG_USERNAME;
  assert.equal((await call("POST", "/instagram/link", { headers: a.auth })).status, 503);
});

test("instagram: shared Reels land in the linked phone's inbox with caption; captionless never empty", async () => {
  env.IG_USERNAME = "notly.saves";
  const a = await register();
  await igLink(a, "igsid-1");
  await instagramEvents(igMsg("igsid-1", { mid: "m3", attachments: [{ type: "ig_reel", payload: { reel_video_id: "111", title: "Dhaba paneer #recipe", url: "https://lookaside.example/x" } }] }), env);
  await instagramEvents(igMsg("igsid-1", { mid: "m4", attachments: [{ type: "ig_reel", payload: { reel_video_id: "222" } }] }), env);
  await instagramEvents(igMsg("igsid-1", { mid: "m5", attachments: [{ type: "ig_reel", payload: { reel_video_id: "111", title: "Dhaba paneer #recipe" } }] }), env); // same reel again
  await instagramEvents(igMsg("igsid-1", { mid: "m6", is_echo: true, text: "our own message" }), env);
  await instagramEvents(igMsg("stranger", { mid: "m7", text: "https://www.instagram.com/reel/abc/" }), env);
  const items = await inbox(a);
  assert.deepEqual(items.map((i) => [i.source, i.external_id, i.text, i.title]), [
    ["instagram", `ig:1:111`, "Dhaba paneer #recipe", "Instagram Reel"],
    ["instagram", `ig:1:222`, "Instagram Reel without a caption", "Instagram Reel"],
  ]);
});

test("instagram: two people sharing the same Reel each get it; codes can't be guessed or crossed", async () => {
  env.IG_USERNAME = "notly.saves";
  const a = await register(), b = await register();
  await igLink(a, "igsid-a"); await igLink(b, "igsid-b");
  const reel = { type: "ig_reel", payload: { reel_video_id: "777", title: "Goa cafés" } };
  await instagramEvents(igMsg("igsid-a", { mid: "a1", attachments: [reel] }), env);
  await instagramEvents(igMsg("igsid-b", { mid: "b1", attachments: [reel] }), env);
  assert.equal((await inbox(a)).length, 1);
  assert.equal((await inbox(b)).length, 1);
  // An Instagram code can't be redeemed through the Telegram bot.
  const c = await register();
  const { code } = await (await call("POST", "/instagram/link", { headers: c.auth })).json();
  await tg(msg(50, 4242, "/start " + code.slice(6)));
  await tg(msg(51, 4242, "https://a.com"));
  assert.equal((await inbox(c)).length, 0);
  assert.deepEqual(await (await call("GET", "/instagram/status", { headers: c.auth })).json(), { linked: false, pending: true });
  // Guessing is capped per sender.
  LIMITS.linkTries = 2;
  for (const g of ["AAAAAAAA", "BBBBBBBB", code.slice(6)]) await instagramEvents(igMsg("guesser", { mid: g, text: `NOTLY-${g}` }), env);
  assert.equal((await (await call("GET", "/instagram/status", { headers: c.auth })).json()).linked, false);
});

test("instagram: a database error is not swallowed, so Meta redelivers", async () => {
  env.IG_APP_SECRET = "s3";
  const { createHmac } = await import("node:crypto");
  const body = JSON.stringify(igMsg("x", { mid: "m", text: "hi" }));
  const sig = "sha256=" + createHmac("sha256", "s3").update(body).digest("hex");
  env.DB.prepare = () => { throw new Error("D1 down"); };
  const r = await worker.fetch(new Request("https://w.example/ig", { method: "POST", body, headers: { "x-hub-signature-256": sig } }), env, ctx);
  assert.equal(r.status, 500);
});

test("instagram: webhook needs a valid signature and always answers 200 after it", async () => {
  env.IG_APP_SECRET = "s3";
  const { createHmac } = await import("node:crypto");
  const body = "{not json";
  const sig = "sha256=" + createHmac("sha256", "s3").update(body).digest("hex");
  const r = await worker.fetch(new Request("https://w.example/ig", { method: "POST", body, headers: { "x-hub-signature-256": sig } }), env, ctx);
  assert.equal(r.status, 200);
});

test("migration adds ig_user_id to a database made before Instagram", () => {
  const db = new DatabaseSync(":memory:");
  db.exec("CREATE TABLE devices (id INTEGER PRIMARY KEY AUTOINCREMENT, token_hash TEXT NOT NULL UNIQUE, save_hash TEXT NOT NULL UNIQUE, tg_chat_id TEXT UNIQUE, link_code TEXT UNIQUE, link_expires INTEGER, created_at INTEGER NOT NULL)");
  db.exec("INSERT INTO devices (token_hash, save_hash, created_at) VALUES ('t', 's', 1)");
  db.exec(readFileSync(new URL("../migrations/0002_instagram.sql", import.meta.url), "utf8"));
  db.exec("UPDATE devices SET ig_user_id = 'x' WHERE id = 1");
  assert.throws(() => db.exec("INSERT INTO devices (token_hash, save_hash, created_at, ig_user_id) VALUES ('t2', 's2', 1, 'x')"));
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

test("transcribe: raw audio in, Whisper text out; music-only Reels give empty text; auth, size and cap enforced", async () => {
  const a = await register();
  let got, reply;
  env.AI = { run: async (model, input) => { got = { model, input }; return reply; } };
  const seg = (avg_logprob, compression_ratio) => ({ avg_logprob, compression_ratio, no_speech_prob: 0 });
  const post = (bytes, headers = a.auth) => worker.fetch(new Request("https://w.example/transcribe", { method: "POST", headers, body: bytes }), env, ctx);
  assert.equal((await post(new Uint8Array([1, 2, 3]), {})).status, 401);

  // The three Reels measured on 2026-12-06 (segment averages).
  reply = { text: " What's your age? 81 I'm 20 ", transcription_info: { language: "en", language_probability: 0.92 }, segments: [seg(-0.45, 1.08)] };
  let r = await (await post(new Uint8Array([104, 105]))).json();
  assert.equal(r.text, "What's your age? 81 I'm 20");
  assert.equal(r.language, "en");
  assert.equal(got.model, "@cf/openai/whisper-large-v3-turbo");
  assert.equal(got.input.audio, "aGk="); // base64 of "hi"
  reply = { text: "எனக்காக யோ சிக்க குயிரா இற்கு", transcription_info: { language: "ta" }, segments: [seg(-0.86, 2.2)] };
  assert.deepEqual(await (await post(new Uint8Array([1]))).json(), { text: "", language: null, stats: { logprob: -0.86, compression: 2.2, langP: null } });
  reply = { text: "Oh Oh Oh Oh", transcription_info: { language: "en" }, segments: [seg(-1.13, 0.85)] };
  assert.equal((await (await post(new Uint8Array([1]))).json()).text, "");

  assert.equal((await post(new Uint8Array(0))).status, 413);
  assert.equal((await post(new Uint8Array(4_000_001))).status, 413);
  LIMITS.transcribe = 5; // 5 calls above reached the cap check (the 413s count too)
  assert.equal((await post(new Uint8Array([1]))).status, 429);
});
