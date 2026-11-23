-- One row per installed app. Tokens are stored only as SHA-256 hashes.
CREATE TABLE IF NOT EXISTS devices (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  token_hash TEXT NOT NULL UNIQUE,    -- phone ↔ worker bearer token
  save_hash TEXT NOT NULL UNIQUE,     -- bookmarklet token, write-only
  tg_chat_id TEXT UNIQUE,             -- linked Telegram chat
  ig_user_id TEXT UNIQUE,             -- linked Instagram sender (IGSID)
  link_code TEXT UNIQUE,              -- one-time Telegram code for t.me/<bot>?start=<code>
  link_expires INTEGER,
  ig_link_code TEXT,                  -- one-time Instagram code, sent by DM as NOTLY-<code>
  ig_link_expires INTEGER,
  created_at INTEGER NOT NULL
);

-- Buffer between collectors (Telegram, bookmarklet) and each phone. Rows are deleted once that phone acknowledges them.
CREATE TABLE IF NOT EXISTS inbox (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id INTEGER NOT NULL,
  source TEXT NOT NULL,               -- telegram | bookmarklet
  external_id TEXT NOT NULL UNIQUE,   -- tg:<update_id>, bm:<uuid>: retried webhooks never duplicate
  text TEXT NOT NULL,
  title TEXT,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS inbox_device ON inbox (device_id, id);
CREATE INDEX IF NOT EXISTS devices_ig_code ON devices (ig_link_code);

-- Daily counters that keep everyone inside the free tiers: key is d<id>:<what>, all:<what> or ip:<hash>.
CREATE TABLE IF NOT EXISTS usage (key TEXT NOT NULL, day TEXT NOT NULL, n INTEGER NOT NULL, PRIMARY KEY (key, day));
