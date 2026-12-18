# AGENTS.md

Notes for a coding agent working in this repository. Read this before changing code or docs. The human-facing overview is [README.md](README.md). The longer design notes in [PLAN.md](PLAN.md) describe intended work that is only partly built. Confirm a behavior in the source before you document it or build on it.

## What this project is

Diary (`and-diary`) is an offline handwritten journal for Android tablets and a stylus. Version 0.1.0. Application id `io.github.vquand.anddiary`. The debug build adds `.debug` to that id and installs with the label **Diary**.

There is one app, not a set of separate tools. A single root guide is enough. Sticker artwork has its own notes in [assets/stickers/README.md](assets/stickers/README.md).

The app's own code is [PolyForm Noncommercial 1.0.0](LICENSE). Dependencies keep their licenses. `gpui-mobile` is pinned to git revision `5fd54f4554263ae06753e90472c7f2e2ff5d7495`.

## Architecture

Rust draws the shell. Kotlin draws the page you write on.

- The Rust crate `and-diary-android` (library name `and_diary`, crate-type `cdylib`) is a GPUI app via `gpui-mobile`. It owns the calendar, pins, settings, and navigation.
- `DiaryActivity` is a `NativeActivity`. The manifest meta-data `android.app.lib_name` is `and_diary`.
- The writing surface is an Android view embedded as the GPUI platform view named `diary_ink` (`INK_VIEW` in `src/android.rs`). `dev.gpui.mobile.GpuiPlatformView` hosts it. `InkSheet` is that view.
- Ink uses AndroidX Ink `1.1.0-alpha12` (`ink-authoring`, `ink-brush`, `ink-geometry`, `ink-rendering`, `ink-storage`, `ink-strokes`). The pen is `StockBrushes.pressurePen()`. The brush is a custom round tip whose width responds to pressure and to the distance remaining in the stroke.
- Rust and Kotlin meet through JNI. Opening a day passes the ISO date as a platform-view parameter. Rust switches days and drives header scrubbing through `GpuiPlatformView` static methods (`switchDate`, `beginHeaderScrub`, `updateHeaderScrub`, `endHeaderScrub`); `DayScrubberPill` draws the scrubber. `DiaryActivity` statics handle `applySettings`, edge-to-edge insets, system dark mode, the system date format, and the Kotlin-to-Rust `nativeOnDateSelected` callback.

Do not assume the stack in PLAN.md's "fallback" section (Compose for the shell) is what runs. The current shell is GPUI.

## Layout

```
src/lib.rs                  module gates (android-only UI, shared logic under test)
src/android.rs              GPUI diary: calendar, day header, settings, JNI entry
src/calendar.rs             month index (1900, 300 years), saved-day and hanzi-badge scans
src/calendar_view.rs        month grid, hand-drawn rules, pin picker
src/pins.rs                 13 calendar pins, one byte per day
src/settings.rs             theme, toolbar mode, date format, palettes
src/settings_view.rs        settings page
src/stickers.rs             pin and hanzi-badge images embedded for GPUI
app/                        Android application module
  src/main/java/io/github/vquand/anddiary/
    InkSheet.kt             toolbar, paper, gestures, undo, tools
    LassoGeometry.kt        lasso hit testing and rotation math
    SelectionExporter.kt    save a selection to Pictures/Diary or copy it to the clipboard
    ClipboardImageProvider.kt  read-only provider for the copied PNG
    InkEntry.kt             .ink stroke file
    PaperItems.kt           .items JSON, sticker catalog, media copies, hanzi catalog
    PaperItemRenderer.kt    stickers, photos, media, hanzi cards on the page
    AttachmentPopovers.kt   sticker search popover and photo/video/audio picker
    ToolboxPopover.kt       ink color and size popover
    ToolbarChips.kt         pen, brush, and action chips
    ToolIcons.kt            drawn toolbar icons
    MediaPlayback.kt        inline audio, video in a dialog
    DayScrubberPill.kt      hold-to-scrub date pill
    DiaryBrushes.kt         pen, brush, eraser, swatches, sizes
    HanziPracticeDialog.kt  stroke practice UI
    HanziStrokeMatcher.kt   stroke scoring
    SongPractice.kt         song plugin: LRCLIB search with NetEase fallback, stroke bank, .song.json, lane practice view
    DiaryActivity.kt        NativeActivity, document picker, system bars, settings JNI
    LoadingScene.kt         launch overlay: tinted ink-brush art (drawable/loading_*.xml from tools/make_loading_art.py), moon as progress, until Rust calls onShellDrawn
    DiarySettings.kt        palette and toolbar preferences on the Android side
    CloudflareSync.kt       optional sync: transport, engine, sync_meta.json, token cipher
    SyncSettingsDialog.kt   Worker URL and token dialog
  src/main/java/dev/gpui/mobile/
    GpuiPlatformView.kt     platform view factory
  src/test/java/.../DiaryCoreTests.kt
assets/stickers/            catalog.json, classic WebP, sprite sheets
assets/hanzi/words.json     practice characters and normalized strokes
assets/hanzi/pinyin.txt.gz  word and character pinyin (CC-CEDICT CC BY-SA + Unihan kMandarin; tools/import_pinyin.py); packaged inflated as hanzi/pinyin.txt
assets/hanzi/info.txt.gz    Hán-Việt by pinyin and English meaning per character (hanviet-pinyin-wordlist MIT + Unihan; tools/import_hanzi_info.py); packaged inflated as hanzi/info.txt
assets/hanzi/outlines.bin.gz filled Kai stroke outlines paired with strokes.txt (Make Me a Hanzi, Arphic PL; tools/import_hanzi_outlines.py); packaged inflated as hanzi/outlines.bin. Song lane silhouettes, hints, and HanziPracticeDialog draw these
assets/hanzi/parts.txt.gz   components per character (stroke indices from Make Me a Hanzi; Vietnamese radical names from vi.wikipedia "Bộ thủ Khang Hi", other glosses from CVDICT) and glyph origin (Wiktionary via kaikki.org); CC BY-SA + Arphic PL, see PARTS_LICENSE.txt; tools/import_hanzi_parts.py after import_hanzi_info.py; packaged inflated as hanzi/parts.txt. HanziPracticeDialog lists them under the character
assets/hanzi/rare_han.ttf   Jigmo subset (CC0; tools/subset_hanzi_font.py after import_hanzi_parts.py) for rare characters parts.txt quotes; RareHanFont uses it only where the system font has no glyph
tools/data/hanzi_vi.jsonl.gz  Vietnamese translations (agy, checked to keep every Han character and each sound/meaning role) of the English texts parts.txt shows; tools/translate_hanzi_texts.py fills it, import_hanzi_parts.py reads it
app/src/debug/              HanziPreviewActivity (debug builds only): adb opens the character popup or checks a list of characters (log tag DiaryHanziCheck)
assets/hanzi/convert.txt.gz simplified <-> traditional, characters and the phrases character conversion gets wrong (OpenCC, Apache 2.0; tools/import_opencc.py); packaged inflated as hanzi/convert.txt
assets/fonts/               text item fonts, SIL OFL from github.com/google/fonts (licence beside each .ttf): patrick_hand, dancing_script, lora, mali; all cover Vietnamese. TextFonts loads them; the Worker build copies them to web/art/fonts
assets/ribbons/             song practice ribbons: traditional.webp (ink-wash lace), simplified.webp (embossed gold); generated art, tiled mirrored by ScriptRibbon
assets/hanzi/strokes.txt.gz stroke medians for ~9.5k characters (Make Me a Hanzi, Arphic PL; tools/import_hanzi_strokes.py); packaged inflated as hanzi/strokes.txt
app/src/debug/res/          debug-only overrides: label "Diary (debug)", red-framed icon
sync-worker/                self-hosted Cloudflare Worker (D1 + R2), scripts/setup.sh, and scripts/add-song.ts (adds a song card to a day from this computer with local.properties' URL and token; the song-practice skill in .claude/skills runs it)
sync-worker/web/            web companion served by the Worker: calendar with pins, day editor with the app's tools (editor.js; when it saves: saver.js), calendar art ported from calendar_view.rs (calendar.js), QR pairing (qr.js), .ink reader and writer (ink.js)
```

`app/build.gradle.kts` adds the repo-root `assets/` directory as Android assets and compiles the Rust library in `buildRustLibrary`.

## What is actually implemented

Trust the code over PLAN.md.

Shipped on the writing page:

- Pen, brush, eraser, select. Finger drawing is off until **Finger** is toggled. A finger otherwise scrolls.
- Palm rejection (`PalmGuard`): on the page, the song sheet, and the whole hanzi practice card, a finger touch is ignored while the S Pen hovers, within 1 s of the pen last being seen, or when its touch major exceeds 40dp. Debug builds log each decision under tag `DiaryPalm`.
- S Pen side button and `TOOL_TYPE_ERASER` erase. Samsung also sends motion actions 211–214 while the side button is held (`InkSheet` constants).
- With nothing selected, two fingers zoom (0.5×–4×), rotate, and pan the page at once (`Paper.pageGesture`). Rotation snaps to multiples of 45° within 6°. The page drawn on the desk is as wide as the view or the widest content, whichever is larger. Back at 1× and 0°, the pan resets and folds into the scroll offset. One finger still scrolls along the page's own axis. The view resets when the day changes, or from **Reset zoom and rotation** in the ⋯ menu (shown while the page is transformed), and is not saved.
- Pen and brush color, plus pen, brush, and eraser size, live in shared preferences `diary_toolbox`. The eraser has no saved color. Stroke color and brush kind are stored in the `.ink` file, so a later color change affects new strokes only.
- Undo and redo, 50 snapshots, in memory for the open day. The files on disk hold the latest saved state.
- Stickers, photo, video, audio, hanzi, and song cards as paper items.
- **Song** plugin (Settings → Plugins, off by default): search lrclib.net (falling back to NetEase Cloud Music when it has no usable hit or fails), pick a song with Han lyrics, and write it. Each lyric row shows the target text with small pinyin above each character (longest CC-CEDICT word match, so polyphones read in context), then a 64dp lane (2 rules) with a silhouette cell per Han character. Strokes use the calligraphy brush (`DiaryBrushes.calligraphyFamily`: slanted oval tip, so width follows direction; pressure widens, `InkDwell` pools ink where the pen is held; fast strokes thin; `.song.json` stores no brush, so changing `calligraphyFamily` restyles saved songs) and must match the next expected stroke in order; a wrong stroke is dropped and the expected one flashes. Fingers scroll the lyrics; a stylus writes. A pen tap on a character (lane cell or model character) selects it; a row of three buttons floats above its pinyin: hint (next stroke, or the whole stroke order of a finished character), info (`HanziPracticeDialog` with `practice = false`: large character, pinyin, Hán-Việt, meaning, stroke-order animation, then its components, coloured by role in the strokes (meaning red, sound blue), and its Wiktionary origin in Vietnamese), and rewrite (clears its ink and makes it current). LRCLIB has no script filter, so a picked song is converted to simplified on the device (`HanziConvert`); the fetched text stays in `orig`. The header button (繁體 / 简体) switches script, taking `orig` when it is already in that script; ink on characters that change form is dropped after a confirmation. A ribbon under the header, outside the scroll, shows the current script. Progress saves after each finished line and on close. A song card with `score > 0` lights the calendar hanzi badge. Selected, a song card has a size handle on its left edge (app and web): title only (72dp), 4 lyric rows that scroll inside the card (finger on the tablet, wheel in the browser; not saved), or every row. Each row is one 32dp ruled line, its text shrunk to fit the width, and the card snaps to the rules. The size is the item's height alone (`SongCardSize`; editor.js `SONG_CARD`, checked by parity.test.ts).
- Select: freehand lasso over ink and items (with a mouse, click out a polygon: click the first corner or double-click to close, right-click to drop it), drag to move, corner handle to resize with the aspect ratio locked (audio has no resize handle), delete handle. Two fingers rotate, pinch-scale, and pan the selection. Item `rotation` is stored in `.items`. Tap an audio clip to play it on the page, a video to open it in a dialog, or a hanzi card to practice. The practice card writes with the Song lane's calligraphy brush, ignores a resting palm anywhere on the card (`PalmGuard`; `PalmScrollView` sends a palm that lands beside the grid to the grid, so it neither scrolls the card nor presses a button), keeps the writer's matched strokes, and does not close on a touch outside it (✕ or Back close it).
- **Export selection** (⋯ menu, with a selection) writes the current selection to `Pictures/Diary` as PNG, JPEG, or WebP. With no selection the item reads **Export diary** and exports the whole page: the view width (wider if content written in landscape sticks out), from the top to the lowest stroke or item plus three ruled lines (96dp). Its dialog previews the current viewport, cropped to fill the frame. Imported photos are re-encoded as WebP.
- The copy handle at the selection's top-left corner (right of the contour gear) opens the same dialog in copy mode: background only, then **Copy to clipboard**. The PNG goes to `cache/clipboard/` (only the latest is kept) and is served read-only by `ClipboardImageProvider` (`${applicationId}.clipboard`, not exported). The last format and background persist in `diary_toolbox` (`export_format`, `export_background`).
- The page is one ruled sheet that grows as you write. `sheetHeight` starts at `height * 2` and grows to the lowest stroke or item plus one viewport (`contentExtent`). It never shrinks while the day is open, and resets when a day loads. Horizontal guides are drawn every 32dp. There is no paper-template picker and no multi-section page.
- **Delete this diary** clears that day's ink, items, and copied media after confirmation. It does not remove the calendar pin.

Shipped around the page:

- Vertical month list, Monday-first grids, today ring, entry dots for `YYYY-MM-DD.ink` or `.items`.
- Hanzi badge when an items file contains a `"kind":"hanzi"` or `"kind":"song"` object whose `score` is greater than 0.
- Long-press (and secondary click) opens the pin picker. Pins and dots are independent.
- Optional Cloudflare sync of entries, media, pins, and settings to the user's own Worker (Settings → Cloud sync). Last write wins per day; unsynced local edits that lose are copied to `files/sync_conflicts/`.
- Web companion at the Worker's URL, signed in by scanning its QR code from Settings → **Sign in a browser** (see Data on device). Its calendar is a vertical month list like the app's (right-click a day for its pin). A day opens in an editor with pen, soft brush, the five bank brushes, whole-stroke eraser, lasso select (move, aspect-locked resize, rotate, delete), typed text, washi tape, stickers, and photo/video/audio upload (photos become WebP), with undo. Ink is drawn with round pressure-scaled lines; brush textures are not reproduced. With the Song plugin on, **Song** searches LRCLIB from the browser, then NetEase through the Worker (`GET /v1/lyrics/netease`, `src/netease.ts`: NetEase sends no CORS headers) when LRCLIB has nothing, as the app does (abroad NetEase answers the Worker with no hits, so **Paste lyrics instead** takes lyrics from anywhere, `source` `manual`); it converts to simplified with `convert.txt.gz`, and adds the card and its `.song.json` with no ink, to write on the tablet (`song.js`). Washi tape and Song show only when the tablet's synced settings enable them. **Settings** (`#settings`, `settings.js`) shows the tablet's synced settings read-only. Not yet in the browser: adding hanzi and contour cards (they show as cards).
- Settings: theme auto/light/dark, toolbar icon-only / icon-and-label / label-only, seven date formats. Rust saves `files/settings.txt` and pushes palette integers to Kotlin.

Still only in PLAN.md: choosable paper templates (blank, ruled, square grid, 田字格) and section stacking, guide spacing and paper color, backup and restore, clipboard image paste. Photos, video, and audio already arrive through `ACTION_OPEN_DOCUMENT`.

## Data on device

All of this is app-private internal storage (`context.filesDir`). `android:allowBackup="false"`. The manifest requests `INTERNET` and `ACCESS_NETWORK_STATE` for two optional features: the self-hosted Cloudflare sync (`CloudflareSync.kt`, `sync-worker/`), which makes no request until the user saves a URL and token in Settings, and the Song plugin's lyrics search, which sends only the typed query to `lrclib.net` (`LrclibClient`) when the user taps Search; the web companion sends only the typed query to the same endpoint, from the browser (its CSP allows `connect-src https://lrclib.net`), and on the same fallback asks its Worker, which sends the query and its top six song ids to `music.163.com` (8 s timeout each, lyric requests in parallel). Only when LRCLIB has no usable hit or cannot be reached does `NeteaseClient` send the same query to `music.163.com`, then fetch lyrics for up to six of its top song ids there (shorter timeouts, no new fetch after 15 s). These NetEase endpoints are unofficial and keyless; they may change, and outside China they can answer with an encrypted body, which counts as no hits. No other lyrics source is allowed. The Worker also serves a web companion (`sync-worker/web/`, `sync-worker/src/web.ts`). A browser shows a `diary-pair:<32 hex>` QR code. **Sign in a browser** (Settings, and the sync dialog) scans it with the Google Play services code scanner (`play-services-code-scanner`; no camera permission). After the user confirms the six-character check code, the app posts the code and its screen density to `/v1/web/approve` with the bearer token. The browser then gets a 30-day session cookie. It allows what the app does with days, media, and pins (`sync-worker/web/editor.js` writes ink with the app's tools, items, media, pins, and deletes days), but not `PUT /v1/settings` or `/v1/web/*`. The Worker rejects browser items `decodeItemsJson` cannot read (unknown kind, missing fields). Only one device is assumed to edit a day at a time; a browser save on an old base gets 409 and the page reloads. Each day row carries `appUpdatedAt`, the `updatedAt` of the last app write. A browser write that changes only `text` items (same ink, same other items) keeps it; any other browser write sets it like an app write. When a dirty day's base equals the server copy's `appUpdatedAt`, the server copy is that base plus browser text, so the app merges it (`WebTextMerge`: local items win, text words/style/size from the browser) instead of replacing the page. **Sign out all browsers** calls `DELETE /v1/web/sessions`. The manifest removes ML Kit's `datatransport` backends so the scanner sends no usage logs from this app. Sync state lives in `files/sync_meta.json`. Credentials sit in shared preferences `diary_sync_config`, with the bearer token AES-GCM encrypted under an Android Keystore key (`TokenCipher`). It declares `WRITE_EXTERNAL_STORAGE` with `maxSdkVersion="28"` so Gallery export can work through Android 9; newer releases use MediaStore. Do not add analytics, accounts, or any other network use, and do not turn backup on, unless the task explicitly changes that product decision. Do not log diary contents.

| Path | Format |
| --- | --- |
| `files/entries/YYYY-MM-DD.ink` | Big-endian (`DataOutputStream`). Magic `0x41444931` (`ADI1`), then a stroke count, then records. Each record is brush kind (1 byte; 0 pen, 1 soft brush), ARGB color, size, epsilon, payload length (int), then that many AndroidX `StrokeInputBatch` bytes. The 17-byte record header is the kind byte plus four 4-byte fields. Empty days delete the file. |
| `files/entries/YYYY-MM-DD.items` | JSON array of `{id, kind, ref, label, durationMs, x, y, width, height, rotation, score}`. `rotation` defaults to 0. Kinds: `sticker`, `photo`, `video`, `audio`, `hanzi`, `contour`, `washi_tape`, `song`, `text`. A `text` item (typed in the web companion) holds its text in `label`, wrapped at `width`, and its style in `ref` as `font|sizeDp|AARRGGBB` (`TextStyle`; empty parts fall back to the system font, 20dp, palette text). Lines are 32dp, or 64dp when the size is over 24dp; it moves and rotates but does not resize. App versions before `text` cannot read a day that has one. |
| `files/media/YYYY-MM-DD/` | Copies of picked media. Item `ref` is the filename. Unused files are pruned when leaving a day. |
| `files/media/YYYY-MM-DD/<uuid>.song.json` | Song practice, `v` 1: `title`, `artist`, `source` (`lrclib:<id>` or `netease:<id>`), `lines`, optional `orig` (the fetched lines when `lines` were converted; same length per line), and `ink` (`l` line, `c` char offset, `k` ARGB, `s` score, `b` base64 `StrokeInputBatch` in the cell's 0–100 box). Every save writes a new file and swaps the item `ref`, as contours do. The item stores the Han character count in `durationMs` and the mean stroke score in `score`. |
| `files/pins/YYYY-MM-DD.pin` | One byte, the `Pin` discriminant (1–13). Ids are stable. |
| `files/settings.txt` | `theme=`, `toolbar=`, `date_format=` lines. Missing file means defaults. This is the source of truth. |
| `files/sync_meta.json` | Sync cursor and per-day, pin, media, and settings `updatedAt`/dirty/sha256 state. Deleted when the sync URL changes or sync is disconnected. |
| `files/sync_conflicts/YYYY-MM-DD/<ms>/` | Copy of a day's `.ink`, `.items`, and `media/` taken when a newer remote version overwrote unsynced local edits. Outside `entries/`, so it never shows a calendar dot. |

Writes go through a temp file or `AtomicFile`, then rename. Calendar dots appear only for exact `YYYY-MM-DD.ink` / `.items` names, not for `*.ink.new` or non-canonical dates. Keep that strictness.

Shared preferences sit beside those files. `diary_toolbox` stores pen and brush color and size, eraser size, and the last selection export format and background. `diary_app_settings` stores `theme_mode` and `toolbar_mode`, written when Rust calls `applySettings`. It does not store the date format. Treat `files/settings.txt` as the source of truth and the preferences as the Android-side mirror.

Sticker ids in `assets/stickers/catalog.json` are what saved items store. Classic pin artwork filenames match `src/pins.rs` and are `include_bytes!`'d as WebP in `src/stickers.rs`. Renaming a file or reusing an id for different art changes old diaries. See [assets/stickers/README.md](assets/stickers/README.md).

Hanzi strokes in `words.json` are normalized points in a 0–100 box. `HanziStrokeMatcher` scores a traced stroke against those points. The calendar badge depends on `score > 0` in the items JSON.

## Build and test

CI (`.github/workflows/ci.yml`) is the source of truth:

```sh
cargo test --locked
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

Host requirements:

- Linux x86-64. `buildRustLibrary` calls `toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang`. Other host OS layouts will fail that check until the path is updated.
- JDK 17 (what CI uses). `compileOptions` target Java 17.
- `ANDROID_HOME` with SDK Platform 36, Build-Tools 36.0.0, NDK `26.3.11579264` (`ndkVersion` in `app/build.gradle.kts`).
- Rust stable new enough for edition 2024, plus `rustup target add aarch64-linux-android`.
- `local.properties` may set `sdk.dir`. That file is gitignored.

The Rust task always builds `--locked --release` for `aarch64-linux-android` and copies `liband_diary.so` into `arm64-v8a`. `minSdk` is 26, `targetSdk` and `compileSdk` are 36, `abiFilters` is `arm64-v8a` only. Linker flags include 16 KB page size.

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`.

Release APK: `app/build/outputs/apk/release/app-release.apk`. It is signed when `local.properties` has `diary.release.storeFile`, `diary.release.storePassword`, and `diary.release.keyAlias`. The owner's keystore lives outside the repo, in `~/.config/and-diary/`. Losing it means installed release apps can no longer be updated. `local.properties` can also hold `diary.sync.url` and `diary.sync.token` (from `sync-worker/scripts/setup.sh`). Gradle bakes them into `BuildConfig.SYNC_URL` and `BuildConfig.SYNC_TOKEN` for both build types, so an APK built on that machine must not be shared.

`cargo test --locked` runs the host tests in `calendar`, `pins`, and `settings`. Android UI modules are `cfg`'d out off Android. Kotlin unit tests are plain JVM tests in `DiaryCoreTests` and do not need a device.

## Conventions

- For new UI, take colors from `settings::Palette` (`LIGHT` / `DARK`) on the Rust side and from `DiaryPalette` on the Android side. The writing sheet, including `PaperItemRenderer`, currently paints with `DiaryPalette.LIGHT`, so the page stays ivory while the toolbar, popovers, header, and system bars follow the theme. A few surfaces stay light in the dark theme: `HanziPracticeDialog` uses its own hardcoded colors, and the delete-day and video `AlertDialog`s use `DiaryTheme`, which extends `Theme.Material.Light.NoActionBar`.
- For new Android copy, add strings in `app/src/main/res/values/strings.xml`. Calendar and settings copy is mostly hardcoded in Rust. `HanziPracticeDialog` and `PaperItemRenderer` also hardcode a few English status lines. Put new copy with the neighboring text instead of adding another hardcoded island.
- Keep entry files independent of the GPUI shell so a later UI change can still read them.
- Prefer the existing atomic write pattern for anything stored in `filesDir`.
- Images are WebP. Bundled artwork (stickers, washi tape, pins) ships as `.webp`. Every image that enters `files/media` is re-encoded to WebP on import (`PaperItemsStore.importPhotoAsWebp`, `webpCompressFormat()`). Never store the picked original or add a PNG/JPEG path for stored images. The PNG and JPEG choices in **Export selection** / **Export diary** are Gallery export formats only.
- Sync blobs are content-addressed by sha256. The worker passes it to R2 `put`, which rejects mismatched bytes, and the client checks the `X-Content-Sha256` header on download. `synced_at` is a cross-table monotonic counter assigned inside each write statement; keep the `/v1/changes` high-water read before the row queries.
- Sync pushes each item on its own, so one failure never blocks the rest. A dirty open day (`setActiveOpenDate`) is still pushed. Pulling it goes through `OpenDayGuard`: only while its sheet is settled (no touch or save since it loaded, no dialog open, no stroke or background save in flight), checked on the main thread, which freezes the sheet around the write and then reloads it. Otherwise the pull waits until the sheet closes. Media over 100 MB (`MAX_UPLOAD_BYTES`, the Cloudflare body limit) stays on the device. `SyncMetaStore.forDir` is the only way to open the sync state, because every caller must share one lock and cache. `CloudflareSyncManager` runs syncs on a single-thread executor; never hold a lock the UI thread takes while a sync is running.
- The web editor copies the pin list, ink swatches, and pen/brush/eraser/bank brush settings. `sync-worker/test/parity.test.ts` fails when they drift from `src/pins.rs`, `BrushBank.kt`, or `DiaryBrushes.kt`; update both sides together.
- Pin ids, sticker ids, the ink magic number, and the items JSON keys are on-disk formats. Bump them only with a compatible reader.
- `Cargo.lock` is committed. Gradle invokes cargo with `--locked`.
- Do not commit `target/`, `app/build/`, `.gradle/`, `local.properties`, or `docs/screenshots/`.

## Personal data

Do not commit screenshots, or a device's `files/entries` or `files/media`. `docs/screenshots/` is gitignored.

## Safe changes

- Read PLAN.md as a wishlist. Implementing a planned feature is in scope only when the task asks for it. Documenting it as already shipped is not.
- UI, storage, and JNI are easy to break together. A calendar dot, a pin, and a hanzi badge are three different signals. Test the one you touched.
- `gpui-mobile` touch input does not provide pen pressure. Pressure stays on the Android ink view. Do not move live inking into GPUI.
- `DiaryActivity.onCreate` calls `System.loadLibrary("and_diary")` before `super.onCreate`. NativeActivity loads the library without registering it with the class loader, so without that call every Kotlin `external fun` fails with "No implementation found".
- JNI callbacks into Rust run on Java threads, not the GPUI thread. They may only set the `PENDING_*` statics and call `wake_shell()`. Never call `window.request_frame()` or other GPUI APIs from them.
- The platform view id `diary_ink` and the native library name `and_diary` are a contract between the manifest, Gradle, and Rust. Rename them together if you ever rename them.
