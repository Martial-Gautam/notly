-- For databases created before Instagram linking. Fresh databases get this from schema.sql; don't run it there.
ALTER TABLE devices ADD COLUMN ig_user_id TEXT;
ALTER TABLE devices ADD COLUMN ig_link_code TEXT;
ALTER TABLE devices ADD COLUMN ig_link_expires INTEGER;
CREATE UNIQUE INDEX IF NOT EXISTS devices_ig_user ON devices (ig_user_id);
CREATE INDEX IF NOT EXISTS devices_ig_code ON devices (ig_link_code);
