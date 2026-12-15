---
name: song-practice
description: Find a Chinese song by name and add it to a day of the diary (today by default) as a Song practice card, to write on the tablet. Use when the user asks to find, add, or set up a song (歌) for practice or calligraphy, e.g. "add 不渡 to today", "find 月亮代表我的心 for tomorrow".
---

# Add a song practice card

Runs `sync-worker/scripts/add-song.ts`. It talks to the user's own sync Worker with `diary.sync.url` and `diary.sync.token` from `local.properties`. It searches LRCLIB, then NetEase when LRCLIB has nothing, as the app does. From this computer NetEase answers; it does not answer the Worker.

## Steps

1. Search, from `sync-worker/`:
   ```sh
   node scripts/add-song.ts search <song name, optionally artist>
   ```
   It prints numbered hits: title · artist, source, line count, the first two lines.
2. Pick the hit:
   - The one whose title and artist match what the user asked. When the user named no artist and several versions exist, prefer the original or best-known one and say which you took.
   - Ask only when no hit matches the title, or the user named an artist that no hit has.
   - No hit at all: ask the user to paste the lyrics, save them to a file in the scratchpad, and use `paste` (step 3).
3. Add it. The date is today on this computer unless the user names a day (`--date YYYY-MM-DD`):
   ```sh
   node scripts/add-song.ts add <same query> <n> [--date YYYY-MM-DD]
   node scripts/add-song.ts paste <title> <lyrics-file> [--artist <artist>] [--date YYYY-MM-DD]
   ```
   `add` reruns the same search, so pass the same query text as step 1.
4. Report the song, its character count, and the day. Remind the user that the tablet shows the card after it syncs, and that the song opens in simplified (the header's 繁體 / 简体 switches).

## Errors

- `cannot tell the tablet's screen density`: the diary has no song or audio card yet to measure it from. Ask the user for the tablet's density (Android display density, often 2–3), or pass `--density 2` and say so.
- `changed on another device meanwhile`: run step 3 again.
- HTTP 401: the token in `local.properties` is wrong or rotated.
- `already has`: that day already has this song; tell the user instead of adding it again.

## Do not

- Do not run it while that day has unsynced edits on the tablet, open or not (offline, or the app closed before it synced). Sync is last write wins per day: the card replaces the tablet's unsynced page, whose copy goes to `files/sync_conflicts/`. If unsure, ask the user to sync the tablet first.
- Do not print the token or `local.properties`.
