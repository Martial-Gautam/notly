import { test, beforeEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import worker, { validate, telegramText, safeEqual } from "../src/index.js";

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
  return { prepare: (sql) => stmt(sql), raw: db };
}

let env, ctx, sent, groqReply;
const CATS = [{ id: "food.recipes", path: "Food & Cooking › Recipes" }, { id: "tech.ai.ml", path: "Technology › AI › Machine Learning" }];

beforeEach(() => {
  env = {
    DB: d1(), APP_TOKEN: "app-secret", SAVE_TOKEN: "save-secret", TG_SECRET: "tg-secret", TG_SETUP_CODE: "code123",
    TG_BOT_TOKEN: "bot", GROQ_API_KEY: "gk", GROQ_MODEL: "openai/gpt-oss-20b", CF_MODEL: "@cf/meta/llama-3.1-8b-instruct-fp8",
    AI: { run: async () => ({ response: '{"categories":[{"id":"food.recipes","confidence":0.7}],"tags":["paneer"]}' }) },
  };
  ctx = { waitUntil: (p) => p };
  sent = [];
  groqReply = () => new Response(JSON.stringify({ choices: [{ message: { content: '{"categories":[{"id":"tech.ai.ml","confidence":0.9}],"tags":["ml"]}' } }] }));
  globalThis.fetch = async (url, init) => {
    if (String(url).includes("api.telegram.org")) { sent.push(JSON.parse(init.body)); return new Response("{}"); }
    if (String(url).includes("api.groq.com")) return groqReply();
    throw new Error("unexpected fetch " + url);
  };
});

const call = (method, path, { body, headers = {} } = {}) =>
  worker.fetch(new Request("https://w.example" + path, { method, headers, body: body && JSON.stringify(body) }), env, ctx);
const auth = { authorization: "Bearer app-secret" };
const tg = (update) => call("POST", "/telegram", { body: update, headers: { "x-telegram-bot-api-secret-token": "tg-secret" } });
const msg = (update_id, chatId, text, extra = {}) => ({ update_id, message: { chat: { id: chatId }, text, ...extra } });
const inbox = async () => (await (await call("GET", "/inbox", { headers: auth })).json()).items;

test("phone endpoints need the app token", async () => {
  assert.equal((await call("GET", "/inbox")).status, 401);
  assert.equal((await call("GET", "/inbox", { headers: { authorization: "Bearer nope" } })).status, 401);
  assert.equal((await call("GET", "/health", { headers: auth })).status, 200);
});

test("telegram: wrong secret header is rejected", async () => {
  const r = await call("POST", "/telegram", { body: msg(1, 5, "hi"), headers: { "x-telegram-bot-api-secret-token": "x" } });
  assert.equal(r.status, 401);
});

test("telegram: /start needs the setup code; strangers are ignored with 200 (acceptance #13)", async () => {
  assert.equal((await tg(msg(1, 999, "/start"))).status, 200);              // no code: no claim
  assert.equal((await tg(msg(2, 999, "https://a.com"))).status, 200);       // not owner: dropped, but 200
  assert.equal((await inbox()).length, 0);
  await tg(msg(3, 42, "/start code123"));                                    // owner claims
  await tg(msg(4, 999, "/start code123"));                                   // second claim ignored
  await tg(msg(5, 999, "https://evil.example"));
  await tg(msg(6, 42, "https://youtu.be/dQw4w9WgXcQ"));
  const items = await inbox();
  assert.deepEqual(items.map((i) => i.text), ["https://youtu.be/dQw4w9WgXcQ"]);
});

test("telegram: repeated delivery of one update makes one row (acceptance #13)", async () => {
  await tg(msg(1, 42, "/start code123"));
  await tg(msg(7, 42, "https://a.com/x"));
  await tg(msg(7, 42, "https://a.com/x"));
  assert.equal((await inbox()).length, 1);
  assert.ok(sent.some((m) => m.text === "Saved"));
});

test("telegram: hidden text_link urls are kept", () => {
  const text = telegramText({ text: "Great read", entities: [{ type: "text_link", offset: 0, length: 10, url: "https://blog.example/post" }] });
  assert.equal(text, "Great read\nhttps://blog.example/post");
});

test("inbox ack deletes rows", async () => {
  await tg(msg(1, 42, "/start code123"));
  await tg(msg(2, 42, "one"));
  await tg(msg(3, 42, "two"));
  const items = await inbox();
  await call("POST", "/inbox/ack", { body: { ids: [items[0].id] }, headers: auth });
  assert.deepEqual((await inbox()).map((i) => i.text), ["two"]);
});

test("bookmarklet: write-only token, url required, title escaped", async () => {
  assert.equal((await call("GET", "/save?t=wrong&url=https://a.com")).status, 401);
  assert.equal((await call("GET", "/save?t=save-secret&url=javascript:alert(1)")).status, 400);
  const r = await call("GET", "/save?t=save-secret&url=" + encodeURIComponent("https://a.com/p") + "&title=" + encodeURIComponent("<script>x</script>"));
  assert.equal(r.status, 200);
  const html = await r.text();
  assert.ok(html.includes("&lt;script&gt;x&lt;/script&gt;"));
  assert.ok(!html.includes("<script>x</script>"));
  // The save token can't read the inbox.
  assert.equal((await call("GET", "/inbox", { headers: { authorization: "Bearer save-secret" } })).status, 401);
  assert.equal((await inbox())[0].source, "bookmarklet");
});

test("classify: groq answer is validated and returned", async () => {
  const r = await (await call("POST", "/classify", { body: { text: "neural nets", categories: CATS }, headers: auth })).json();
  assert.equal(r.origin, "groq");
  assert.deepEqual(r.categories, [{ id: "tech.ai.ml", confidence: 0.9 }]);
});

test("classify: groq 429 falls back to Workers AI (acceptance #14)", async () => {
  groqReply = () => new Response("rate limited", { status: 429 });
  const r = await (await call("POST", "/classify", { body: { text: "paneer", categories: CATS }, headers: auth })).json();
  assert.equal(r.origin, "workers-ai");
  assert.equal(r.categories[0].id, "food.recipes");
});

test("classify: groq junk or invented ids fall back too", async () => {
  groqReply = () => new Response(JSON.stringify({ choices: [{ message: { content: '{"categories":[{"id":"made.up","confidence":1}]}' } }] }));
  const r = await (await call("POST", "/classify", { body: { text: "paneer", categories: CATS }, headers: auth })).json();
  assert.equal(r.origin, "workers-ai");
});

test("classify: both down returns empty, not an error", async () => {
  groqReply = () => new Response("down", { status: 503 });
  env.AI.run = async () => { throw new Error("ai down"); };
  const r = await (await call("POST", "/classify", { body: { text: "x", categories: CATS }, headers: auth })).json();
  assert.deepEqual(r, { categories: [], tags: [], origin: "none" });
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
