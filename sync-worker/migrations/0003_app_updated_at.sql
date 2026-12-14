-- updated_at of the last write by the app. A browser write keeps it, so the app can tell that a
-- newer server copy is its own last version plus browser text, and merge instead of replacing.
ALTER TABLE days ADD COLUMN app_updated_at INTEGER;
UPDATE days SET app_updated_at = updated_at;
