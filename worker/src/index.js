// Notly backend: AI sorting (Groq → Workers AI), Telegram collector, bookmarklet, Instagram webhook spike.
// Plain ESM, no dependencies, so it runs under `node --test` with a stub env.

const json = (data, status = 200) => new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json" } });
const now = () => Date.now();

/** Constant-time string compare, so tokens can't be guessed byte by byte from timing. */
export function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || !a || !b) return false;
  let diff = a.length ^ b.length;
  for (let i = 0; i < Math.max(a.length, b.length); i++) diff |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  return diff === 0;
}

const bearer = (req, env) => safeEqual((req.headers.get("authorization") || "").replace(/^Bearer /, ""), env.APP_TOKEN);

export default {
  async fetch(req, env, ctx) {
    const url = new URL(req.url);
    const route = `${req.method} ${url.pathname}`;
    try {
      switch (route) {
        case "POST /telegram": return await telegram(req, env, ctx);
        case "GET /save": return await bookmark(url, env);
        case "GET /ig": return igVerify(url, env);
        case "POST /ig": return await igEvent(req, env);
      }
      if (!bearer(req, env)) return json({ error: "unauthorized" }, 401);
      switch (route) {
        case "GET /health": return json({ ok: true, groq: !!env.GROQ_API_KEY, telegram: !!(await getSetting(env, "owner_chat_id")) });
        case "POST /classify": return json(await classify(await req.json(), env));
        case "GET /inbox": return json({ items: (await env.DB.prepare("SELECT id, source, text, title, created_at FROM inbox ORDER BY id LIMIT 100").all()).results });
        case "POST /inbox/ack": return await ack(await req.json(), env);
      }
      return json({ error: "not found" }, 404);
    } catch (e) {
      console.error(route, e);
      return json({ error: "server error" }, 500);
    }
  },
};

// ---------- settings ----------
async function getSetting(env, key) {
  return (await env.DB.prepare("SELECT value FROM settings WHERE key = ?").bind(key).first())?.value ?? null;
}
const putSetting = (env, key, value) => env.DB.prepare("INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)").bind(key, value).run();

// ---------- inbox ----------
const addToInbox = (env, source, externalId, text, title) =>
  env.DB.prepare("INSERT OR IGNORE INTO inbox (source, external_id, text, title, created_at) VALUES (?, ?, ?, ?, ?)")
    .bind(source, externalId, text, title ?? null, now()).run();

async function ack(body, env) {
  const ids = (Array.isArray(body?.ids) ? body.ids : []).filter(Number.isInteger).slice(0, 500);
  if (ids.length) await env.DB.prepare(`DELETE FROM inbox WHERE id IN (${ids.map(() => "?").join(",")})`).bind(...ids).run();
  return json({ deleted: ids.length });
}

// ---------- Telegram ----------
/** Text plus every link, including links hidden behind formatted text (forwarded posts do this). */
export function telegramText(msg) {
  const text = msg.text ?? msg.caption ?? "";
  const entities = msg.entities ?? msg.caption_entities ?? [];
  const hidden = entities.filter((e) => e.type === "text_link" && e.url && !text.includes(e.url)).map((e) => e.url);
  return [text, ...hidden].join("\n").trim();
}

async function telegram(req, env, ctx) {
  if (!safeEqual(req.headers.get("x-telegram-bot-api-secret-token") || "", env.TG_SECRET)) return json({ error: "unauthorized" }, 401);
  const update = await req.json();
  const msg = update.message;
  // Always 200 for messages we drop: Telegram retries anything else.
  if (!msg?.chat) return json({ ok: true });
  const chatId = String(msg.chat.id);
  const owner = await getSetting(env, "owner_chat_id");
  const reply = (text) => ctx.waitUntil(sendTelegram(env, chatId, text));

  if ((msg.text || "").startsWith("/start")) {
    // Bots are searchable, so "first /start wins" would let a stranger claim the inbox. Require the setup code.
    const code = msg.text.split(/\s+/)[1];
    if (!owner && safeEqual(code || "", env.TG_SETUP_CODE)) {
      await putSetting(env, "owner_chat_id", chatId);
      reply("Connected. Send or forward links here and they'll appear in Notly.");
    }
    return json({ ok: true });
  }
  if (chatId !== owner) return json({ ok: true });

  const text = telegramText(msg);
  if (!text) { reply("Send a link or some text to save it."); return json({ ok: true }); }
  const title = msg.forward_origin?.chat?.title ?? msg.forward_origin?.sender_user?.first_name ?? null;
  await addToInbox(env, "telegram", `tg:${update.update_id}`, text, title);
  reply("Saved");
  return json({ ok: true });
}

async function sendTelegram(env, chatId, text) {
  if (!env.TG_BOT_TOKEN) return;
  try {
    await fetch(`https://api.telegram.org/bot${env.TG_BOT_TOKEN}/sendMessage`, {
      method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify({ chat_id: chatId, text }),
    });
  } catch (e) { console.error("telegram reply", e); }
}

// ---------- bookmarklet ----------
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);
const page = (body, status = 200) => new Response(
  `<!doctype html><meta name=viewport content="width=device-width"><title>Notly</title><body style="font:16px system-ui;padding:24px">${body}<script>setTimeout(()=>window.close(),1500)</script>`,
  { status, headers: { "content-type": "text/html; charset=utf-8" } });

async function bookmark(url, env) {
  // Write-only token: it lives in a desktop bookmark, so it must not be able to read the inbox.
  if (!safeEqual(url.searchParams.get("t") || "", env.SAVE_TOKEN)) return page("Link not saved: this bookmarklet's token is out of date.", 401);
  const link = url.searchParams.get("url") || "";
  if (!/^https?:\/\//i.test(link)) return page("Open a web page first, then click the bookmarklet.", 400);
  const title = (url.searchParams.get("title") || "").slice(0, 300) || null;
  await addToInbox(env, "bookmarklet", `bm:${crypto.randomUUID()}`, link, title);
  return page(`Saved to Notly${title ? `: <b>${esc(title)}</b>` : ""}`);
}

// ---------- AI classification ----------
const SYSTEM = `You file saved links into a personal library. Reply with JSON only, shaped like
{"categories":[{"id":"<id from the list>","confidence":0.0}],"tags":["tag"]}.
Use only ids from the list; never invent one. Give at most 2 categories, best first. Confidence is 0 to 1.
If the text doesn't say enough to tell the topic, return {"categories":[],"tags":[]}. At most 5 short lowercase tags.`;

function prompt(body) {
  const cats = (body.categories || []).map((c) => `${c.id}: ${c.path}`).join("\n");
  return `Categories:\n${cats}\n\nItem:\n${String(body.text || "").slice(0, 3000)}`;
}

/** Lenient parse + strict validation: unknown ids dropped, confidence clamped, ≤2 categories, ≤5 tags. */
export function validate(raw, allowedIds) {
  let obj = raw;
  if (typeof raw === "string") {
    const m = raw.match(/\{[\s\S]*\}/);
    if (!m) return null;
    try { obj = JSON.parse(m[0]); } catch { return null; }
  }
  if (!obj || typeof obj !== "object" || !Array.isArray(obj.categories)) return null;
  const allowed = new Set(allowedIds);
  const seen = new Set();
  const categories = obj.categories
    .filter((c) => c && allowed.has(c.id) && !seen.has(c.id) && seen.add(c.id)) // one vote per id
    .map((c) => ({ id: c.id, confidence: Math.min(1, Math.max(0, Number(c.confidence) || 0)) }))
    .slice(0, 2);
  const tags = (Array.isArray(obj.tags) ? obj.tags : []).filter((t) => typeof t === "string" && t.length <= 40).slice(0, 5);
  return { categories, tags };
}

async function groq(body, env) {
  if (!env.GROQ_API_KEY) throw new Error("no groq key");
  const model = env.GROQ_MODEL;
  const res = await fetch("https://api.groq.com/openai/v1/chat/completions", {
    method: "POST",
    signal: AbortSignal.timeout(15000),
    headers: { authorization: `Bearer ${env.GROQ_API_KEY}`, "content-type": "application/json" },
    body: JSON.stringify({
      model,
      messages: [{ role: "system", content: SYSTEM }, { role: "user", content: prompt(body) }],
      response_format: { type: "json_object" },
      temperature: 0,
      // gpt-oss reasons before answering: low effort + room to finish, or the JSON comes back cut off.
      max_completion_tokens: 2048,
      ...(model.startsWith("openai/gpt-oss") ? { reasoning_effort: "low" } : {}),
    }),
  });
  if (!res.ok) throw new Error(`groq ${res.status}`);
  return (await res.json()).choices?.[0]?.message?.content;
}

async function workersAi(body, env) {
  const out = await env.AI.run(env.CF_MODEL, {
    messages: [{ role: "system", content: SYSTEM }, { role: "user", content: prompt(body) }],
    max_tokens: 512,
  });
  return out?.response;
}

/** Groq first; any failure (limit, outage, timeout, junk, no valid ids) falls through to Workers AI. */
export async function classify(body, env) {
  const ids = (body.categories || []).map((c) => c.id);
  for (const [origin, call] of [["groq", groq], ["workers-ai", workersAi]]) {
    try {
      const r = validate(await call(body, env), ids);
      if (r && (r.categories.length || origin === "workers-ai")) return { ...r, origin };
    } catch (e) {
      console.warn(origin, e.message);
    }
  }
  return { categories: [], tags: [], origin: "none" };
}

// ---------- Instagram webhook spike (Phase 4 prerequisite): verify, check signature, log ----------
function igVerify(url, env) {
  const ok = url.searchParams.get("hub.mode") === "subscribe" && safeEqual(url.searchParams.get("hub.verify_token") || "", env.IG_VERIFY_TOKEN);
  return ok ? new Response(url.searchParams.get("hub.challenge") || "") : new Response("forbidden", { status: 403 });
}

async function igEvent(req, env) {
  const raw = await req.text();
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(env.IG_APP_SECRET || ""), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = [...new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(raw)))].map((b) => b.toString(16).padStart(2, "0")).join("");
  if (!env.IG_APP_SECRET || !safeEqual(req.headers.get("x-hub-signature-256") || "", `sha256=${sig}`)) return new Response("bad signature", { status: 401 });
  console.log("ig event", raw); // spike: watch `wrangler tail` for captions arriving
  return new Response("ok");
}
