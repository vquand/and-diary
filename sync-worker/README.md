# Self-hosted Cloudflare Sync Worker

Optional single-user sync backend for Diary (`and-diary`), built with **Cloudflare Workers + D1 (SQLite) + R2**.

No user accounts or third-party OAuth setup are required. You deploy this Worker to your own Cloudflare account, generate a secret Bearer token, and paste the Worker URL + token into **Settings → Cloudflare Sync** on each device.

## Privacy & Git safety

- `wrangler.jsonc`, `.dev.vars`, `.env*`, `.wrangler/`, and `node_modules/` are gitignored so your D1 `database_id`, R2 bucket name, and `SYNC_TOKEN` are never committed to Git.
- Never commit personal URLs or secrets.

## Quick setup (one script)

```sh
sync-worker/scripts/setup.sh
./gradlew :app:installDebug
```

The script logs you in to Cloudflare and creates the D1 database and R2 bucket. It applies the migration, deploys the Worker, and sets a random `SYNC_TOKEN`. It then writes the Worker URL and token into the repo's gitignored `local.properties` (mode 600). Your builds read those two values. On each device, open **Settings → Cloudflare Sync** and tap **Use this build's Worker**.

Re-running the script reuses the existing database, bucket, and token. `--rotate` makes a new token, and every device then has to connect again. Your own debug and release builds both include the token, so do not share an APK you built. CI builds have no `local.properties` and include neither the URL nor the token.

## Manual deploy to your Cloudflare account

```sh
cd sync-worker
npm install
cp wrangler.example.jsonc wrangler.jsonc
```

1. Create your D1 database and R2 bucket:

```sh
npx wrangler d1 create and-diary-db
npx wrangler r2 bucket create and-diary-media
```

2. Put the printed `database_id` and your bucket name into your local gitignored `wrangler.jsonc`.
3. Apply the SQLite migration:

```sh
npm run db:migrate:remote
```

4. Generate a random secret token and upload it as a Worker secret:

```sh
openssl rand -hex 32
npx wrangler secret put SYNC_TOKEN
```

5. Deploy the Worker:

```sh
npm run deploy
```

6. Open **Settings → Cloudflare Sync** in the Diary app on your tablet/phone, enter your deployed `https://...workers.dev` URL and the `SYNC_TOKEN` you generated, and tap **Save & Sync**.

## Web companion

The Worker also serves a web page at its own `https://...workers.dev` URL (files in `web/`). It shows the calendar with pins and each synced day: ink, stickers, washi tape, photos, video, and audio, plus song, hanzi, and contour cards.

A day opens in an editor with the app's tools: pen, soft brush, the five bank brushes (pencil, ink brush, quill, airbrush, charcoal), eraser, lasso select (drag around, or click corners; then move, resize, rotate, or delete), text, washi tape, stickers, and photo, video, and audio upload, with undo (Ctrl+Z). Keys: P pen, B brush, K brushes, E eraser, S select, T text, W washi. Changes save a moment after you make them. Right-click a day in the calendar to set its pin. Adding hanzi, song, and contour cards is not in the browser yet. Only one device should edit a day at a time: if the tablet changed the page since the browser loaded it, the browser shows the tablet's version again and drops its last unsaved change.

With the Text tool you type on a page with the keyboard. Click the page where the text should start; it snaps to the ruled line. Click typed text to change it, and empty it to remove it. Ctrl+Enter or clicking away saves, and Esc cancels. While typing, the bar above the text picks the font (System, Patrick Hand, Dancing Script, Lora, Mali), the size, and the colour (the app's ink colours or any custom colour). A new text box starts with the last style you used. The text is saved as a `text` item and shows on the tablet after its next sync.

To sign in a browser:

1. Open the Worker URL in the browser. It shows a QR code and a six-character check code.
2. On the tablet, open **Settings → Sign in a browser** and scan the QR code.
3. Check that the app shows the same code as the browser, then tap **Allow**.

The browser gets an `HttpOnly` session cookie for 30 days. It can read every synced day and edit days, media, and pins as the app does, but not change settings or manage sign-ins. If the tablet changed a day before syncing and the browser only changed that day's text, the tablet merges the text into its page instead of replacing the page. **Sign out all browsers** in the same dialog ends every session. Rotating `SYNC_TOKEN` does not end web sessions.

The ink is redrawn in the browser with round, pressure-scaled lines. It is close to the tablet's pen but not identical: brush textures and the calligraphy tip are not reproduced. The page fits the tablet's pixels to the window using the screen density that the app sends when it approves the browser.

Deploying copies `../assets/stickers`, `../assets/washi`, `../assets/fonts`, and `../assets/hanzi/convert.txt.gz` (the Song plugin converts lyrics to simplified with it) into `web/art/` (gitignored) through the `build` command in `wrangler.jsonc`. If your `wrangler.jsonc` predates the web companion, copy the `assets` and `build` entries from `wrangler.example.jsonc`.

## Limits

- The app only accepts an `https://` URL. Android blocks plain HTTP, so `wrangler dev` needs a tunnel or `wrangler dev --remote`.
- Cloudflare limits each request body to 100 MB on the Free and Pro plans. A photo, video, or audio file larger than that stays on the device that added it. Other devices show the item without the file.
- Deleting a day in the app deletes its ink and media from D1 and R2. Removing one photo from a page deletes that file from R2 on the next sync.

## Tests

```sh
npm test
```

## Deploy on every push to main

`.github/workflows/deploy-worker.yml` deploys the Worker when `main` changes `sync-worker/` or the art it copies. It runs the tests, writes `wrangler.jsonc` from `wrangler.example.jsonc`, applies D1 migrations, and runs `wrangler deploy`. Set these repository secrets once (GitHub → Settings → Secrets and variables → Actions):

- `CLOUDFLARE_API_TOKEN`: a Cloudflare API token from the **Edit Cloudflare Workers** template, with **D1: Edit** added.
- `CLOUDFLARE_ACCOUNT_ID`: from `npx wrangler whoami`.
- `D1_DATABASE_ID` and `R2_BUCKET_NAME`: the values in your local `wrangler.jsonc`.

The Worker's `SYNC_TOKEN` secret stays on Cloudflare; a deploy keeps it. Without `CLOUDFLARE_API_TOKEN` the workflow only tests, and the owner deploys from their computer (`.claude/skills/pr-merged`).
