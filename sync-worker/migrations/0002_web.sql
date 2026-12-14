-- Web companion: a browser shows a QR code, the paired Android app approves it with the
-- sync token, and the browser then gets a session cookie that reads days and types text.

CREATE TABLE IF NOT EXISTS web_pairings (
  code TEXT PRIMARY KEY,
  poll_secret_hash TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  approved INTEGER NOT NULL DEFAULT 0,
  density REAL
);

-- Only a SHA-256 of each session token is stored.
CREATE TABLE IF NOT EXISTS web_sessions (
  token_hash TEXT PRIMARY KEY,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

-- updated_at of the last write by the app. A browser write keeps it, so the app can tell that a
-- newer server copy is its own last version plus browser text, and merge instead of replacing.
ALTER TABLE days ADD COLUMN app_updated_at INTEGER;
UPDATE days SET app_updated_at = updated_at;
