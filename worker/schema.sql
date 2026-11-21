-- Buffer between collectors (Telegram, bookmarklet) and the phone. Rows are deleted once the phone acknowledges them.
CREATE TABLE IF NOT EXISTS inbox (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  source TEXT NOT NULL,               -- telegram | bookmarklet
  external_id TEXT NOT NULL UNIQUE,   -- tg:<update_id>, bm:<uuid>: retried webhooks never duplicate
  text TEXT NOT NULL,
  title TEXT,
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
