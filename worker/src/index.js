// Notly backend, shared by every install: AI sorting (Groq → Workers AI), YouTube details, Telegram collector,
// bookmarklet, Instagram webhook spike. Plain ESM, no dependencies, so it runs under `node --test` with a stub env.

const json = (data, status = 200) => new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json" } });
const now = () => Date.now();
const day = () => new Date().toISOString().slice(0, 10);
const hex = (buf) => [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
const randomHex = (bytes) => hex(crypto.getRandomValues(new Uint8Array(bytes)));
const sha256 = async (s) => hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)));

/** Constant-time string compare, so tokens can't be guessed byte by byte from timing. */
export function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || !a || !b) return false;
  let diff = a.length ^ b.length;
  for (let i = 0; i < Math.max(a.length, b.length); i++) diff |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  return diff === 0;
}

// ponytail: fixed daily caps sized to the free tiers (YouTube 10k units/day, Groq/Workers AI free limits).
// Raise them when you pay for more. registerPerIp is loose because Indian carriers put many phones behind one IP.
export const LIMITS = { classify: 300, youtube: 300, chat: 100, save: 200, allClassify: 5000, allYoutube: 9000, allChat: 3000, registerPerIp: 30, allRegister: 1000, linkTries: 10, transcribe: 100, allTranscribe: 300 };

async function spend(env, key, limit) {
  const row = await env.DB.prepare("INSERT INTO usage (key, day, n) VALUES (?, ?, 1) ON CONFLICT (key, day) DO UPDATE SET n = n + 1 RETURNING n")
    .bind(key, day()).first();
  return row.n <= limit;
}
const allowed = async (env, dev, what) =>
  (await spend(env, `d${dev}:${what}`, LIMITS[what])) && spend(env, `all:${what}`, LIMITS["all" + what[0].toUpperCase() + what.slice(1)]);
const limited = () => json({ error: "daily limit" }, 429);

async function deviceId(req, env) {
  const token = (req.headers.get("authorization") || "").replace(/^Bearer /, "");
  if (!token) return null;
  return (await env.DB.prepare("SELECT id FROM devices WHERE token_hash = ?").bind(await sha256(token)).first())?.id ?? null;
}

export default {
  async fetch(req, env, ctx) {
    const url = new URL(req.url);
    const route = `${req.method} ${url.pathname}`;
    try {
      switch (route) {
        case "POST /register": return await register(req, env);
        case "GET /health": return json({ ok: true, groq: !!env.GROQ_API_KEY, youtube: !!env.YOUTUBE_API_KEY, telegram: !!env.TG_BOT_TOKEN });
        case "POST /telegram": return await telegram(req, env, ctx);
        case "GET /save": return await bookmark(url, env);
        case "GET /ig": return igVerify(url, env);
        case "POST /ig": return await igEvent(req, env);
      }
      const dev = await deviceId(req, env);
      if (!dev) return json({ error: "unauthorized" }, 401);
      switch (route) {
        case "POST /classify": return (await allowed(env, dev, "classify")) ? json(await classify(await req.json(), env)) : limited();
        case "GET /youtube": return await youtube(url, env, dev);
        case "POST /transcribe": return (await allowed(env, dev, "transcribe")) ? await transcribe(req, env) : limited();
        case "POST /chat": return (await allowed(env, dev, "chat")) ? json(await chat(await req.json(), env)) : limited();
        case "GET /inbox": return json({ items: (await env.DB.prepare("SELECT id, source, external_id, text, title, created_at FROM inbox WHERE device_id = ? ORDER BY id LIMIT 100").bind(dev).all()).results });
        case "POST /inbox/ack": return await ack(await req.json(), env, dev);
        case "POST /telegram/link": return await telegramLink(env, dev);
        case "POST /instagram/link": return await instagramLink(env, dev);
        case "GET /instagram/status": {
          const d = await env.DB.prepare("SELECT ig_user_id, ig_link_code, ig_link_expires FROM devices WHERE id = ?").bind(dev).first();
          return json({ linked: !!d?.ig_user_id, pending: !!d?.ig_link_code && d.ig_link_expires > now() });
        }
      }
      return json({ error: "not found" }, 404);
    } catch (e) {
      console.error(route, e);
      return json({ error: "server error" }, 500);
    }
  },
};

// ---------- devices ----------
/** Each install gets its own token on first use. Only hashes are stored. */
async function register(req, env) {
  let ip = req.headers.get("cf-connecting-ip") || "unknown";
  if (ip.includes(":")) ip = ip.split(":").slice(0, 4).join(":"); // IPv6: one /64 is one household
  if (!(await spend(env, `ip:${await sha256(ip)}`, LIMITS.registerPerIp)) || !(await spend(env, "all:register", LIMITS.allRegister)))
    return json({ error: "too many new devices today" }, 429);
  await env.DB.prepare("DELETE FROM usage WHERE day < ?").bind(day()).run(); // yesterday's counters
  await env.DB.prepare("DELETE FROM inbox WHERE created_at < ?").bind(now() - 30 * 86_400_000).run(); // phones that stopped syncing
  const token = randomHex(32), saveToken = randomHex(24);
  await env.DB.prepare("INSERT INTO devices (token_hash, save_hash, created_at) VALUES (?, ?, ?)")
    .bind(await sha256(token), await sha256(saveToken), now()).run();
  return json({ token, save_token: saveToken });
}

// ---------- inbox ----------
const addToInbox = (env, dev, source, externalId, text, title) =>
  env.DB.prepare("INSERT OR IGNORE INTO inbox (device_id, source, external_id, text, title, created_at) VALUES (?, ?, ?, ?, ?, ?)")
    .bind(dev, source, externalId, text, title ?? null, now()).run();

async function ack(body, env, dev) {
  const ids = (Array.isArray(body?.ids) ? body.ids : []).filter(Number.isInteger).slice(0, 500);
  if (ids.length) await env.DB.prepare(`DELETE FROM inbox WHERE device_id = ? AND id IN (${ids.map(() => "?").join(",")})`).bind(dev, ...ids).run();
  return json({ deleted: ids.length });
}

// ---------- YouTube ----------
/** videos.list with the server's key, so nobody needs their own. The phone falls back to oEmbed on any error. */
async function youtube(url, env, dev) {
  const id = url.searchParams.get("id") || "";
  if (!/^[\w-]{11}$/.test(id)) return json({ error: "bad id" }, 400);
  if (!env.YOUTUBE_API_KEY) return json({ error: "youtube off" }, 503);
  if (!(await allowed(env, dev, "youtube"))) return limited();
  const api = new URL("https://www.googleapis.com/youtube/v3/videos");
  api.search = new URLSearchParams({ part: "snippet", id, key: env.YOUTUBE_API_KEY, fields: "items(snippet(title,description,channelTitle,channelId,categoryId,tags))" });
  const res = await fetch(api, { signal: AbortSignal.timeout(10000) });
  if (!res.ok) { console.warn("youtube", res.status); return json({ error: "youtube" }, 502); }
  return json(await res.json());
}

// ---------- Telegram ----------
/** Text plus every link, including links hidden behind formatted text (forwarded posts do this). */
export function telegramText(msg) {
  const text = msg.text ?? msg.caption ?? "";
  const entities = msg.entities ?? msg.caption_entities ?? [];
  const hidden = entities.filter((e) => e.type === "text_link" && e.url && !text.includes(e.url)).map((e) => e.url);
  return [text, ...hidden].join("\n").trim();
}

const CONNECT_HINT = "To save links here, open Notly › Settings and tap Connect Telegram.";

/** One-time code, 15 minutes. The bearer token itself never goes into a link. */
async function telegramLink(env, dev) {
  if (!env.TG_BOT_USERNAME) return json({ error: "telegram off" }, 503);
  const code = randomHex(16);
  await env.DB.prepare("UPDATE devices SET link_code = ?, link_expires = ? WHERE id = ?").bind(code, now() + 15 * 60_000, dev).run();
  return json({ url: `https://t.me/${env.TG_BOT_USERNAME}?start=${code}` });
}

async function telegram(req, env, ctx) {
  if (!safeEqual(req.headers.get("x-telegram-bot-api-secret-token") || "", env.TG_SECRET)) return json({ error: "unauthorized" }, 401);
  const update = await req.json();
  const msg = update.message;
  // Always 200 for messages we drop: Telegram retries anything else.
  if (!msg?.chat) return json({ ok: true });
  const chatId = String(msg.chat.id);
  const reply = (text) => ctx.waitUntil(sendTelegram(env, chatId, text));

  if ((msg.text || "").startsWith("/start")) {
    const code = msg.text.split(/\s+/)[1] || "";
    if (code && !(await spend(env, `tgtry:${chatId}`, LIMITS.linkTries))) return json({ ok: true });
    const dev = code && await env.DB.prepare("SELECT id FROM devices WHERE link_code = ? AND link_expires > ?").bind(code, now()).first();
    if (dev) {
      await env.DB.batch([ // one transaction; a chat feeds one phone
        env.DB.prepare("UPDATE devices SET tg_chat_id = NULL WHERE tg_chat_id = ?").bind(chatId),
        env.DB.prepare("UPDATE devices SET tg_chat_id = ?, link_code = NULL, link_expires = NULL WHERE id = ?").bind(chatId, dev.id),
      ]);
      reply("Connected. Send or forward links here and they'll appear in Notly.");
    } else reply(CONNECT_HINT);
    return json({ ok: true });
  }
  const dev = (await env.DB.prepare("SELECT id FROM devices WHERE tg_chat_id = ?").bind(chatId).first())?.id;
  if (!dev) { reply(CONNECT_HINT); return json({ ok: true }); }

  const text = telegramText(msg);
  if (!text) { reply("Send a link or some text to save it."); return json({ ok: true }); }
  if (!(await spend(env, `d${dev}:save`, LIMITS.save))) { reply("That's today's limit. Send more tomorrow."); return json({ ok: true }); }
  const title = msg.forward_origin?.chat?.title ?? msg.forward_origin?.sender_user?.first_name ?? null;
  await addToInbox(env, dev, "telegram", `tg:${update.update_id}`, text.slice(0, 4000), title);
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
  const dev = (await env.DB.prepare("SELECT id FROM devices WHERE save_hash = ?").bind(await sha256(url.searchParams.get("t") || "")).first())?.id;
  if (!dev) return page("Link not saved: this bookmarklet's token is out of date.", 401);
  const link = url.searchParams.get("url") || "";
  if (!/^https?:\/\//i.test(link) || link.length > 2000) return page("Open a web page first, then click the bookmarklet.", 400);
  if (!(await spend(env, `d${dev}:save`, LIMITS.save))) return page("That's today's limit. Save more tomorrow.", 429);
  const title = (url.searchParams.get("title") || "").slice(0, 300) || null;
  await addToInbox(env, dev, "bookmarklet", `bm:${crypto.randomUUID()}`, link, title);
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

async function groq(messages, env) {
  if (!env.GROQ_API_KEY) throw new Error("no groq key");
  const model = env.GROQ_MODEL;
  const res = await fetch("https://api.groq.com/openai/v1/chat/completions", {
    method: "POST",
    signal: AbortSignal.timeout(15000),
    headers: { authorization: `Bearer ${env.GROQ_API_KEY}`, "content-type": "application/json" },
    body: JSON.stringify({
      model,
      messages,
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

async function workersAi(messages, env) {
  const out = await env.AI.run(env.CF_MODEL, {
    messages,
    max_tokens: 512,
  });
  return out?.response;
}

/** Groq first; any failure (limit, outage, timeout, junk, no valid ids) falls through to Workers AI. */
export async function classify(body, env) {
  const ids = (body.categories || []).map((c) => c.id);
  const messages = [{ role: "system", content: SYSTEM }, { role: "user", content: prompt(body) }];
  for (const [origin, call] of [["groq", groq], ["workers-ai", workersAi]]) {
    try {
      const r = validate(await call(messages, env), ids);
      if (r && (r.categories.length || origin === "workers-ai")) return { ...r, origin };
    } catch (e) {
      console.warn(origin, e.message);
    }
  }
  return { categories: [], tags: [], origin: "none" };
}

// ---------- chat over the user's own library ----------
const CHAT_SYSTEM = `You help someone find things in their own saved library. You get their question and a list of their saved items.
Answer in one or two short, friendly sentences, in the language of the question (English or Hinglish). Talk only about items in the list; never invent one.
Reply with JSON only: {"answer":"...","ids":["<item id>"]}, up to 6 ids of the best matches, best first.
If nothing fits, say so kindly and return "ids":[].`;

/** Lenient parse; ids must be ones the phone sent, deduped, at most 6; the answer is plain text, capped. */
export function validateChat(raw, sentIds) {
  const m = typeof raw === "string" ? raw.match(/\{[\s\S]*\}/) : null;
  if (!m) return null;
  let obj;
  try { obj = JSON.parse(m[0]); } catch { return null; }
  if (typeof obj?.answer !== "string" || !obj.answer.trim()) return null;
  const allowed = new Set(sentIds);
  const ids = [...new Set((Array.isArray(obj.ids) ? obj.ids : []).filter((id) => allowed.has(id)))].slice(0, 6);
  return { answer: obj.answer.trim().slice(0, 600), ids };
}

// ---------- transcription ----------
// ponytail: whole clip in one Whisper call; Reels are ≤ 3 min (~1.5 MB HE-AAC). Chunk if longer audio ever matters.
const MAX_AUDIO = 4_000_000;
/** Body: the raw audio file (any container ffmpeg reads; Reels' HE-AAC .mp4 works). Nothing is stored. */
export async function transcribe(req, env) {
  const buf = new Uint8Array(await req.arrayBuffer());
  if (!buf.length || buf.length > MAX_AUDIO) return json({ error: "audio size" }, 413);
  let bin = "";
  for (let i = 0; i < buf.length; i += 0x8000) bin += String.fromCharCode(...buf.subarray(i, i + 0x8000));
  const r = await env.AI.run("@cf/openai/whisper-large-v3-turbo", { audio: btoa(bin) });
  const segs = Array.isArray(r?.segments) ? r.segments : [];
  const avg = (k) => (segs.length ? segs.reduce((a, x) => a + (Number(x?.[k]) || 0), 0) / segs.length : null);
  const text = String(r?.text ?? "").trim();
  const stats = { logprob: avg("avg_logprob"), compression: avg("compression_ratio"), langP: r?.transcription_info?.language_probability ?? null };
  // Music-only Reels make Whisper invent words. Measured 2026-12-06: speech −0.45 / 1.08; music −0.86 / 2.20 and −1.13.
  // ponytail: thresholds from 3 Reels; retune from the stats once more Reels have gone through.
  const speech = text.split(/\s+/).length >= 3 && stats.logprob !== null && stats.logprob >= -0.7 && (stats.compression ?? 0) <= 2.0;
  return json({ text: speech ? text : "", language: speech ? (r?.transcription_info?.language ?? null) : null, stats });
}

export async function chat(body, env) {
  const question = String(body?.question || "").trim().slice(0, 500);
  const items = (Array.isArray(body?.items) ? body.items : []).filter((i) => i && typeof i.id === "string").slice(0, 30);
  if (!question) return { answer: "", ids: [], origin: "none" };
  const list = items.map((i) => [i.id, i.platform, i.title, i.text].map((v) => String(v ?? "").replace(/\s+/g, " ").slice(0, 300)).join(" | ")).join("\n");
  const messages = [
    { role: "system", content: CHAT_SYSTEM },
    { role: "user", content: `Question: ${question}\n\nSaved items (id | type | title | text):\n${list || "(none)"}` },
  ];
  for (const [origin, call] of [["groq", groq], ["workers-ai", workersAi]]) {
    try {
      const r = validateChat(await call(messages, env), items.map((i) => i.id));
      if (r) return { ...r, origin };
    } catch (e) {
      console.warn("chat", origin, e.message);
    }
  }
  return { answer: "", ids: [], origin: "none" };
}

// ---------- Instagram collector: users share Reels by DM to one shared Notly account ----------
const CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O or 1/I: the code is read and typed by people

/** A one-time code the user sends to the Notly account by DM; their sender id then maps to this phone. */
async function instagramLink(env, dev) {
  if (!env.IG_USERNAME) return json({ error: "instagram off" }, 503);
  const code = [...crypto.getRandomValues(new Uint8Array(8))].map((b) => CODE_CHARS[b % CODE_CHARS.length]).join("");
  await env.DB.prepare("UPDATE devices SET ig_link_code = ?, ig_link_expires = ? WHERE id = ?").bind(code, now() + 15 * 60_000, dev).run();
  return json({ code: `NOTLY-${code}`, username: env.IG_USERNAME, url: `https://ig.me/m/${env.IG_USERNAME}` });
}

/** Shape of an event without its words, so `wrangler tail` shows the payload format but never people's captions. */
// A url keeps only its host: a signed media link is itself an access token.
const urlHost = (v) => { try { return `<${new URL(v).host}>`; } catch { return `<${v.length}>`; } };
const shape = (raw) => { try { return JSON.stringify(JSON.parse(raw), (k, v) => (typeof v !== "string" || k === "type" || k === "object" ? v : k === "url" || k === "link" ? urlHost(v) : `<${v.length}>`)); } catch { return "unparsable"; } };

/**
 * ASSUMED payload (Instagram API with Instagram Login, `messages` webhook), unverified until the spike:
 * entry[].messaging[] = { sender: { id }, message: { mid, text?, is_echo?, attachments?: [{ type, payload: { url?, title?, reel_video_id? } }] } }.
 * Parsing is tolerant: anything unexpected is skipped, and the response is always 200 so Meta doesn't retry.
 */
export async function instagramEvents(body, env) {
  for (const entry of Array.isArray(body?.entry) ? body.entry : []) {
    // Real DMs arrive as messaging[]; the dashboard's Test sends changes[{ field: "messages", value }].
    const changes = Array.isArray(entry?.changes) ? entry.changes.filter((c) => c?.field === "messages").map((c) => c.value) : [];
    for (const ev of [...(Array.isArray(entry?.messaging) ? entry.messaging : []), ...changes]) {
      const msg = ev?.message;
      const sender = ev?.sender?.id && String(ev.sender.id);
      if (!msg || msg.is_echo || !sender) continue;
      const text = typeof msg.text === "string" ? msg.text.trim() : "";

      const code = text.match(/NOTLY-([A-Z0-9]{8})\b/i)?.[1]?.toUpperCase();
      if (code) {
        if (!(await spend(env, `igtry:${sender}`, LIMITS.linkTries))) continue; // no guessing other people's codes
        const dev = await env.DB.prepare("SELECT id FROM devices WHERE ig_link_code = ? AND ig_link_expires > ?").bind(code, now()).first();
        if (dev) await env.DB.batch([
          env.DB.prepare("UPDATE devices SET ig_user_id = NULL WHERE ig_user_id = ?").bind(sender), // one Instagram account feeds one phone
          env.DB.prepare("UPDATE devices SET ig_user_id = ?, ig_link_code = NULL, ig_link_expires = NULL WHERE id = ?").bind(sender, dev.id),
        ]);
        continue;
      }
      const dev = (await env.DB.prepare("SELECT id FROM devices WHERE ig_user_id = ?").bind(sender).first())?.id;
      if (!dev) continue;

      const atts = Array.isArray(msg.attachments) ? msg.attachments : [];
      const saves = atts.length ? atts.map((a, k) => {
        const p = a?.payload ?? {};
        const link = [p.url, p.link].find((u) => typeof u === "string" && /^https:\/\/(www\.)?instagram\.com\//.test(u));
        const caption = typeof p.title === "string" ? p.title.trim() : "";
        const kind = a?.type === "ig_reel" || a?.type === "reel" ? "Reel" : "post";
        return {
          id: `ig:${dev}:${p.reel_video_id ?? p.id ?? `${msg.mid}:${k}`}`, // per device: two people can share the same Reel
          // Never empty: a Reel with no caption is still a save.
          text: [caption, link, text].filter(Boolean).join("\n") || `Instagram ${kind} without a caption`,
          title: `Instagram ${kind}`,
        };
      }) : text ? [{ id: `ig:${dev}:${msg.mid}`, text, title: null }] : [];
      for (const s of saves) {
        // A redelivered event is already in the inbox: skip it without charging the daily limit again.
        if (await env.DB.prepare("SELECT 1 FROM inbox WHERE external_id = ?").bind(s.id).first()) continue;
        if (!(await spend(env, `d${dev}:save`, LIMITS.save))) break;
        await addToInbox(env, dev, "instagram", s.id, s.text.slice(0, 4000), s.title);
      }
    }
  }
}

/**
 * Plan 5 DM check (temporary, remove once answered): what does a shared Reel's payload.url serve?
 * Logs host, status, content-type and size only; one byte is requested and nothing is kept.
 */
async function probeMedia(body) {
  try { // never let the probe cost Meta its 200
    const arr = (v) => (Array.isArray(v) ? v : []);
    const atts = arr(body?.entry).flatMap((e) => [...arr(e?.messaging), ...arr(e?.changes).map((c) => c?.value)])
      .flatMap((ev) => arr(ev?.message?.attachments));
    for (const a of atts.slice(0, 3)) {
      const url = a?.payload?.url;
      if (typeof url !== "string" || !url.startsWith("https://")) continue;
      try {
        const r = await fetch(url, { headers: { Range: "bytes=0-0" }, redirect: "follow", signal: AbortSignal.timeout(3000) });
        console.log("ig media probe", a.type, new URL(url).host, "→", new URL(r.url).host, r.status, r.headers.get("content-type"), r.headers.get("content-range") ?? r.headers.get("content-length"));
        await r.body?.cancel();
      } catch (e) { console.log("ig media probe failed", a.type, e.name); } // name only: a message could carry the URL
    }
  } catch (e) { console.log("ig media probe skipped", e.name); }
}

// ---------- Instagram webhook: verify, check signature, then parse ----------
function igVerify(url, env) {
  const ok = url.searchParams.get("hub.mode") === "subscribe" && safeEqual(url.searchParams.get("hub.verify_token") || "", env.IG_VERIFY_TOKEN);
  return ok ? new Response(url.searchParams.get("hub.challenge") || "") : new Response("forbidden", { status: 403 });
}

async function igEvent(req, env) {
  const raw = await req.text();
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(env.IG_APP_SECRET || ""), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = [...new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(raw)))].map((b) => b.toString(16).padStart(2, "0")).join("");
  if (!env.IG_APP_SECRET || !safeEqual(req.headers.get("x-hub-signature-256") || "", `sha256=${sig}`)) return new Response("bad signature", { status: 401 });
  console.log("ig event", shape(raw)); // spike: `wrangler tail` shows the format, never the words
  let body;
  try { body = JSON.parse(raw); } catch { return new Response("ok"); } // unparsable: retrying won't help
  await probeMedia(body); // plan 5 DM check, temporary
  await instagramEvents(body, env); // a database error throws → 500 → Meta redelivers; the inbox dedupes
  return new Response("ok");
}
