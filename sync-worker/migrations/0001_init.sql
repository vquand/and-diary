-- D1 SQLite schema for single-user self-hosted Diary sync.
-- Binary .ink stroke files and media attachments live in R2 and are indexed here.

CREATE TABLE IF NOT EXISTS days (
  date TEXT PRIMARY KEY,
  updated_at INTEGER NOT NULL,
  synced_at INTEGER NOT NULL,
  deleted INTEGER NOT NULL DEFAULT 0,
  ink_r2_key TEXT,
  ink_sha256 TEXT,
  ink_bytes INTEGER NOT NULL DEFAULT 0,
  items_json TEXT,
  items_sha256 TEXT
);

CREATE INDEX IF NOT EXISTS idx_days_synced_at ON days(synced_at);

CREATE TABLE IF NOT EXISTS pins (
  date TEXT PRIMARY KEY,
  pin_code INTEGER,
  updated_at INTEGER NOT NULL,
  synced_at INTEGER NOT NULL,
  deleted INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_pins_synced_at ON pins(synced_at);

CREATE TABLE IF NOT EXISTS media (
  date TEXT NOT NULL,
  filename TEXT NOT NULL,
  r2_key TEXT NOT NULL,
  sha256 TEXT NOT NULL,
  size_bytes INTEGER NOT NULL,
  content_type TEXT NOT NULL DEFAULT 'application/octet-stream',
  updated_at INTEGER NOT NULL,
  synced_at INTEGER NOT NULL,
  deleted INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (date, filename)
);

CREATE INDEX IF NOT EXISTS idx_media_synced_at ON media(synced_at);

CREATE TABLE IF NOT EXISTS settings (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  payload TEXT NOT NULL,
  updated_at INTEGER NOT NULL,
  synced_at INTEGER NOT NULL
);
