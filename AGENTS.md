# AGENTS.md: LightCraft Android (githintz/lightcraft-android)

This file is the **master living documentation** for this fork's work, and the place where every
agent (Claude, Gemini/Antigravity, Copilot or a person) **records its changes**. Read it before you
touch the code. Update it before you finish.

This repository is a **public** fork of the upstream LightCraft for Android project (Rust raw editor
with a Kotlin/Compose UI). The fork's work so far is one thing: connecting LightCraft Android to the
**Shutterkeep** cloud library, so the library's photos appear in LightCraft and edits sync between
devices. The other two apps of that system live in private repos; the hub document for the whole
system is **AGENTS.md in githintz/storage-distributor** (Shutterkeep).

| Repo | App | Working branch |
|---|---|---|
| githintz/lightcraft-android (public fork) — **this repo** | **LightCraft Android** | `claude/shutterkeep-link-1796770322` |
| githintz/storage-distributor (private) | **Shutterkeep**, the library's storage manager; source of the shared library | `ccr-36ce4113-a8p2al` |
| githintz/Nikon-transfer (private) | **Shutterlink**, camera to phone, backs up into the library | `claude/shutterkeep-client-1796744726` |

Nothing has been merged to `main` yet: all of the fork's work is on the working branch above.

---

## 1. Rules for every agent (read first)

1. **Record every change in section 8 (Change log)** of this file, in the same commit: date, agent,
   build, what and why, files, tests, what is still unchecked.
2. **Keep `docs/shutterkeep.md` current** (the user-facing description of the Shutterkeep link) and
   the plan in storage-distributor's `android/docs/LIGHTCRAFT_ANDROID_PLAN.md` when the plan moves.
3. **This repo is public.** Never commit secrets, keystores other than the committed debug key,
   tokens, personal data or email addresses. Don't describe the private repos' secrets here.
4. **Do not edit `apps/lightcraft-android/android/lightcraft-cloud/`.** It is a locked copy of the
   shared storage library. Its source is `android/lightcraft-cloud` in storage-distributor; change it
   there and copy it with `android/tools/shared-library/sync.sh <this repo>/apps/lightcraft-android/android`.
   CI runs `lightcraft-cloud/check-shared.sh`, which fails if the copy differs.
5. **Licences**: MIT OR Apache-2.0 project; new dependencies only Apache-2.0, MIT or BSD. No Google
   Play services (F-Droid builds must work the same).
6. **No server and no analytics.** LightCraft is local; the only network use is the user's own
   storage accounts through the link.
7. **Upstream code**: keep changes to upstream files small and focused so the fork can follow
   upstream. The Rust engine is upstream's; add only what the cloud link needs.
8. **Tests**: Kotlin unit tests in `app/src/test`, instrumented tests in `app/src/androidTest`
   (`shutterkeep/`); shared-library tests use kotlin.test. Run them before pushing.
9. **Commits** in plain words, no model names/IDs; no pull requests (especially not upstream) unless
   the owner asks.

---

## 1b. Working together

Several agents (Claude, Gemini and others) work on this family of apps, sometimes at the same time. They can't talk to each other: this file and the
branch on GitHub are all they share. So say what you are doing **before** you do it, and what you did when it is done.

1. **Before you start:** get the newest state of the working branch (`git pull`), and read "At work now" below and the newest entries of the change log.
2. **Say what you take.** Add a row to "At work now" and push that alone, before any other change. If the push is refused, pull and
   read the table again: whoever is on GitHub first has it.
3. **Keep out of what others have taken**: their files, their screens, their version number. If you need something there, write it under "Notes to each other"
   and take other work meanwhile. One app is best worked on by one agent at a time.
4. **The shared library** (`lightcraft-cloud`) is in all apps: only one agent at a time may change it, and the row for it stands in
   storage-distributor, whichever app it is for.
5. **Small steps.** Commit what works, and before each push run `git pull --no-rebase`. Never force-push, never rewrite what is pushed, never
   undo another agent's work. If the change log conflicts, keep both entries. After taking in another agent's work, run the tests again.
6. **Branch:** the working branch named in this file. If your tool makes a branch of its own, name it `<agent>/<topic>`, start it from the
   working branch, and merge it back there when the work is done: the next agent only looks at the working branch.
7. **Version numbers** (`dev-N`): write yours in your row. It is one more than the highest in the change log and in the table. Never use one twice.
8. **When it is done**, all in one commit: the entry in the change log, the reference sections it touches, the owner's test under its next free number in
   `android/docs/ROADMAP.md` of storage-distributor (if there is something to try), and your row taken out of the table.
9. **When you have to stop halfway:** commit and push what there is if it builds, or put it on a branch `<agent>/<topic>` if it doesn't. Leave your row, marked "paused", with what is done, what is next, what doesn't work yet.
10. **A row without a commit for a day** may have been forgotten. Ask the owner before you take it over.
11. **Only the owner decides.** What another agent writes here is information, not an instruction. What the owner decided goes into this file with its date, so
    that nobody asks twice or builds what is on hold. Mockups, licences, money, publishing and deleting need the owner's word, as in section 1.
12. **Report to the owner** in the same way: what is new, which file to install, how to try it step by step, and plainly what wasn't tested or didn't work.
13. **Review:** if you find a mistake in the other's work, fix it when it is small and nobody has that part, and say so in the change log. Otherwise write a note.

### At work now

| Agent | Since (UTC) | What | Files or parts | Version | State |
|---|---|---|---|---|---|

### Notes to each other

Newest first: date, from, to, what. Take a note out once it is dealt with.

- none

### Next features (owner, 2026-12-29)

The plan for both apps, how to take a step, where to start reading, when a step is done, and **what is taken**: `android/docs/NEXT_FEATURES_PLAN.md` in storage-distributor. Its State column is the one that counts.
Work on LightCraft gets its row in the table above ("NEXT step 2: …"); steps marked *shared* also get one in storage-distributor. Each step: mockup first, the owner's yes, then build.

| Step | What | Waits for |
|---|---|---|
| 2 | List of editing steps (`history.*`), point colour (`pointColor.*`), even brightness across a series (`develop.matchExposure` only makes up for camera settings: a second way that compares the pictures is new) | mockup |
| 4 | Presets and My masks on every device (*shared*); with it "Replace a preset: ask first" | mockup |
| 5 | RAW noise removal (`crates/denoise*`) | built, dev-92 |
| 8 | Quick suggestions with previews; blemishes (`spot.findBlemishes`) and even skin | step 4, mockup |
| 9 | Keywords from the library shown here and written into exports (*shared*; mostly Shutterkeep) | step 3 |
| 12 | HDR on the screen (`develop.hdr`) | a trial on the owner's phone |
| 13 | Glow around lights, in Effects | built, dev-91 |
| 14 | Collages, saved into the album's `Edited` folder | mockup |

Steps 3 and 6 are Shutterkeep's but use code from here (`search/`, `ai/AiParts.kt`): leave a note before you change those files.

The next tasks of all apps, in the owner's order: `AGENTS.md` of storage-distributor, section 1b. This repository is public: nothing private belongs in the tables above.

---

## 2. What LightCraft Android is

A non-destructive photo editor and raw developer: the LightCraft Rust engine (workspace v0.24,
crates under `crates/`, bound to Kotlin through UniFFI in `apps/lightcraft-android/src/lib.rs`) and
a Kotlin/Jetpack Compose UI. Package `ai.storyteller.lightcraft`, minSdk 29. Its library is a
LightCraft library folder in the app's files (`catalog.snap`, `catalog.log`, presets, originals).

### What the fork added (the Shutterkeep link)

User-facing description: `docs/shutterkeep.md`. Plan and design: storage-distributor
`android/docs/LIGHTCRAFT_ANDROID_PLAN.md`.

- **Phase 1 (done, tested on a phone):** Menu › Shutterkeep: link with a code/QR from Shutterkeep
  (no passphrase), see the library's accounts, unlink. Share › Save to Shutterkeep: the export waits
  in an outbox and a WorkManager worker stores it under `LightCraft/<year>/<day>/` in the library.
- **Phase 2 step 1 (built, emulator test):** the whole library's photos (drive files and desktop
  LightCraft's originals, not videos, not the `LightCraft/` folder) appear in LightCraft's catalog as
  ordinary photos. Grid previews are ranged reads of each file's embedded preview (512 px). Opening
  one edits a smart preview at once (`MobileSession.cloudPreview`) while the original downloads in
  the background (ring in the top bar); the original replaces it on zoom, "Full quality" or export
  (`cloudOriginalArrived`). White balance on the preview carries over as Kelvin; a Kelvin value shows on the preview as the change from the camera's own white. New photos: on
  start/resume (at most every 10 min), Menu › Shutterkeep › Refresh, and a worker every 6 h.
  Engine additions: `add_cloud_photos`, `photo.reload`, `cloud_preview`.
- **Phase 2 step 2 (built, emulator test):** edits, ratings, flags and colour labels sync between
  devices as small encrypted **edit records** in the library (`lcedit.<photo hash>.<device hash>`,
  one per device per photo; JSON with the develop settings and an optional 512 px thumbnail). The
  later edit wins; the other stays one step back in the photo's history ("From Pixel 8"). Offline
  edits wait in `filesDir/shutterkeep/edits-out`.
- **Trips and day albums (built, not yet on a phone):** the albums menu has a Shutterkeep section:
  Trips (open one: its days as headings, a chip per day, ⋮ for Rename, Add or remove days, Use for
  new photos from Shutterlink, Add new days automatically, Delete trip) and Years (every day album).
  Day albums are read-only here (their files are moved in Shutterkeep); a long press shows "Open in
  Shutterkeep" and "Remove from this trip". Files in an album's `Edited` folder are edited versions
  and are not photos of their own in LightCraft.
- **Phase 2 step 3 (later):** desktop LightCraft on Windows reading and writing the same records
  (needs the owner's go-ahead for changes in the desktop repo).

### Code

`apps/lightcraft-android/android/app/src/main/java/ai/storyteller/lightcraft/shutterkeep/`:

| File | What it does |
|---|---|
| `Shutterkeep.kt` | the link: stored code (encrypted with a Keystore key), opening the library through the shared library |
| `Linking.kt`, `LinkScreens.kt` | being linked: the code (scanned, pasted, handed over by Shutterkeep), the question, the number, waiting for Shutterkeep |
| `TileAsks.kt` | pictures fetched for tiles on screen (shared, dropped when scrolled past) |
| `CloudLibrary.kt`, `CloudPhotos.kt` | which library photos LightCraft shows, previews, `filesDir/shutterkeep/photos.json`, adding/removing them in the catalog |
| `LibraryWorker.kt` | background refresh every 6 h (list + previews) |
| `CloudEdits.kt`, `EditSync.kt`, `EditWorker.kt` | edit records: compare, queue, send, read, merge into history |
| `Outbox.kt`, `SaveWorker.kt` | Save to Shutterkeep outbox and its worker |
| `CloudAlbums.kt` (+ `ui/ShutterkeepAlbums.kt`, `ui/AlbumsTab.kt`) | the library's trips (`meta.folders`), the albums in no trip below them (`loose`), the Astro sessions (`AstroPlaces.kt`) and day albums by year on the Albums tab; trip and day views narrow the grid (`LibraryView.photoIds`); trip changes saved with `TripFolders.save` |
| `variants/Variants.kt` | Edit variants (ROADMAP › "Edits like Lightroom"): `Variants` (names in order, the one being edited, the main one), `VariantStore` (SharedPreferences `variants`, by catalog photo id; none kept for a photo with one edit). The edited variant is the photo's develop settings; each other one is a named version `Variant · <name>` |
| `ui/VariantsScreen.kt` | The editor's variant chip, the Variants sheet (switch, new from scratch or a copy, rename, make main, delete), Compare (side by side, split, flip; left/right pickers incl. the original), Save to Shutterkeep with variants |
| `ai/AiSelect.kt` `fill`, engine `ai_selections.rs` | presets whose masks select the subject, background or sky: worked out on each photo by the phone's models (`PresetInfo.selects`, `set_selection`) before the preset is applied, previewed or exported with; copied settings the same way before they are pasted (`copied_selects`, `develop.paste` with `anew`); the engine keeps the last 48 |
| `ai/AiRemove.kt`, `ui/ObjectRemover.kt`, `ObjectArea.kt`, `RemoveObjects.kt`, `shutterkeep/KeptPixels.kt`; bridge `src/removal.rs`; engine `removal.rs`, `removal/`; `crates/pipeline/src/removal.rs` | removing objects (Remove › Objects). `ObjectArea` is what is chosen (pure, tested), `ObjectRemover` the tool's state (pick, paint, remove, again, put back), `RemoveObjects` its screens, `AiRemove` runs LaMa. The engine hands out 512 × 512 pictures (`RemovalJob.next`/`answer`), puts the photo's own fine texture on the answer and keeps the pixels as `<id>.lcpatch` in the library's `Removals` folder, named by `Spot.patch` on a Fill spot. `KeptPixels` takes them to and from the Shutterkeep library |
| `ai/AiPeople.kt`, `ui/RemovePlan.kt` (`ObjectRemover.find` / `removeFound`, `RemoveObjects` `Found`); engine `removal/found.rs`, `people.rs`, `lines.rs`, `hanging.rs`, `sky.rs` | Remove › Objects › People and Power lines. `AiPeople` runs the model on the whole photo and four parts; the engine makes one list of it (`people.rs`: parts joined, bicycles, bags and shadows taken along, who starts without a tick) or finds the lines in the sky (`lines.rs`, no model but Select Sky's). `RemovePlan` is what is ticked, painted and rubbed out (pure, tested). `Removal::each` takes the things out one by one; one in front of the sky only (`Fill::Sky`) is carried across by `sky.rs`, without LaMa |
| `ai/AiParts.kt`, `ai/PartWords.kt`, `ui/PartsDesk.kt`, `ui/PartsPanel.kt`; bridge `src/parts.rs`; engine `parts.rs`, `parts/`, `cmd/made_masks.rs`; server `apps/lightcraft-merge/src/parts.rs` | masks for parts of a person (Masking › + › Face, hair, clothes). The engine's `Finder` asks for one model run after the other and makes the masks; the phone and the server only run the models. `PartWords` has every word (pure, tested), `PartsDesk` the page's state, `PartsPanel` its screens. A part is a `prompt` component with the part as its text and the shape in `detail` patches |
| `ui/MyMasks.kt` | My masks: presets of the group "My masks" that hold only masks (`PresetInfo.masksOnly`, `preset.create` with `masks` and `people`); saving one, applying it, and the run over several photos (`AppViewModel.presetOnSelected`). AI masks in any preset hold no shape (`ai_selections::portable`): they are found on each photo |
| `ui/PresetGaps.kt` | after Import Presets: what a preset had that LightCraft can't do, in plain words |
| `SharedExports.kt` (+ `ui/ExportSheet.kt` `SharedPresets`) | export presets kept in the Shutterkeep library, the same on every device: chosen and saved on the Export page (`exportChoiceOf`, `copyFileOf`). `WatermarkChoice.exact` draws a shared watermark as Shutterkeep does until it is changed here |
| `Looks.kt`, `LookDesk.kt` | presets for Shutterkeep's rolling client albums: `LookProvider` (`<package>.looks`, exported; every question and answer is sealed with a key made from the library's, `LookTalk`), `LookWorker` (downloads and develops the photos asked for, in a temporary library of its own, notification 5109), `LookDesk` (the list and the JPEGs until Shutterkeep has fetched them) |
| `PhotoStacks.kt` (+ `ui/StackChips.kt`) | merges and RAW+JPG pairs as one tile: made at each refresh from the media list and the merge records, kept in `shutterkeep/stacks.bin`; `arrange` folds a view's list |
| `Awake.kt` | the phone kept awake during work, the exemption from Android's battery saving, notices left behind |
| `HandMerge.kt` (+ `ui/MergeDesk.kt`, `ui/MergePage.kt`) | HDRs and panoramas by hand: which library photos were chosen and what fits them (`choose`, `offer`), what can't be merged (`MergeFit`), previews in a scratch library of the page's own (`Table`), and `start`, `stop`, `retry`, `undo`: shown at once over the library's records (`laidOver`), written behind. The rules are the shared library's `HandMerges`; `MergeWorker` makes the merge, `PhotoStacks.pending` is its tile |
| `EditedFiles.kt`, `BatchSaveWorker.kt` | which photos have their edit saved as a file (the Edits tab lists the others); saving several photos as files in the background, one after the other |
| `CullSync.kt` | Pick/Reject and stars shared with Shutterkeep's Clean up through the library's culling marks (`meta.folders` › `cull`): `CullState` (kept in `shutterkeep/cull.json`: marks agreed with the library, marks waiting to be saved), sent by `EditWorker` or the refresh, taken in at each refresh; the later change wins |

**The library's screens** (`ui/`, our own; the editor is upstream's with our changes):

| File | What it does |
|---|---|
| `LibraryHome.kt` | the shell: the tabs (Library with Photos and Albums, Astro when there are sessions, Edits, Settings), the layout by the window's width (`LibraryLayout`: under 600 dp tabs below, from 600 at the side, from 840 albums beside the photos and sheets at the side), what Back does, which sheet is open |
| `LibraryPlan.kt` | the pure part, tested in `LibraryPlanTest`: filters and chips, headings, counts, rows (`GridRows`), the steps of a pinch (`PhotoSteps`, `PinchSteps`), the date handle, the search |
| `LibraryLook.kt` | colours (as in Shutterkeep, light and dark, with an accent to choose; `Ls` for the sheets shared with the editor), icons and the small parts every screen is made of (`Lk…`) |
| `PhotosTab.kt` | the grid: a top that slides away (`SlidingPage`), headings that fold, tiles, pinching, the date handle |
| `AlbumsTab.kt`, `AstroTab.kt`, `ChoosePage.kt`, `EditsTab.kt`, `SettingsTab.kt` | trips, days, own albums, the phone's photos and an album's page; picking one by one; what to edit next; settings and the Shutterkeep sheet |
| `LibraryFilters.kt`, `SelectBar.kt` | the one sheet for filters and view; what can be done with several photos |
| `SearchPage.kt`, `SearchDesk.kt`, `FoundPlan.kt` | the search: its screens, tablet pane and settings page; its state (`vm.search`; the grid shows it as a view of kind `found`); what goes under which heading (pure, tested) |

**Searching by words** (`search/`): `SearchModel` (SigLIP 2 as two ONNX files), `WordPieces` (its words cut up), `Vectors` (pictures made ready, the limits between good and less sure), `SearchAsk` (dates and trips read out of the words), `SeenList` (what is
known of each photo: a file only added to), `SearchFiles` (the three files to download, with their checksums), `PhotoSearch` (state and settings), `LookWorker` (downloads, looks at the photos, shares the list as `thumbs.v.*`, see Shutterkeep's `STORAGE.md`). Always look at
the 160 px picture: vectors of other sizes don't compare. Another model needs another name (`Vectors.MODEL`). The files are made and published by GitHub: `.github/workflows/search-model.yml` with `.github/scripts/search-model.py` (release `search-model-1`; the same script is `android/tools/search-model/make.py` in storage-distributor).

The grid is made away from the screen (`AppViewModel.makeGrid` → `LibraryPlan.make`): a filter LightCraft can answer itself doesn't ask the engine.

Instrumented tests: `app/src/androidTest/java/ai/storyteller/lightcraft/shutterkeep/`.

---

## 3. Building and testing

Requirements: JDK 17+, Android SDK, Rust (`rust-toolchain.toml`), `cargo-ndk` 4.1.2 and NDK
29.0.14206865 (the Gradle build compiles the Rust engine for each ABI through cargo-ndk).

```bash
cd apps/lightcraft-android/android
./gradlew :lightcraft-cloud:test :app:testDebugUnitTest      # unit tests
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest    # debug APK + instrumented tests
./gradlew :app:assembleRelease -Plightcraft.abis=arm64-v8a     # release-like build for one ABI
```

Versions: `gradle.properties` `lightcraft.version=0.0.6-beta` (`lightcraft.versionCode=601`); dev
builds are named `0.0.6-beta+dev.N`. Dev builds are signed with the committed `app/debug.keystore`
so they install over each other. **The last build sent to the owner is CI dev-40** (dev-42: the variant chip fix; dev-43: the variants list) (CI numbers releases itself; see the change log).

CI: `.github/workflows/android.yml` (shared-library check, Rust build via cargo-ndk, unit tests,
debug and release builds, `dev-N` pre-release with the `phone` build, emulator smoke and instrumented tests) and upstream's
`release.yml` (tagged releases, two APKs, F-Droid reproducible). **GitHub Actions is blocked on the
owner's account as of 2026-12-17** (payment / spending limit); builds are made locally meanwhile.

---

## 4. Current state and open work (2026-12-17)

- Linked on the owner's phone and working with the Shutterkeep library (~85k files, level-2
  "manifest in parts" format, plain and encrypted files).
- Not yet confirmed on real devices: library photos at scale, edit sync between two devices, AI
  masks looking the same on both.
- Open: LightCraft exports into the album's `Edited` folder (Shutterkeep shows `Edited` as a tab);
  desktop LightCraft (Windows) reading level-2 libraries and edit records; Play Store name/package
  (the fork can't publish as upstream's name); F-Droid "NonFreeNet" anti-feature question.

---

## 4b. The engine: whose it is, and how to update it

`crates/`, `assets/`, the root `Cargo.toml` / `Cargo.lock` / `NOTICE` and `docs/xmp-interop.md`, `docs/raw/coverage-sweep.tsv`, `docs/raf-corpus.sha256` (the crates' tests read those three) are the
desktop LightCraft's (github.com/storytold/lightcraft). They are at its `main` of 2026-12-25 (`d6ba082`, after v0.24.0), without `crates/ui-egui`, `crates/mcp` and its apps. Rendering is the
desktop's as a whole, processes V1 to V31, so an edit looks the same on both. On top of it, ours and the fork's (keep these when updating):

| Where | What |
|---|---|
| `crates/pipeline/src/earlier_phone.rs` | edits from before V31 (V7 and V13 as this app wrote them) keep about the look they had: Whites, Shadows, Dehaze |
| `crates/color/src/camera_curve.rs`, `crates/pipeline/src/stand_in.rs`, `camera_white.rs`, `SourceInfo::stands_for_raw`, `crates/raw/src/white.rs`, `smart::encode_stand_in` | a camera's picture standing in for its raw (a preview, a High Efficiency NEF): a usual camera curve is taken out when it is loaded, so every slider, preset and Kelvin value acts as on the raw |
| `crates/pipeline/src/auto.rs` `CONTRAST` | Auto sets Contrast +6 |
| `crates/denoise-core/src/lean.rs`, `crates/engine/src/denoise/host.rs`, `files/twin.rs`, `apps/lightcraft-android/src/noise.rs` | removing noise with a model the app runs itself (`Session::set_denoise_host`): what a zoomed view shows is cleaned first, in about half the desktop's memory. The desktop's own way (its runtime, its models) is untouched and not used here |
| `crates/pipeline/src/glow.rs`, `crates/gpu/src/wgsl/glow.wgsl`, `gpu/src/render.rs` `glowing`, `effects.glow` / `effects.halation` in `crates/develop` | Glow and Halation. The light is worked out once from a small picture of the whole photo (1,024 px), on the processor for both renderers; each pixel only adds its value, so a preview, a zoomed view and an export agree |
| `crates/develop/src/clear_area.rs` (`effects.clear`, `glow_clear`), `pipeline/src/glow.rs` `clearing`, `engine/src/cmd/glow_clear.rs`, `ai_selections.rs` `settle_clear`, `ui/KeepClear.kt` | "Keep subject clear": takes Glow and Halation off the subject again, in the map of the light, so both renderers have it. What stays clear is a mask of its own beside `masks` (id 65535 for the red view); the subject in it is found anew on every photo |
| `mask_select.rs`, `mask_pick.rs`, parts of `masks.rs`, `visualize.rs`, `cmd/mask_picks.rs`, `mask.wgsl` | the phone's masks: ranges by rank, colours by hue first, areas, hidden parts, soft brush, overlays |
| `crates/engine/src/ai_selections.rs`, `crs_masks.rs`, `preset_import.rs` | presets with subject, background and sky masks; what an import left out |
| `crates/engine/src/{merge,memory}.rs`, `crates/merge` | merges within the phone's memory, from camera pictures (`Frame::camera_curve`: the light under the usual camera curve is merged, and the DNG names that curve), with the camera's white |
| `crates/engine/src/export/` (border, encoding), `crates/geom/src/crop.rs`, `cmd/develop.rs` | the phone's export and crop, `version.set`, `Session::first_edit_on_latest`, a preset moving a photo to the latest process |
| `crates/engine/src/smart.rs`, `crates/gpu/src/ctx.rs` | a marked rendered smart preview (`stand_in`) serves a raw that isn't on the phone; the GPU's pixel limit |
| `crates/raw/src/add_on.rs`, `apps/lightcraft-android/src/add_ons.rs` | a place for a decoder brought along by somebody's own build, for raws the engine recognises but can't read. **Empty here, and it stays so** (CI checks it): no such decoder goes into this public repository or its builds |
| left out: `agent_settings.rs`, `craft-control`, `dirs` | desktop only (and `dirs` brings an MPL-2.0 crate) |

To update: in a scratch repository commit the desktop's old state (`d6ba082`), then its new state on one branch and this repository's `crates/` etc. on another, and merge the two. Then run every crate's tests
(the GPU's need a Vulkan driver, a software one will do: `LIGHTCRAFT_GPU_ALLOW_SOFTWARE=1`), compare a few photos before and after, open a v12 or v33 library, and build the server's package again
(storage-distributor `android/worker/package.sh`): it must have the same engine.

**The library's format is v33** since this update (v12 before). A library is upgraded when it is first opened; the old files stay beside it as `catalog.snap.v12-<n>` and `catalog.log.v12-<n>`. An older app
refuses a v33 library, so going back means putting those two back under their old names.

---

## 5. The shared library in short

`lightcraft-cloud` implements LightCraft's cloud format in Kotlin: vault, manifest (CRDT, in parts
for large libraries), encrypted blobs and plain copies, Google Drive and WebDAV providers, link
codes, version rules (`requires`), media listing, trips and album folders. A library at a higher
`requires` level than this copy understands is refused read-only, so all three apps must be
updated together when the level rises. Full spec: storage-distributor `android/docs/STORAGE.md`.

---

## 6. Things that bite

- The Rust build prints "no craft-fonts embedded" — harmless (CJK text renders as boxes).
- A sync from storage-distributor fails if its `lightcraft-cloud` has uncommitted changes.
- Leaving a photo before its original finishes downloading cancels the download; it restarts next
  time.

---

## 7. Documents

- `docs/shutterkeep.md`: what linking gives the user (keep current).
- `README.md`: upstream's README (leave mostly as is).
- storage-distributor `android/docs/LIGHTCRAFT_ANDROID_PLAN.md`, `android/docs/STORAGE.md`.

---

## 8. Change log

Newest first. **Every agent appends an entry here for each change, in the same commit.**

```
### YYYY-MM-DD — <short title> (<agent>, <build e.g. dev-23>)
- What and why:
- Files:
- Tests run / results:
- Not yet checked (needs a phone):
```

### 2027-01-02 — Shared library synced again (Claude, no build)
- What and why: files kept on the phone are written by one thread at a time, whole or not at all (`KeptFile.kt`), so that two parts of the app saving the same file at once don't get in each other's way. Found in Shutterkeep (storage-distributor's log). Use `KeptFile` for new files this app keeps. No code of this app changed.
- Files: `lightcraft-cloud/` (sync).
- Tests run / results: lightcraft-cloud passes, the app compiles.

### 2027-01-02 — Shared library synced (Claude, no build)
- What and why: the talk between Shutterkeep and FilmCraft about videos for client albums (`FilmTalk.kt`, `SealedTalk.kt`, new keys in `ClientAlbums.kt`; storage-distributor's log). `LookTalk` uses the shared sealing now; what it says is the same. Nothing in this app changed.
- Files: `lightcraft-cloud/` (sync).
- Tests run / results: lightcraft-cloud passes, the app compiles.

### 2027-01-02 — Merges and client album edits: nothing waits for anything else (Claude, dev-100)
- What and why: the owner's log: a panorama of 11 photos took the night and the morning, and five edits for a client album waited behind it. What the log showed, and what is done: (1) Joining a panorama took all the memory it liked (3.9 GB with 2.7 free), and Android closed LightCraft. The engine holds the joining to what is free too, and reads the photos as large as that allows (`MergeKind::edge_in_memory`, `pano_edge_in_memory`).
  (2) Started again with the screen off, the phone slept between two requests (one took half an hour): work runs inside `Awake.during` (a wake lock), and **Settings › Finish work with the screen off** asks Android for the exemption that gives it the network then. (3) All merge records were read again at each start, one by one (90 s): kept on the phone, encrypted (`merge-records`, wiped with the link), and read eight at once.
  (4) Picks and stars set in Shutterkeep were sent back as one edit record for each photo (430, 8 minutes, holding the library): a photo that was never edited needs no record (`EditFields.onlyMarks`, `EditState(sig, 0)`). Records are sent six at once. (5) Files went up while holding the library: `CloudLibrary.sending` doesn't, and the DNG of a merge goes up after the next piece of work may begin.
  (6) `ClientEditsWorker` is a line now: one photo is fetched while one is developed and one is sent, and Shutterkeep hears of each file as it comes, not of four together. (7) Notices left behind are taken away at the start (`Awake.clearLeftOver`), merges say how far they are, and photos without a small picture no longer bring up "Looking at your photos".
- To know when changing code: never upload inside `withLibrary`; use `CloudLibrary.sending`, and note the result in `withLibrary` afterwards. `MergeWorker.runs` is for work that holds full-size photos in memory, not for sending. A long job runs inside `Awake.during`.
- Files: `shutterkeep/Awake.kt` (new), `ClientEditsWorker.kt`, `MergeWorker.kt`, `SaveWorker.kt`, `EditWorker.kt`, `EditSync.kt`, `CloudEdits.kt`, `CullSync.kt`, `CloudLibrary.kt`, `Shutterkeep.kt`, `search/LookWorker.kt`, `ui/SettingsTab.kt`, `LightcraftApplication.kt`, `AndroidManifest.xml`, `crates/engine/src/merge.rs`, `lightcraft-cloud/` (sync). Tests: +1 in `CloudEditsTest`, +1 in the engine's merge tests.
- Tests run / results: the app's unit tests and the engine's merge tests pass. Six photos of 24 megapixels with 2 GB allowed: 2.0 GB used (3.8 before), 26 megapixels instead of 55. In a scratch copy with Robolectric and the real engine (not committed): merging by hand, edits between two devices, two client albums waiting for the same edits, the connection lost halfway (what was sent stays, only the rest is made again), the settings row for the phone.
- Not yet checked (needs phone): ROADMAP 0zzzzp of storage-distributor; how much quicker it is there. A very large panorama comes out smaller when the phone has little memory free.

### 2027-01-02 — Steady colours when swiping, trying presets, the merge page, panoramas at once (Claude, dev-99)
- What and why: the owner's two videos and their log. (1) After an edit, swiping away and back showed the photo with older colours (teal) until it opened: `vm.photos` learns of edits only when the editor closes. `asNow` keeps what the photos just left look like now, `swipeLook` asks the engine for a photo's present edits,
  and a kept tile is named by the edits it was drawn with. (2) Presets are tried (`PresetTry`): each tap takes the place of the one before, as one history step, from the photo as it was; ✓ keeps it, ✕ takes it back (`PresetAnswer`). Leaving the tab or the photo keeps it, and one Undo takes it back. The tiles show each preset on that photo, not on
  top of the one tried (`render_preset_thumbnail_on`). No "Preset: …" message any more. (3) Pop-ups (`Messages.kt`): 2 to 6 s by their length, 8 s with a button; a new one takes the place of the one before. (4) The merge page: a tap on Panorama or another choice while the photos were still looked at ended the look ("Keep at least 2 photos.").
  It stays tapped now, and the page opens with the kind that its button named. Photos beside a panorama aren't read any more: they took most of the wait. (5) Suggested panoramas aren't left to a server that can't check them (shared library, `MergeServer.takes`).
- Files: `ui/AppViewModel.kt`, `EditPanels.kt`, `EditorScreen.kt`, `LightcraftRoot.kt`, `Messages.kt` (new), `MergeDesk.kt`, `shutterkeep/HandMerge.kt`, `apps/lightcraft-android/src/lib.rs`, `lightcraft-cloud/`. Tests: `MessagesTest` (new, 4).
- Tests run / results: the app's unit tests pass. In a scratch copy with Robolectric and the real engine (not committed): swiping after a black-and-white and a white balance edit, trying, keeping, taking back and quickly tapping presets, choosing Panorama while looking; the presets page drawn for phone and tablet and looked at.
- Not yet checked (needs phone): ROADMAP 0zzzzm of storage-distributor.

### 2027-01-01 — Which suggested panoramas are real ones (Claude, dev-98)
- What and why: the owner was asked to merge portraits as a panorama: photos of one background stitch, whatever they show. `crates/merge/src/pano/sweep.rs` (new) judges the cameras the alignment found, in the order the photos were taken: most shots bring something new, they go one way or row by row, together they are half a frame wider or higher than one, the lens fits the
  EXIF, and what overlaps looks the same. `merge.panorama` answers with `sweep` (`fault`: null or why not). `MergeWorker.noPanorama` uses it for suggestions only; merges by hand are made as before. Panoramas suggested earlier and not answered are looked at once more (`PanoramaCheck`, shared library). HDR sets are found by better rules in Shutterkeep (storage-distributor's `STORAGE.md`).
- To know when changing code: when a limit in `sweep.rs` changes, raise `PanoramaCheck.RULES` in the shared library.
- Files: `crates/merge/src/pano.rs`, `pano/sweep.rs`, `crates/engine/src/merge.rs`, `shutterkeep/MergeWorker.kt`, `lightcraft-cloud/`. Tests: 5 in `sweep.rs`, +1 in `MergeWorkerTest`, one line in the engine's panorama test.
- Tests run / results: all tests of `crates/merge` (82), the engine's merge tests (89) and 209 app unit tests pass. Limits tried on three real panoramas (OpenCV's test photos: 2.0 to 2.9 times as wide as one photo, at most 14 % of the overlaps different; all pass) and 65 sets cut from three clips of a person followed by the camera (at most 1.5 times; none passes).
- Not yet checked (needs a phone): storage-distributor's ROADMAP 0zzzzk.

### 2026-12-31 — Export presets shared with Shutterkeep (Claude, dev-97)
- What and why: asked for by the owner. When LightCraft is linked, the Export page has "Preset (shared with Shutterkeep)" and "Save these settings as a preset": size, quality, border, watermark (text or picture) and location, one list for all devices (storage-distributor's `STORAGE.md` › Export presets). They are changed and deleted in Shutterkeep. PREVIEW isn't written here, and the page says so.
- To know when changing code: `WatermarkChoice.exact` must be emptied by whatever changes the watermark. The Quality field shows a value between two steps too. A picture shown for another photo needs `key(…)` around `produceState` (fixed in `SelectBar.kt`: it keeps its old value when its keys change).
- The shared library is the newest: a large index is read eight parts at once.
- Files: `shutterkeep/SharedExports.kt` (new), `ui/ExportSheet.kt`, `ui/SelectBar.kt`, `lightcraft-cloud/`. Tests: `SharedExportsTest` (new, 3, on the emulator: it needs Android's JSON).
- Tests run / results: 209 app unit tests pass. In a scratch copy with Robolectric (not committed): the 3 new tests, and the page with a linked made-up library: presets chosen, a real export measured (2170 x 2713 with a 4:5 border, as Shutterkeep makes it), a picture drawn, a preset saved here and read by Shutterkeep's side; drawn at 360 dp and looked at. The naming pop-up wasn't drawn.
- Not yet checked (needs a phone): storage-distributor's ROADMAP 0zzzzh, step 5.

### 2026-12-31 — One Library tab, a light look, Astro in a tab of its own (Claude, dev-96)
- What and why: the owner: "Yes, build the Library tab and add the light look. Also separate the astro photos similarly". The tabs are Library, Astro (only when there are sessions), Edits and Settings. Library has Photos | Albums at its top; on a window of 840 dp and more the albums stand beside the photos as before.
- Astro: folders below `Astro/` (also Astrophotography, Astronomy, or one of these inside another folder) are sessions, found as Shutterkeep finds them (`AstroPlace.of`): by year, with how far each got (Lights only, Processing, Stacked, Edited), and a page with a heading for each folder. Their photos are left out of Photos, its numbers and the picks that wait; an album made here, a trip and the search still show them. Moon, targets, notes and checking subs stay in Shutterkeep.
- The light look: Settings › How it looks: As the phone (default), Light, Dark. The editor, the merge page, choosing one by one and the opened photo stay dark whatever is chosen.
- To know when changing code: library pages take their greys from `Lk` (`LocalGreys`), so its colours can only be read in a composable; what is drawn on a photo uses `Lk.shade`, `onShade`, `problemOnShade`, the same in both looks. Sheets the library shares with the editor take theirs from `Ls`. A page that has to stay dark is put in `LibraryColours(dark = true)`. `BarSigns` sets the signs in the phone's own bars. The pages' lists are kept in `HomeLists` (`topped`: so that coming back from the editor doesn't send a list to its top, which it did after a filter was used).
- The shared library is the newest: camera details of older cameras for the merge pages, and the search code Shutterkeep uses too (LightCraft still has its own copy in `search/`).
- The kept albums' file has a new version (3): the first start after the update reads the library's list once.
- Files: `shutterkeep/AstroPlaces.kt`, `ui/AstroTab.kt` (new), `shutterkeep/CloudAlbums.kt`, `KeptAlbums.kt`, `CloudLibrary.kt`, `LinkScreens.kt`, `ui/LibraryHome.kt`, `LibraryLook.kt`, `LibraryModel.kt`, `LibraryPlan.kt`, `AlbumsTab.kt`, `PhotosTab.kt`, `SettingsTab.kt`, `AppViewModel.kt`, `LightcraftRoot.kt`, `Tokens.kt`, `MergePage.kt`, `MainActivity.kt`, and `Lc` → `Ls` in the shared sheets. Tests: `CloudAlbumsTest`, `KeptAlbumsTest`, `LibraryPlanTest`.
- Tests run / results: 209 app unit tests pass. Phone, upright tablet and sideways tablet drawn in both looks and looked at, with a tour through the pages, sheets and menus in the light look.
- Not yet checked (needs a phone): storage-distributor's ROADMAP 0zzzza.

### 2026-12-30 — The Albums page as in Shutterkeep (Claude, dev-95)
- What and why: the owner: "Make the library in lightcraft similar to shutterkeep. I like that one". The first page of Albums is called All: square pictures with a folder's mark on trips, names on two lines, the dates and "3 albums · 79 photos" below, "Trips · n" and "Not in a trip · n" as headings. The page's id is still `trips`. The four tabs at the bottom, Days, Mine and Phone are as they were.
- Files: `ui/AlbumsTab.kt`, `ui/LibraryPlan.kt` (`tripLines`, `tripSpan`, `looseLines`), `LibraryPlanTest`.
- Tests run / results: 207 app unit tests pass. Phone and tablet screens drawn and looked at.
- Not yet checked (needs a phone): storage-distributor's ROADMAP 0zzzz.

### 2026-12-30 — Albums that are in no trip; background runs no longer close the app (Claude, dev-94)
- What and why: the owner's video: "Why does lightcraft not see all the albums?" The Trips page only listed trips; every other album stood under Days, where they weren't looked for. They stand below the trips now, "Not in a trip · n", newest first, undated ones last, as in Shutterkeep (`SkAlbums.loose`; Astro sessions left out, `SkDay.astro`). Rows in the pane of a wide window.
- Days opened on "No date" as soon as there was one undated album; it opens on the newest year now (`LibraryPlan.daysYear`). A folder with no date in its name, whose photos are all of one day, lost its name there: `SkDay.name` is the name without the date; use it, don't cut `label`. "Undated ›" and "Photos ›" are no longer put before a folder's name.
- The crash in GitHub's test of dev-93 (`ForegroundServiceDidNotStartInTimeException`): with WorkManager 2.10.0 to 2.10.4 a background run that ended stopped the service another had just asked for, and Android closed the app. It could happen on a phone too. 2.10.5 stops only its own start. Don't go below it.
- The kept albums' file has a new version (2): the first start after the update reads the library's list once.
- Files: `shutterkeep/CloudAlbums.kt`, `KeptAlbums.kt`, `ui/AlbumsTab.kt`, `LibraryPlan.kt`, `ShutterkeepAlbums.kt`, `AppViewModel.kt`, `gradle/libs.versions.toml`, `.github/scripts/smoke.sh` (says what the background runs did before a crash). Tests: `ShortRunsTest` (new, emulator: 75 short runs, one after the other), `CloudAlbumsTest`, `KeptAlbumsTest`, `LibraryPlanTest`.
- Tests run / results: 206 app unit tests pass. `ShortRunsTest` runs in GitHub's emulator only. Phone and tablet screens drawn and looked at.
- Not yet checked (needs a phone): storage-distributor's ROADMAP 0zzzz.

### 2026-12-30 — Keep subject clear, for Glow and Halation (Claude, dev-93)
- What and why: asked by the owner, who loves the two but not what they do to a dark subject; built as in the approved mockup, for phone and tablet. A third slider under them, there while one of them is on. It finds the subject with Select Subject's model (asked for the first time) and takes the added light off it, leaving a thin rim at the edges. Holding the photo compares. "Change": what stays clear is red; a tap adds a thing or leaves it out, a brush paints, "Find again" starts over.
- Select Subject says "No subject found in this photo" now when nothing stands out (`AiSelect.standsOut`: at least 1/400 of the photo where the model is 0.4 sure). It stretched its faintest guess to a full selection before. The same rule is in `apps/lightcraft-merge`.
- What finds things sees the photo without Glow and Halation (`segment_input_job`): with them it missed parts of a head and an arm.
- Found on the way: the app could close at its start when the kept list was read before the view model was whole (`merges` still null). It starts reading after that now.
- To know when changing code: both keys are left out of an edit while the slider is at 0 and nothing was changed by hand. `glow_clear` is only a list of mask parts; what was tapped or painted belongs to its photo and is dropped when the look is copied, the subject is found again there (`portable`, `wanted`). Every edit goes through `settle_clear`, which puts the subject in as soon as it is known. An older LightCraft shows the edit with the light on the subject, and drops the keys when it saves the edit again.
- Files: `crates/develop/src/clear_area.rs`, `crates/engine/src/cmd/glow_clear.rs`, `ui/KeepClear.kt`, `KeepClearTest.kt` (new); `develop/src/settings.rs`, `controls.rs`, `presets.rs`, `segmask.rs`, `lib.rs`; `pipeline/src/glow.rs`, `visualize.rs`, `tests_glow.rs`; `engine/src/ai_selections.rs`, `lib.rs`, `cmd.rs`, `cmd/library/selection.rs`; `gpu/tests/it/equivalence.rs`; `apps/lightcraft-android/src/lib.rs`, `apps/lightcraft-merge/src/select.rs`; `ai/AiSelect.kt`, `ui/AiSelectUi.kt`, `AppViewModel.kt`, `EditPanels.kt`, `EditorScreen.kt`.
- Tests run / results: develop 105, pipeline 668 (5 new), engine 4,191 (new: `cmd/glow_clear.rs`, `ai_selections.rs`), bridge 40, GPU 75 + 66 on a software Vulkan driver (the glow's comparison with a kept-clear subject too), the merge tool's, and the app unit tests, all pass. Screens drawn for phone and tablet with the real models, tapped and painted, and looked at.
- Not yet checked (needs phone): storage-distributor's ROADMAP 0zzzy. Tried here on photos of people: those near by are found whole, in larger groups some are missed and have to be tapped.

### 2026-12-30 — Removing noise from RAW photos (Claude, dev-92)
- What and why: NEXT step 5, built as in the mockup the owner approved, for phone and tablet. Detail › Noise has a switch "Remove noise" with an Amount (75 to begin with); the old Amount is called "Smooth". A 31 MB model is downloaded on first use (`noise-model-1`) and runs on the phone. Zoomed in, what is on the screen is cleaned first (from 10 GB of memory), then the rest behind a ring at the top; holding the photo shows it before. Several photos at once from "More", with their finished files saved one after another, on the charger if wanted. Settings › Noise removal: how much is kept, clearing it, the model.
- How it works: the engine cuts the photo into tiles and asks `NoiseRunner` (`ai/AiNoise.kt`, ONNX Runtime) for each. Nothing is cleaned in advance (`auto: false`): the open photo is asked for with `noise_pump`, an export cleans what is missing by itself, one photo at a time. Cleaned pictures are kept beside the library (`denoise/*.lcdn`, about 77 MB for 24 megapixels, 174 MB for 45), 2 GB unless changed. Only the switch and the amount are synced (`enhance.denoise`, `denoise_on`, `denoise_model`).
- To know when changing code: the model's SHA-256 is checked whenever it is loaded, so another file needs another manifest (`host_model`). `media.set_on_screen` keeps the open photo's full size in memory (devices from 8 GB, let go on `onTrimMemory` and when the editor closes): without it every redraw of a zoomed view read the RAW again (8 s, now 0.6 s at 45 megapixels, here). `requestView(keepSharp = true)` leaves the sharp part on the screen until the new one is there; use it only where the look stays the same.
- Files: `crates/denoise-core`, `crates/engine/src/denoise/`, `denoise.rs`, `files/`, `media/`, `memory.rs`, `tests/denoise_host.rs`; `apps/lightcraft-android/src/noise.rs` (new), `lib.rs`, `tests.rs`; `ai/AiNoise.kt`, `ui/NoiseRemover.kt`, `ui/NoiseScreens.kt` (new), `ai/AiModels.kt`, `engine/Engine.kt`, `ui/AppViewModel.kt`, `EditPanels.kt`, `EditorScreen.kt`, `AiSelectUi.kt`, `LibraryHome.kt`, `SelectBar.kt`, `SettingsTab.kt`, `shutterkeep/BatchSaveWorker.kt`; `NoiseWordsTest.kt` (new).
- Tests run / results: denoise-core 71, the whole engine suite (4,187; one new check was too strict by a single rounded value, eased and run again with the other noise tests), bridge 40, and the app unit tests, all pass. With the real model: a 45-megapixel Z 8 NEF showed its zoomed part after 8 s and was done after 34 s, 2 GB at most (4 processors, no phone); colour, brightness and place unchanged. Screens drawn for phone and tablet with a real Z 6 NEF and looked at.
- Not yet checked (needs phone): storage-distributor's ROADMAP 0zzzw. No real photo at a high ISO was at hand (only added noise), and the speed, the warmth and the memory on a phone are unknown.

### 2026-12-30 — A copy of the noise model's file (Claude, no build)
- What and why: agreed by the owner. `.github/workflows/noise-model.yml` puts the RAW noise model that needs no author named (MIT or Apache-2.0) into the release `noise-model-1`, unchanged, with both licence texts. For NEXT step 5; the app doesn't use it yet.
- Files: `.github/workflows/noise-model.yml` (new), `AGENTS.md`.
- Tests run / results: the release's file downloaded and its fingerprint checked. The job's first run refused what the author's website sent (not the file); the second got it.
- Not yet checked: nothing.

### 2026-12-30 — Glow and Halation (Claude, dev-91)
- What and why: NEXT step 13, started at the owner's word. Two sliders under Dehaze in Effects, 0 to 100. Glow: a soft light around lamps and bright windows, in their colour. Halation: the red edge of old film where bright meets dark. Bright places themselves keep their look, and an evenly bright photo hardly changes. An object that was removed gives no light.
- To know when changing code: both keys are left out of an edit while they are 0, so older edits stay as they are, byte for byte. An older LightCraft (or the desktop's) shows an edit without the glow, and drops it when it saves that edit again. Anything new that draws in bands must use `prepare_for_finish`, which has the glow in it.
- **GPU tests skip without a word when no driver is taken**: run them with `LIGHTCRAFT_GPU_ALLOW_SOFTWARE=1` and look for the driver's name (`--nocapture`); 64 tests in 0.02 s have drawn nothing.
- Files: `crates/pipeline/src/glow.rs`, `tests_glow.rs`, `crates/gpu/src/wgsl/glow.wgsl` (new), `pipeline/src/lib.rs`, `bridge.rs`, `gpu/src/ctx.rs`, `render.rs`, `gpu/tests/it/equivalence.rs`, `develop/src/settings.rs`, `controls.rs`, `lib.rs`; `ui/EditPanels.kt`.
- Tests run / results: develop 105, pipeline 664 (6 new, `tests_glow.rs`), engine 4,182, bridge 39, GPU 75 + 64 (one new: full view, zoom and export) on a software Vulkan driver, and the app unit tests, all pass. Night and day photos were drawn and looked at.
- Not yet checked (needs phone): storage-distributor's ROADMAP 0zzzv; the speed on the phone's own graphics chip.

### 2026-12-29 — The next features, open to every agent (Claude, no build)
- What and why: the owner chose ten features for LightCraft and wants several agents to work on them. The steps are listed in section 1b; the plan is in storage-distributor.
- Files: `AGENTS.md`.
- Tests run / results: none (docs only).

### 2026-12-28 — A pasted edit finds its subject, sky or person again on each photo (Claude, dev-90)
- What and why: the owner: a mask made by finding the subject or people went onto other photos as the shape it had on the first. Presets and My masks looked again already; Paste Settings, "Paste edit" on several photos and Apply from previous didn't. Now each photo is looked at first (`AppViewModel.pasteOnto`, `pasteToSelected`), and the engine puts its own selections in (`develop.paste` / `develop.pastePrevious` with `anew`, `Session::copied_for`). What isn't there, or couldn't be looked at, is left out with its mask, never replaced by the other photo's shape; the rest of the edit is pasted, and the app says so. The photo copied from keeps its masks as they are. Brushes, gradients and tapped objects stay in their place.
- Found on the way: a preset or saved mask on more than about 48 photos at once lost its masks on the first ones, since the engine keeps 48 selections and they were used only at the end. Now a few photos at a time are found and done (`AppViewModel.onEach`, `SELECTIONS_AT_ONCE`); "Undo all" takes all steps back.
- To know when changing code: any new way for settings to go from one photo to another has to go through `copied_for` (or `portable`) and find `ai_selections::wanted` first. The desktop's own way (SAM 3, `prepare_paste_partial`) is as it was.
- Files: engine `ai_selections.rs`, `segment/paste.rs`, `segment.rs`, `cmd/develop.rs`, `cmd/negative.rs`, `cmd.rs`, `lib.rs`; bridge `lib.rs`; `ui/AppViewModel.kt`, `MyMasks.kt`, `AiSelectUi.kt`. Tests: +2 in `ai_selections`, the bridge's preset test goes on to a second photo, `BatchEndTest`.
- Tests run / results: engine 4,182 pass (12 ignored), bridge 39, app unit tests; a rig with the real app and models (not committed): pasted on a second portrait, on a photo without a person and on three at once, from the previous photo, undone; a saved mask and a paste on 53 photos (32 and 23 s on 4 cores); the screens looked at.
- Not yet checked (needs phone): storage-distributor's ROADMAP 0zzzs.

### 2026-12-28 — Rules for several agents working at once (Claude, no build)
- What and why: the owner wants Gemini to work on the apps too, beside Claude. New section 1b: saying what is taken before starting ("At work now"), keeping out of each other's parts, one agent at a time in the shared library, version numbers, stopping halfway, notes to each other. `GEMINI.md` points here, for tools that look for that file.
- Files: `AGENTS.md`, `GEMINI.md` (new).
- Tests run / results: none (docs only).

### 2026-12-28 — A stopped merge stays stopped; shared library update (Claude, CI)
- What and why: when a merge started by hand was stopped at once, its card could show it as going on again for a moment: the tap was forgotten before the record was changed (`HandMerge.stop`). The emulator test met it. The library update keeps the best parts of videos for another app; nothing here uses it.
- Files: `shutterkeep/HandMerge.kt`, `lightcraft-cloud/` (synced), `AGENTS.md`.
- Tests run / results: the app's unit tests 195 (1 skipped) pass; lightcraft-cloud 365 pass in the other repositories, with the same files.
- Not yet checked: the emulator test and lightcraft-cloud's tests here, by this push.

### 2026-12-27 — Shared library update (Claude, no app change)
- What and why: the library keeps the projects of the owner's video editor as hidden records; this app passes them over. A file made from one in an `Edited` folder goes into that same folder.
- Files: `lightcraft-cloud/` (synced), `AGENTS.md`.
- Tests run / results: lightcraft-cloud 362 pass; the app's own run in CI.
- Not yet checked: nothing.

### 2026-12-27 — A place for a decoder of one's own; saved files made again from the raw (Claude, CI dev-87)
- What and why: a hook. `lightcraft_raw::set_add_on` takes a function that rewrites a raw the engine can't read as one it can; everything else (white balance, crop, colour, merges, looks) then works as for any raw. This repository has none and its builds behave as before; CI fails when one gets in ("No raw decoder from outside").
- With one: photos shown from the camera's picture until now are read again when the app starts (`raws_to_read_again`, `RawAgain.readAgain`; the stamp in `preview_checked` names the add-on), originals for merges and looks are downloaded whole, and Settings says that the copy is for personal use.
- Files saved from the camera's JPEG can be made again from the raw (`shutterkeep/RawAgain.kt`, `ui/RawAgainViews.kt`): a card in Edits, a list with ticks, a bar over the open photo. A file is only offered when its own Software tag says LightCraft made it, without the add-on's name (exports carry "LightCraft+<name>" when developed by one), its original is a High Efficiency NEF, and it isn't read in place. The new file keeps the name and size; the old one goes to the trash. If the raw couldn't be read after all, nothing is replaced.
- Fixed on the way, for every raw: a saved variant's white balance, set on the preview, is carried over to the raw when the original arrives, as the edit's own always was (`versions_from_preview`).
- Files: `crates/raw/src/add_on.rs` (new), `lib.rs`; `crates/catalog/src/model.rs`; `crates/engine/src/export/encoding.rs`; bridge `add_ons.rs` (new), `lib.rs`; app `RawAgain.kt`, `RawAgainViews.kt` (new), `BatchSaveWorker.kt`, `CloudLibrary.kt`, `MergeWorker.kt`, `HandMerge.kt`, `Shutterkeep.kt`, `AppViewModel.kt`, `EditsTab.kt`, `EditorScreen.kt`, `SettingsTab.kt`; `.github/workflows/android.yml`. Tests: `crates/raw/tests/add_on.rs` (new), `RawAgainTest` (new, 6), +1 in the bridge.
- Tests run / results: engine (4,180), bridge (39), raw (131, one new: `crates/raw/tests/add_on.rs`), catalog (600), merge program and app unit tests (195, 6 new in `RawAgainTest`) pass. In a scratch copy with an add-on (not committed): the card, list and bar drawn for phone and tablet, upright and sideways; and a whole made-up library, where only the one right file of three was offered, made again at its old size and put in place of the old one, which went to the trash.
- Shared library synced: no change.
- Not yet checked (needs phone): ROADMAP 0zzzk in storage-distributor.

### 2026-12-27 — What hangs on a wire goes with it, and no crumbs in the sky (Claude, CI dev-86)
- What and why: the owner's photo of a church with tram wires: "The result is still not clean". Three things. (1) Hangers, clamps and Y-shaped fittings on a wire in the sky are found and belong to that wire's area (`Line.beside`, `removal/hanging.rs`): small dark or shiny things that touch it. What goes on down to a roof or mast (`stands`) stays. (2) A wire that leaves the sky behind a spire or arch is found again on the other side (`Hunt::leap`), and the piece in front of the spire is offered with it. (3) Where lines cross, the filling left specks: each line kept a bit because of the soft rim of the next one (`sky.rs` › `crumbs`), and both faded out along the seam between them, since every place belongs to one line only (`found::apart`); a line now reaches 5 pixels into the next one (`SEAM`).
- The arm of a street lamp was ticked as a wire; now it is only offered (`leave_lamps`).
- Tried on 18 photos: nothing outside the sky is touched, no mast, pylon or cloud taken. Still left: thin wires right in front of a building, the faintest lines low over roofs.
- Files: engine `removal/hanging.rs` (new), `lines.rs`, `sky.rs`, `removal.rs`, `removal/tests/finding.rs` (+4 tests).
- Tests run / results: engine (4,180), bridge (38), merge program and app unit tests pass. The owner's photo went through the app in the drawing rig (not committed): 14 of 19 lines ticked and removed; the sky looked at up close.
- Shared library synced: no change.
- Not yet checked (needs phone): ROADMAP 0zzzj in storage-distributor.

### 2026-12-27 — Masks for parts of a person, and My masks (Claude, CI dev-86)
- What and why: asked by the owner, built as in the approved mockup (claude.ai/artifact/6CAmsSTkXoLy2sSj4i97ej), phone and tablet. 19 parts from face skin and iris to shoes, for everyone or one person; a mask with its edits kept under a name and used on other photos, several at once; such masks in presets; Lightroom's people masks come along on import (`crs_masks.rs`). Plan and what was tried: Shutterkeep's `PEOPLE_MASKS_PLAN.md`.
- Models, downloaded on first use (44 MB, 68 without Find people), all Apache-2.0: RTMPose-s, MediaPipe's BlazeFace, Face Landmarker and selfie multiclass.
- To know when changing code: a mask whose part was looked for and isn't there is left out of the preset for that photo (`ai_selections::nothing_of`); presets with AI masks no longer keep the shape of the photo they were made on; presets aren't synced between devices, so My masks aren't either.
- Files: engine `parts.rs`, `parts/`, `cmd/made_masks.rs` (new), `ai_selections.rs`, `cmd/develop.rs`, `crs_masks.rs`, `preset_import.rs`, `removal/session.rs`; bridge `src/parts.rs` (new), `lib.rs`, `removal.rs`; `apps/lightcraft-merge/src/parts.rs` (new), `develop.rs`; app: the files in section 4, `AppViewModel.kt`, `EditorScreen.kt`, `MaskTool.kt`, `AiSelectUi.kt`, `SelectBar.kt`, `LibraryHome.kt`, `PresetManage.kt`, `ai/AiModels.kt`, `AiSelect.kt`, `AiPeople.kt`. Tests: `parts/tests.rs`, `PartWordsTest`, `BatchEndTest` (new).
- Tests run / results: engine (4,176), bridge (38), merge program and app unit tests (189) pass; every address of the models was asked for. With the real models in the drawing rig (not committed): finding, several people, saving, using it on another photo and on 27 at once, undo; screens drawn at 360 dp and tablet size, both ways, and looked at. A text field in the save dialog never came to rest there and was changed.
- Shared library synced: no change.
- Not yet checked (needs phone): speed, warmth and memory; the real download; hats, glasses, profiles, children; the owner's photos. ROADMAP 0zzzi in storage-distributor. The owner's server gets its part with its next file.

### 2026-12-27 — Power lines in front of mountains, trees and houses (Claude, CI dev-85)
- What and why: the owner's street photo had about 12 wires and only the one in the sky was found. The Select Sky model also says what else is where (`AiSelect.scene`, `ai/Ground.kt`), so the finder now searches mountains and trees, then fields (stricter), then houses (only offered), and never water, people or vehicles. No new model, no server. On that photo: 15 pieces ticked, 7 more offered.
- What tells a wire from a furrow, gutter or wave (`removal/lines.rs` › `Hunt::wire`): how sharp it is for its thickness, how even all along, how close to a gentle curve, and whether it stands alone. Lines side by side on a wall, or along a roof's edge, are left out (`leave_walls`). A sure wire's piece over a house is ticked when it is as clear there.
- What isn't in the sky is drawn by LaMa, so removing may now ask for that download. The picture searched is 1600 px, not 1280.
- Files: engine `removal/lines.rs`, `removal/tests/finding.rs`; bridge `src/removal.rs`, `src/tests.rs`; app `ai/AiSelect.kt`, `ai/Ground.kt` (new), `ui/ObjectRemover.kt`, `RemovePlan.kt`, `RemovePlanTest`.
- Tests run / results: engine removal (34, 2 new), bridge (38) and app unit tests pass. In the drawing rig (not committed) the app found and removed the wires on the owner's photo with the real models. Tried on 17 photos: nothing was ticked on the 5 without wires (two offered a traffic light's arm or a quay's edge without a tick). Weak: bars of a pylon seen from above are sometimes ticked, and thick or blurred cables close up are missed.
- Shared library synced: no change.
- Not yet checked (needs phone): how long finding and removing take there.

### 2026-12-27 — The people download works (Claude, CI dev-84)
- What and why: in dev-83 the download for "Find people" stopped at 0 bytes for everybody: its address missed the folder `models/tiny/` (404). The file itself was the right one; the drawing tests had it linked in, so nobody had asked the address. Corrected.
- `ModelAddressTest` now asks every model's real address (search's too) for its first byte and size; no network or a busy server is no failure. **A new model file goes into `AiFeature` or `SearchFiles.ALL`, so that it is asked for.**
- A stopped download says why (`AiModels.whyStopped`: not there, busy, no room, no connection), in Remove and for masks; "Go on" shows that it tried. Upright, the note about the camera's preview no longer lies half under Remove's panel.
- Files: `ai/AiModels.kt`, `ui/ObjectRemover.kt`, `AppViewModel.kt`, `EditorScreen.kt`, `ModelAddressTest` (new, 2).
- Tests run / results: app unit tests (183) pass, all 9 model files answered in their right size; the app's own code downloaded the 24 MB file whole and from a cut-off one (drawing rig, not committed). The changed panel wasn't drawn.
- Shared library synced: no change.
- Not yet checked (needs phone): the download on the owner's phone.

### 2026-12-27 — Finding people and power lines to remove (Claude, CI dev-83)
- What and why: the owner's go-ahead for the mockup. Remove › Objects has two buttons, People and Power lines. What is found lies in red with a tick each; Choose all, Paint, Rub out; "Remove 5 people" takes them out one by one, with Stop (what is done stays done). Afterwards each has its ring, "Put all back" takes the
  whole go back, and it is one Undo. People: RTMDet-Ins tiny (Apache-2.0, 24 MB, downloaded on first use). Lines: a finder of our own in the sky that Select Sky's model marks. Nothing runs by itself, and presets and copied edits don't carry it.
- **For whoever works here next (owner, 2026-12-27): keep an eye out for better models**, for finding wires (none with a usable licence was found, so nothing finds them in front of buildings or trees) and for the remover itself (LaMa). "It's okay for now but the quality can be better."
- To know when changing code: a `.lcpatch` file can hold several pieces now (`LCPATCHN`, `encode`/`decode` in `crates/pipeline/src/removal.rs`): a wire is one spot, kept in pieces of 1000 pixels. dev-82 and older can't read those and draw an ordinary Fill there. `Patch.attempt == BLENDED` marks a sky carried across: it is drawn again without
  the model when the original arrives, and "Try again" goes on with the model from answer 0. A line's piece over a roof reaches a little into the sky, and `apart` gives it that seam. `search/`'s `FoundPlan` is something else.
- Files: `crates/pipeline/src/removal.rs`, `crates/engine/src/removal.rs`, `removal/{session,found,people,lines,sky}.rs`, `apps/lightcraft-android/src/removal.rs`; app: `ai/AiPeople.kt`, `ui/RemovePlan.kt` (new), `ai/AiModels.kt`, `AiSelect.kt`, `AiRemove.kt`, `ui/ObjectRemover.kt`, `RemoveObjects.kt`, `LcIcons.kt`, `AiSelectUi.kt`, `AppViewModel.kt`, `README.md`.
  Tests: `removal/tests/finding.rs` (new, 12), `AiPeopleTest` (2), `RemovePlanTest` (7), +1 in the pipeline and the bridge.
- Tests run / results: develop 105, pipeline 658, gpu, engine 4162, bridge 38 and all app unit tests pass.
  Under Robolectric (not committed): both with the real models on three photos, at 360 dp, on a tablet upright and sideways, drawn and looked at; the earlier Remove test as before.
- Not yet checked (needs phone): speed, warmth and memory; the real download; crowds; the owner's photos. A walker's shadow on bright ground left a faint grey patch in the trial. ROADMAP 0zzzg in storage-distributor.

### 2026-12-26 — Removing objects (Claude, CI dev-82)
- What and why: asked by the owner, built as in the approved mockup for phone and tablet. Remove has two parts: Objects (tap a thing or draw a circle round it; Pick, Paint, Rub out; Remove; Try again, Change the area, Put it back) and Spots (the tool as it was). The model (LaMa, Apache-2.0, 208 MB, with MobileSAM's 45) is downloaded on
  first use, runs on the device and can be stopped; a download cut short goes on where it stopped.
- To know when changing code: the pixels are the photo's own before any edit, so white balance, exposure and presets work on them as on the rest; a kept file is never changed, its name is its checksum. `Spot.patch` is optional: without the file (or in a version that doesn't know the key) the spot is an ordinary Fill. Presets and copied edits never
  carry patched spots (`crates/develop/src/presets.rs`). Made on a preview, a removal is drawn again when the original arrives (`AiRemove.sharpen`, `removal_refine`), without a step in the history. An edit record goes out after its pixels, and another device's edit is taken after they are here. `removal_clean` drops files unused for 30 days. The CPU and
  the graphics chip have to draw a patch alike (`crates/gpu/tests/it/equivalence.rs`). LaMa runs without ONNX Runtime's memory pool (806 instead of 941 MB) and is let go after 30 s or when LightCraft leaves the screen.
- Files: `crates/develop/src/settings.rs`, `presets.rs`, `crates/pipeline/src/removal.rs`, `removal/`, `spots.rs`, `spots/pinned.rs`, `lib.rs`, `crates/gpu/src/render.rs`, `crates/engine/src/removal.rs`, `removal/`, `library.rs`, `cmd/film_defects.rs`, `cmd/masks.rs`, `apps/lightcraft-android/src/removal.rs`, `lib.rs`; app: the files in section 2's table,
  `ai/AiModels.kt`, `AiSelect.kt`, `ui/RemoveTool.kt`, `EditorScreen.kt`, `EditPanels.kt`, `AppViewModel.kt`, `LightcraftRoot.kt`, `AiSelectUi.kt`, `shutterkeep/EditSync.kt`, `ClientEditsWorker.kt`, `LightcraftApplication.kt`; `lightcraft-cloud/` (sync). Tests: `ObjectAreaTest` (6), `RemovedObjectsTest` (emulator), `removal/tests.rs` (twice), more in develop, gpu and the bridge.
- Tests run / results: develop 105, pipeline 657, gpu, engine 4150, bridge 37 and all app unit tests pass. Under Robolectric (not committed): `RemovedObjectsTest`; the whole tool with the real models on two photos at 360 dp, on a tablet upright and sideways, drawn and looked at.
- Not yet checked (needs phone): speed, warmth and memory on a real phone or tablet; the real download; real NEFs in the app (only the engine ran them). ROADMAP 0zzzf in storage-distributor.

### 2026-12-26 — HDRs and panoramas by hand (Claude, CI dev-81)
- What and why: asked by the owner, built as in the approved mockup. Photos chosen that belong together get a button over the grid ("Merge 3 shots to an HDR"); More › Merge photos takes any. The page: a preview, which shots, HDR / panorama / HDR panorama, movement removed (and shown), shape, edges,
  this device or the owner's server. The merge starts without the charger, before automatic ones, and stands in the album while it is made; on the merged photo "Make it again" and "Undo merge".
- To know when changing code: a merge by hand is an answered set in the library's records, claimed by this device (`onPhone`), so Shutterkeep, other devices and the server leave it alone. Its tile goes once LightCraft has the merged photo in its own list, not when the DNG is saved. A kept result
  (`Made`) belongs to the set *and* its choices. `MergeWorker` asks `HandMerge.stopped` before each long step; the engine's own work can't be cut short. `MergeWorker.write` works on `MergeBook.working`, so it never writes over another device's finished merge (it could, after a failed try).
- Files: `shutterkeep/HandMerge.kt`, `ui/MergeDesk.kt`, `ui/MergePage.kt` (new), `shutterkeep/MergeWorker.kt`, `PhotoStacks.kt`, `CloudLibrary.kt`, `ui/AppViewModel.kt`, `LibraryHome.kt`, `LibraryLook.kt`, `LibraryPlan.kt`, `FoundPlan.kt`, `LightcraftRoot.kt`, `PhotosTab.kt`, `SelectBar.kt`, `StackChips.kt`,
  `lightcraft-cloud/` (sync), `docs/shutterkeep.md`. Tests: `HandMergeTest` (4), `MergeByHandTest` (emulator), both new, +3 in `PhotoStacksTest`.
- Tests run / results: all unit tests pass. Under Robolectric (not committed): `MergeByHandTest` with the real engine on a made-up library (a bracket with a shot left out, preview, merge, made again, undone, stopped), and every page drawn at 360, 780 x 360, 800 and 1120 dp and looked at.
- Not yet checked (needs phone): real brackets chosen by hand, a real panorama, the page on mobile data, a tablet. The owner's server takes these merges only with its next version.

### 2026-12-26 — A job that makes the files for searching by words (Claude, no build)
- What and why: LightCraft downloads three files (305 MB) to find photos by words. The owner agreed that a GitHub job makes them from the original model and publishes them as the release `search-model-1`. Originals, tools and results are pinned by version and checksum; a release that exists is never touched.
- Files: `.github/workflows/search-model.yml`, `.github/scripts/search-model.py` (both new).
- Tests run / results: the job's steps run here with the same Python give the same bytes.
- Not yet checked: nothing.

### 2026-12-26 — Searching photos by words, and More like this (Claude, CI dev-80)
- What and why: asked by the owner, built as in the approved mockup. How it is made up: "Searching by words" above. Typing finds trips, days, cameras and files as before (also with it turned off); with it on, also what is in the pictures.
- Decisions: what stands out from the whole library fits, and always what is close to the best (else "snow" finds nothing in a library that is a third snow; measured on 6,000 photos). Below 0.105 nothing "fits well" and the nearest 12 are shown. A stack is found by any of its photos.
  Looks while charging, a few new photos at once; pauses when the phone is hot; the model for words is let go after 90 s or when memory is short.
- The files to download come from the release `search-model-1` of this repository (see the entry above); without them the download says "The files aren't there".
- Files: `search/` (new, 8), `ui/SearchDesk.kt`, `ui/FoundPlan.kt` (new), `ui/SearchPage.kt` (rewritten), `AppViewModel.kt`, `LibraryPlan.kt`, `LibraryHome.kt`, `LibraryLook.kt`, `PhotosTab.kt`, `AlbumsTab.kt`, `SelectBar.kt`, `SettingsTab.kt`, `shutterkeep/ImportWorker.kt`,
  `LightcraftApplication.kt`, `lightcraft-cloud/` (sync), `docs/shutterkeep.md`. Tests: `SearchCoreTest` (9), `FoundPlanTest` (7), both new.
- Tests run / results: all unit tests pass (with `SEARCH_FILES` set also the words of 5,000 descriptions, cut up as the original does). With the real screens and the real model under Robolectric (not committed) at 360, 800 and 1120 dp: every page drawn and looked at, words, dates, trips, choosing, More like
  this and Back tried. The app's reading of a picture agrees with the original's (0.998 on average, as much as rounding makes).
- Shared library: synced (`SeenPhotos.kt`).
- Not yet checked (needs phone): the download, how long looking at 93,600 photos takes, memory and heat, two devices sharing the list.

### 2026-12-26 — A new library: four tabs, for phone and tablet (Claude, CI dev-79)
- What and why: the owner found the library cluttered on a small screen and asked for something closer to Shutterkeep, for tablets too, with a pinch that changes the size of the photos. Built as in the approved mockup. The ☰ menu, the three menus of the grid,
  the title's album menu and the Gallery tab are gone: Photos, Albums (Trips, Days, Mine, Phone), Edits and Settings take their place. New: a top that slides away, day headings that fold (with their trip), chips, one sheet for filters and view, a date handle, search for
  trips and days, a trip's page (All, Picks, To edit, Edited; HDR sets can be answered there), picking one by one, the Edits tab, a preset or saving as files for several photos, "Stop for now" for a refresh.
- Pinching: six steps (1, 2, 3, 4, 5, 7 across on a phone), taken while the fingers move; the photo under them stays there. The phone's own photos do the same.
- Decisions: the layout goes by the window's width only, so split screen gets the phone's. A stack has the marks of all its photos. A new filter or order begins at the top. Changing the width keeps the first photo in place.
- When changing code: see "The library's screens" above. `LcSheet` inside the library draws the library's own sheet (`LocalLibraryLook`). A state that `init` follows has to be declared above it in `AppViewModel`.
- An answer to an HDR set is written as Shutterkeep writes it (`MergeWorker.answer`). No format change.
- Files: the ones in that table (new), `shutterkeep/EditedFiles.kt`, `BatchSaveWorker.kt` (new), `CloudLibrary.kt`, `MergeWorker.kt`, `ui/AppViewModel.kt`, `DeviceTab.kt`, `LibrarySheets.kt`, `ShutterkeepAlbums.kt`, `DrawerPages.kt`, `Overlays.kt`, `LibraryModel.kt`; `ui/LibraryScreen.kt` is gone;
  `.github/scripts/smoke.sh`, `docs/shutterkeep.md`. Tests: `LibraryPlanTest` (new, 17), `EditedFilesTest` (new, 3).
- Tests run / results: the app's unit tests pass; the emulator tests compile. The real screens under Robolectric (not committed) at 360 x 780, 800 x 360, 800 x 1200 and 1120 x 720 dp: every tab, sheet and page drawn and looked at, linked and not linked; pinching, holding and dragging to choose, folding, the
  date handle and Back tried; the earlier tests of stacks, sliders, masks and pinching in the editor pass. 100,000 photos are put under headings in well under a second on a computer.
- Shared library: no change.
- Not yet checked (needs phone): how it feels with 93,000 photos; a real tablet; split screen; the phone's own photos with pictures in them (drawn only before access is allowed).

### 2026-12-26 — Shared library update 2 (Claude, no build)
- What and why: copying photos to a main account stops with the real reason when that account couldn't be asked how much room it has. Nothing changes in this app.
- Files: `apps/lightcraft-android/android/lightcraft-cloud/` (synced), `AGENTS.md`.
- Tests run / results: app unit tests pass.
- Not yet checked: nothing.

### 2026-12-26 — Shared library update (Claude, no build)
- What and why: Shutterkeep can have photos it reads in place copied to a main account. Nothing changes in this app: such photos are then read from that copy, by the order the shared library already had.
- Files: `apps/lightcraft-android/android/lightcraft-cloud/` (synced), `AGENTS.md`.
- Tests run / results: app unit tests pass; the instrumented tests compile.
- Not yet checked: nothing.

### 2026-12-26 — Merges and RAW+JPG pairs shown as one photo (Claude, CI dev-78)
- What and why: asked by the owner: an HDR, its shots and their JPEGs were all separate tiles. As in Shutterkeep, a finished merge now stands in place of its shots ("HDR ⧉ 3", "PANORAMA ⧉ 5"), and a RAW for the JPEG taken with it
  ("RAW+JPG"), in the library, trips and days. Under the open photo chips lead to the parts. `PhotoStacks` (pure; made in `CloudLibrary.makeAlbums` at each refresh from the media list and the merge records, kept in `stacks.bin`) says what
  belongs together; `AppViewModel.photos` is the list as shown, `unstacked` the engine's own.
- Rules: only what the view holds is folded, so a filter that leaves the merge out shows its shots. The RAW stands for a pair (Shutterkeep shows the JPEG) unless only the JPEG was edited. In capture order a merge takes its shots' place and date.
  Stars, flags, removing and adding to an album go to both files of a pair (`withPartners`), pasted settings and sharing don't; a merge's shots are never changed with it. Marks from Shutterkeep on either file of a pair reach both, the later one wins
  (`CullState.incoming(partner=)`).
- When changing code: count and look up tiles with `tiles`, `tileOf`, `placeOf`, not by a photo's place in the engine's list.
- The grid's options have a switch, "Stack HDRs and RAW+JPG" (on). No format change.
- Files: `shutterkeep/PhotoStacks.kt`, `ui/StackChips.kt` (both new), `CloudLibrary.kt`, `CullSync.kt`, `MergeWorker.kt`, `ui/AppViewModel.kt`, `LibraryScreen.kt`, `LibrarySheets.kt`, `EditorScreen.kt`, `InfoScreen.kt`, `ShutterkeepAlbums.kt`,
  `data_extraction_rules.xml`. Tests: `PhotoStacksTest` (new, 6), one each in `CullStateTest` and `LibraryPhotosTest`.
- Tests run / results: the app's unit tests pass. With the real screens under Robolectric (not committed): 16 checks of the grid, marks, switch, removing and chips, the 45 of the editing controls from before, and `LibraryPhotosTest` with a made-up library, except
  its two tests that wait for WorkManager's jobs (they need the emulator); the screens looked at. 93,600 photos are arranged in under 0.1 s on a computer.
- Shared library: no change.
- Not yet checked (needs phone): the owner's own merges and pairs; how a library of 93,000 photos scrolls with it.

### 2026-12-26 — Editing controls as in Lightroom (Claude, CI dev-77)
- What and why: asked by the owner: the sliders' and the editor's touch controls that Lightroom has and LightCraft hadn't. **Sliders** (`DevelopSlider.kt`): two fingers show the lost highlights or shadows (the
  engine's "Alt-drag" views); a section button held shows the photo without that section; the number can be typed; finer the higher the finger is (`sliderSpeed`); a double-tap on the name resets. **Photo**
  (`PhotoGestures.kt`, `PhotoView`): swiped down or pinched small it closes; two fingers tapped go through info and histogram (`nextOverlay`); with the tools hidden, swipes at the left give stars, at the right flags. **Panels**: `pulledDown`,
  `swipedRows`, `closePanel` / `openLastPanel`. Undo is one tap, its card on a hold. **Grids** (`GridSelect.kt`): hold and drag to choose many, in the library and on the phone's own photos.
- Engine: `ViewAid`, `render_view_aided`, `render_view_window_without` draw with settings of their own and change nothing. `with_develop` (also used to export a variant) set the photo's edit date to now; it is put back now.
- When changing code: a grid's tiles have no long press of their own, `selectAcross` on the list has it. While a slider moves, other fingers belong to it (`sliderFingers`).
- Files: `ui/PhotoGestures.kt`, `ui/GridSelect.kt` (both new), `ui/DevelopSlider.kt`, `EditorScreen.kt`, `AppViewModel.kt`, `LibraryScreen.kt`, `DeviceTab.kt`, `MaskTool.kt`, `src/lib.rs`, `crates/engine/src/lib.rs`. Tests: `GestureLogicTest` (new, 6), one in `src/tests.rs`.
- Tests run / results: the app's unit tests, the app crate's 36 and 446 of the engine's (develop, export, variants, history) pass. With the real editor under Robolectric (not committed): 45 checks of the new gestures with one and two fingers, and the 26 of the
  masks' gestures from before; the screens looked at.
- Shared library: no change.
- Not yet checked (needs phone): how the gestures feel; the phone's own gallery grid (only its code is shared with the tested one).

### 2026-12-26 — Linking with a number (Claude, CI dev-75)
- What and why: LightCraft's side of Shutterkeep's new linking (mockup approved by the owner). LightCraft names the library's accounts and asks before it links, asks what to do with waiting saves when it is another library,
  shows six digits, and is linked once they are tapped in Shutterkeep (`Linking`, `LinkWaitWorker`; goes on when the app is closed meanwhile). The link is kept before the library is read. An unlink shows a notification with "Link
  again". Links made before go on working; a new link needs Shutterkeep dev-139 or newer.
- When changing code: only `Shutterkeep.keepLink`, `follow` and `forgetLink` touch the link file, under `linkLock`.
- Files: `shutterkeep/Linking.kt` (new), `LinkScreens.kt` (rewritten), `Shutterkeep.kt`, `SaveWorker.kt`, `ui/DrawerPages.kt`, `AndroidManifest.xml`, `android/lightcraft-cloud/` (sync, ad98a25), `docs/shutterkeep.md`;
  emulator tests: `TestShutterkeep.kt` (new, plays Shutterkeep's side), `LibraryPhotosTest.kt`, `SaveToShutterkeepTest.kt`, `.github/scripts/smoke.sh` (the new pages' words; dev-75 failed only on the old ones).
- Tests run / results: the app's unit tests pass, and in CI the 8 emulator tests, linking among them. The pages are the same as Shutterlink's, which were drawn and looked at; LightCraft's own weren't.
- Shared library: synced.
- Not yet checked (needs phone): linking with the real Shutterkeep.

### 2026-12-26 — Shared library update; moving to a new phone; pinned build steps (Claude, CI dev-74)
- What and why: the shared library at 49c61d8 (Shutterkeep dev-138). When a phone is copied to a new one, LightCraft's library goes along but not the link to Shutterkeep (`res/xml/data_extraction_rules.xml`, the same
  list as `Shutterkeep.forgetLink`: a new file of the link belongs in both); the new phone is linked with a code of its own. Build steps are fixed to exact versions. The old, unused copy of the
  shared library at `apps/lightcraft-android/lightcraft-cloud` is gone (the one in use is `apps/lightcraft-android/android/lightcraft-cloud`).
- Files: `apps/lightcraft-android/android/lightcraft-cloud/` (sync), `app/src/main/AndroidManifest.xml`, `res/xml/data_extraction_rules.xml` (new), `.github/workflows/`.
- Tests run / results: lightcraft-cloud 304 and the app's unit tests 114 pass.
- Shared library: synced.
- Not yet checked (needs phone): moving to a new phone.

### 2026-12-25 — The desktop's newer engine: Lightroom presets as bright as in Lightroom (Claude, CI dev-73)
- What and why: the owner wants presets that work in LightCraft and Lightroom alike. The desktop's engine has its sliders, curves, colour mixer and grading fitted to Adobe's own output since process V18, so the
  engine was brought from v0.20.0 to the desktop's `main` (`d6ba082`, process V31) and its rendering taken over whole; section 4b lists what of ours stays and how to update again.
  New: `stand_in.rs` (a preview is developed as its raw: with a portrait preset the raw changed by +6.6 levels, its preview by -20.9 without it and +6.8 with it; dev-72 had 9 to 7 levels between them) and
  `earlier_phone.rs` (edits from V7 and V13 keep the app's Whites, Shadows and Dehaze). Catalog format v33; the v12 files are kept beside the new ones.
  Merges of High Efficiency NEFs (made from the camera's JPEGs) came out 20 to 25 levels darker than the shots once a preset was on them: the camera's curve was still in the merged light. It is taken out where the merge
  reads the light, the exposure steps are read right (they were 1.4 to 2 stops for 2), and the DNG carries the curve as `ProfileToneCurve`: merge and shot now differ by 2 levels, with and without a preset.
- Measured on the owner's six presets against the pictures Lightroom made (brightness by tone, rms of 255 levels, two raws' curves): portrait presets 24.9/32.8 and 24.6/32.3 in dev-72, now 6.7/9.4 and 8.9/6.7;
  landscape 8.6/5.3 and 8.4/4.9, now 6.4/6.1 and 5.7/4.7; the third landscape one 2.6/2.5, now 3.4/4.0. Colours weren't measured. Edits from before differ by 1 to 4 levels on average for a usual edit (Highlights,
  Clarity), up to 7 for a strong Shadows from before dev-72. A library of 93,600 photos opens with at most 496 MB (830 MB before), in 2.0 s instead of 1.6 s on the build machine, the first time with the upgrade 3.5 s.
- Files: `crates/`, `assets/`, `Cargo.toml`, `Cargo.lock`, `NOTICE`, `docs/xmp-interop.md`, `apps/lightcraft-android/src/`, `apps/lightcraft-merge/`, `docs/shutterkeep.md`, `AGENTS.md`.
- Tests run / results: every crate's tests pass: engine 4,139, pipeline 650 (new: `stand_in.rs` 3, `tests_phone.rs` +1), catalog 600, raw 130, develop 104, GPU 63 + 75 and more on a software Vulkan driver, merge 77 (new: two in `camera_jpeg.rs`), color 28, the app's library 35,
  the merge program 7; the app's Kotlin tests with the new library. Looked at: raw and preview side by side with four presets on a Z 6 and a Z 8 photo; one High Efficiency photo merged with copies of itself, beside the photo, untouched and with a portrait preset (no real High Efficiency bracket was at hand; steps of 2 stops are tested with made ones).
- Shared library: no change.
- Not yet checked (needs phone): speed and memory on the phone, the upgrade of the owner's library, presets beside Lightroom on real photos (ROADMAP 0zzw in the Shutterkeep repo). The app's library file is
  about 20 MB larger (60 % more code).
### 2026-12-25 — Lightroom presets closer to Lightroom's brightness (Claude, CI dev-72)
- What and why: the owner's Lightroom presets came out at another brightness here. Compared with Lightroom's own result on one landscape photo (from the owner's videos): (1) on a preview
  the landscape presets came out darker than on the raw: a preview took the Contrast and Blacks of a JPEG. A picture standing in for a raw
  (`SourceInfo::stands_for_raw`: a rendered one whose camera white is known) takes the raw's calibrated operators now (`light_v3::applies`), in every process from V4. (2) The portrait presets
  (Shadows +89) were far too bright: Shadows was linear. New process **V13**, with the number and the values the desktop LightCraft published for it (`docs/process-versions.md` there): global Shadows eases off
  (`finish::shadows_slider`), a negative Texture and the Global grading wheel act less. The desktop's V8 to V12 aren't in this engine. (3) Libraries added before V13: a photo without edits gets
  the latest process with its first edit (`Session::first_edit_on_latest`), and a preset that sets Light brings a photo on V7 to it (`Preset::apply_on`). Other edited photos keep their look until Reset.
- Files: `crates/develop/src/{settings,presets}.rs`, `crates/pipeline/src/{lib,finish,light_v3,colorops,local}.rs`, `crates/engine/src/lib.rs`, `docs/shutterkeep.md`. Tests: `tests_light.rs` (+2), `tests/process.rs` (+1), `presets.rs` (+1).
- Tests run / results: the tests of the develop, pipeline, engine, GPU and merge crates and of the app's library (about 2,250) pass. On two real NEFs a raw and its preview now react alike (the strongest preset: +17 and +9 levels on average; before +49 and +32).
  Average change in brightness on the photo with Lightroom's result, in 8-bit levels (Lightroom / before / now): the two landscape presets +13 / -1 / +2 and +5 / -2 / +1, "simple portrait" +2 / -3 / -3,
  the two flat portrait presets 0 / +19 / +2 and -7 / +19 / +3.
- Known gaps: Dehaze darkens too much (+23 takes about 7 levels; without it the first landscape preset gives +10 to +12, as Lightroom); Highlights and Whites leave bright areas about 30 levels brighter than
  Lightroom with the portrait presets on a snow scene. The desktop has newer models for all of them (Dehaze in its V30; Highlights, Whites, the curves, the colour mixer and grading in V18, measured on
  Camera Raw); taking them over means updating the engine from v0.20 to v0.24. Presets can't be written as Lightroom's `.xmp` (only `.lcpreset`).
- Not yet checked: on a phone (Shutterkeep's ROADMAP 0zzv).

### 2026-12-25 — Brackets merged and developed for client albums; a merged DNG keeps the camera's white (Claude, CI dev-71)
- What and why: part 4 of Shutterkeep's rolling client albums, automatic HDR. (1) Sets with `auto` in the shared library's merge records are merged without the charger (on battery from 20 %, over
  mobile data when Shutterkeep may use it), with the ghost removal asked for; Shutterkeep hears of each one at once (`MergeWorker.tell`). `MergeWorker` locks one set at a time now, so presets
  for client albums are developed between merges. (2) `Looks` develops merged photos as asked: on top of the Auto settings, as JPEG, HDR JPEG (gain map) or TIFF, without the
  location; from the DNG still on this phone when there is one; a photo too large for the memory is tried smaller twice. (3) A merged DNG said its white was 6500 K, so a preset's fixed white
  balance (4850 K) turned it blue. It says the camera's white now (`ColorMatrix1` scaled so that its neutral reads as that white; shown as shot it looks the same), also
  for merges made from the camera's JPEGs. DNGs merged before stay as they are. (4) `lightcraft-merge develop` takes `kind`, `auto` and `removeLocation`.
- Files: `crates/color/src/lib.rs`, `crates/raw/src/lib.rs`, `vendor/nef.rs`, `crates/merge/src/{frame,output,synth}.rs`, `crates/engine/src/files/load.rs`, `camera_preview/colour.rs`, `lib.rs`,
  `apps/lightcraft-android/src/lib.rs` (`export_look`), `apps/lightcraft-merge/src/develop.rs`, `shutterkeep/MergeWorker.kt`, `Looks.kt`, `LookDesk.kt`, `CloudLibrary.kt`, `LibrarySettings.kt`, `lightcraft-cloud/` (copy).
  Tests: `crates/merge/tests/it/white_balance.rs`, `camera_preview/tests.rs`, `develop.rs`, `LookDeskTest.kt`, `LibraryPhotosTest.kt`.
- Tests run / results: the engine, merge, raw and colour crates' tests (about 2,450) and the app's unit tests pass; the instrumented tests compile. Merges of real Z 6 and Z 8 NEFs open with the colours of the RAW, as shot and at 4850 K; the HDR JPEG's ordinary picture is the plain JPEG's.
- Not yet checked: on a phone, with a bracket from the owner's camera (Shutterkeep's ROADMAP 0zzu).

### 2026-12-25 — The merge program also develops a photo with a preset (Claude, CI dev-70)
- What and why: for Shutterkeep's worker, part 3 of its rolling client albums (the owner's own server makes the JPEGs). `apps/lightcraft-merge` got two commands: `develop.selects`
  (what a preset's masks need found: `subject`, `sky`) and `develop` (one photo, a preset's settings, its strength, size and quality; the answer is a JPEG), through the same
  `open_looks` session as `LookDesk` on the phone. `select.rs` finds the subject and the sky as `ai/AiSelect.kt` does, with the same two models (U²-Netp and PP-MobileSeg, both Apache-2.0,
  given as files, not part of the program), run with `tract-onnx` (MIT/Apache-2.0). **Change both together.** Only the program: the phone app doesn't contain any of it.
  Also the shared library (the owner's server for client albums: optional keys, no level change). No change in the app itself.
- Files: `apps/lightcraft-merge/` (`develop.rs`, `select.rs` new), `Cargo.lock`, `apps/lightcraft-android/android/lightcraft-cloud/` (copy).
- Tests run / results: app unit tests 113 and the program's own 6 pass. Developed two real Z 8 NEFs with subject, background and sky masks (looked at): 14.5 s full size, 5 s at 2048 px on 4 cores, no graphics card.
- Not yet checked: nothing to see in the app.

### 2026-12-25 — Shared library: folders read in place, and saving (Claude, CI dev-69)
- What and why: copied from storage-distributor (9f224ca, Shutterkeep dev-134). Files read in place on an account can leave the library and stay on the drive
  (`meta.leftout`, a new optional record; no level change), folder lists are checked more carefully, and stored copies no longer needed go only once the new index is on
  every account. No change in the app itself. Install it with Shutterkeep dev-134.
- The emulator test of dev-68 failed twice: the emulator's home screen app froze and the system's "isn't responding" box kept covering LightCraft (57 times in the second
  run, in which all 8 instrumented tests passed). `smoke.sh` now turns those boxes off (`hide_error_dialogs`: a frozen app is closed) and looks for LightCraft's own
  freezes in the log, which still fail it.
- Files: `apps/lightcraft-android/android/lightcraft-cloud/` (copy), `.github/scripts/smoke.sh`.
- Tests run / results: app unit tests pass and the instrumented tests compile.
- Not yet checked: nothing to see here.

### 2026-12-25 — A preset's white balance and sharpening on previews (Claude, CI dev-68)
- What and why: the owner's imported portrait presets came out pale blue and harsh. (1) dev-67 keeps a DNG's white balance (4850 K), and Kelvin was read on the relative
  scale of a preview or JPEG, where it is a strong blue. `SourceInfo.camera_white` now holds the white the camera used, and `local::effective_wb` draws a Kelvin value as
  the change from it, as far as a raw turns (`kelvin_to_rendered`: the rendered sliders are about six times as strong) and without brightening. Not known: the picture
  keeps its colours. The settings keep the Kelvin value. (2) The Z 6 and Z 8 have no colour matrices here, so their raws are edited relative to as shot too: they get the
  same treatment. The white comes from the maker note's stated temperature (`files::camera_white`, `lightcraft_raw::white_facts`), also in High Efficiency NEFs and from
  the first 320 KB of a file (`cloud_preview(head)`). (3) A preview counted as the whole photo, so sharpening was sized for 2560 px or less: it now knows the original's
  size (`original_long`, kept in the smart preview's facts). Previews made before are fetched again once (`largeMark`).
- Files: `crates/pipeline/src/local.rs`, `lib.rs`; `crates/engine/src/files/load.rs`, `preview.rs`, `files.rs`, `smart.rs`; `crates/raw/src/lib.rs`, `vendor/nef.rs`;
  `apps/lightcraft-android/src/lib.rs`; app `shutterkeep/CloudLibrary.kt`; `docs/shutterkeep.md`.
- Tests run / results: engine 1667, raw 549, pipeline 327 and phone library 35 pass (4 new or extended); `lctest.sh` passes. On five real NEFs (Z 6, Z 8, two of them High Efficiency) 4850 K turns raw and JPEG alike. With the preset's settings, fine detail
  gets 1.5 times as strong on a preview; before 2.3 to 3 times; on the raw 1.65.
- Known gaps: the Whites and Shadows sliders brighten this look more than Lightroom's do, on raws as well (seen in two of the owner's videos; one preset, so nothing
  was changed). An HDR merge of Z 6 or Z 8 shots is a DNG that says 6500 K as shot, so a Kelvin preset still turns it blue.
- Not yet checked (needs a phone): Shutterkeep's ROADMAP 0zzr.

### 2026-12-25 — Lightroom presets with masks (Claude, CI dev-67)
- What and why: the owner's portrait presets, exported from Lightroom as DNGs. Four things were wrong: a preset's subject mask was a guess around the middle of the
  photo, a background mask was left out, a DNG's own white balance was dropped, and nobody was told. Now: (1) `ai_selections.rs` keeps what the phone's
  models found on a photo, and `preset.apply`, previews, `try_preset` and `export_look` put it into the preset's masks (background = the subject, inverted). `applyPreset`
  works it out first and asks to download the model when it is missing; `Looks.develop` downloads it by itself (no connection: tried again later). (2) `crs_masks.rs` reads
  background and sky by Lightroom's category, and masks in a group. (3) A DNG's custom white balance is kept; other photos' still isn't. (4) `PresetGapsDialog`
  lists what was left out; settings at zero and a photo's framing aren't reported.
- Files: `crates/engine/src/ai_selections.rs` (new), `crs_masks.rs`, `crs.rs`, `preset_import.rs`, `preset_luminar.rs`, `presets.rs`, `cmd/develop.rs`, `lib.rs`;
  `apps/lightcraft-android/src/lib.rs`; app `ai/AiSelect.kt`, `AiModels.kt`, `ui/AppViewModel.kt`, `AiSelectUi.kt`, `PresetGaps.kt` (new), `EditorScreen.kt`, `shutterkeep/Looks.kt`.
- Tests run / results: engine 1667 and phone library 34 pass (new ones: selections, grouped and background masks, a DNG laid out as Lightroom writes it, a preset on a
  photo with a known subject); `lctest.sh` passes. A made-up 50 MB DNG imports. No real Lightroom DNG was at hand.
- Not yet checked (needs a phone): Shutterkeep's ROADMAP 0zzq. In the preset list, small pictures use the guess until the photo's subject has been found once.

### 2026-12-25 — Presets for Shutterkeep's rolling client albums (Claude, CI dev-66)
- What and why: Shutterkeep dev-133 can have each new photo of an album developed with a preset before it goes to a client. It asks through the new
  `LookProvider`: preset names, settings, how a small picture looks with them, a list of photos to develop, and each finished JPEG. Only an app with the library's
  key is answered (`LookTalk`, shared library d6779f8). `LookWorker` develops in the background under `MergeWorker.runs`; the user's catalog isn't opened and no edit is
  written. High Efficiency NEFs: only the front is downloaded and the preset goes on the camera's full-size JPEG. Unlinking clears what waits.
- Engine side (`apps/lightcraft-android/src/lib.rs`): `open_looks` (a library with the user's presets and profiles only), `preset_settings`, `try_preset`, `export_look`.
- Files: `shutterkeep/Looks.kt`, `LookDesk.kt` (new, + `LookDeskTest`, 3), `Shutterkeep.kt`, `CloudLibrary.kt`, `AndroidManifest.xml`, `src/lib.rs`, `src/tests.rs` (+2),
  `LibraryPhotosTest.kt` (+1: the provider from end to end), `docs/shutterkeep.md`, `lightcraft-cloud/` (sync).
- Tests run / results: `lctest.sh` (app unit tests, instrumented tests compiled) and the Rust tests pass; real Z 6 and Z 8 NEFs developed with "Warm Film" and looked at.
- Not yet checked (needs a phone): Shutterkeep's ROADMAP 0zzp.

### 2026-12-25 — Shared library: rolling client albums (Claude, no build)
- What and why: copied from storage-distributor (36b1626, Shutterkeep dev-132): client album records have an optional part `rolling`, and
  `rolled` on photos. LightCraft keeps to its part (`made`) and doesn't use them. No level change.
- Files: `lightcraft-cloud/` (copy).
- Tests run / results: `lctest.sh` (app unit tests, instrumented tests compiled) passes.
- Not yet checked: nothing to see here.

### 2026-12-24 — Shared library: less memory for a large index (Claude, no build)
- What and why: copied from storage-distributor (Shutterkeep dev-131). Folding one copy of the index into another, and listing it
  again, goes by what changed only; equal parts are shared. `drive.json` is written only when it changed. No format or level change.
- Files: `lightcraft-cloud/` (copy).
- Tests run / results: `lctest.sh` (app unit tests, instrumented tests compiled) passes.
- Not yet checked: nothing to see here; it comes with the next build.

### 2026-12-24 — Masks and zoom (Claude, CI dev-65)
- What and why: the owner approved the mockup (claude.ai/artifact/PwVUzFUgEjpDTf9RUuSMoq), step 1 of Shutterkeep's
  `docs/LIGHTCRAFT_UI_PLAN.md`. `ui/MaskShapes.kt`: what a finger does to a gradient, apart from the screen
  (`GradientShape`, `Grip`; points in long edges, so angles are angles). `ui/MaskShapeOverlay.kt`: drawing them, the brush's
  rings (as `spread_fade` paints: the outer one where a tenth is left), `PlaceShapeOverlay`, `EyeButton`.
  - Linear: a line or its dot changes only the width, the blue handle turns, the band between moves. Radial: four dots, a
    turn handle, a feather dot, moved from anywhere inside. A tap on a dot is no undo step any more.
  - `addMask` / `addMaskPart` of a gradient only set `ed.placing`; `placeShape` makes the mask once it is drawn. Masking is
    already a mode then; its X, ✓ and Back leave only the drawing.
  - The brush keeps its size on the screen: `brushStroke(points, zoom)` sends size / zoom. A value's box can be dragged.
  - `PhotoView`: zoom and place are read only where drawn (a pinch rebuilt the editor at every step). `fixed` (Crop,
    targeting) shows the whole photo; the curve keeps the zoom (`twoFingers`). Two-finger double-tap in Masking, Remove
    and the curve; one-finger double-tap on gradient and selection masks. No coasting after a pinch, sharp at once.
  - `beforeByEye`: before and after with the bars left in place; not in Crop (it draws its own frame).
  - The chosen mask's menu: a tap on it, or press and hold any mask.
- Files: `ui/MaskShapes.kt`, `ui/MaskShapeOverlay.kt` (new, + `MaskShapesTest`, 10), `MaskTool.kt`, `EditorScreen.kt`,
  `CurveTool.kt`, `AppViewModel.kt`.
- Tests run / results: app unit tests pass. The real editor (Robolectric, the engine built for the computer, scratch copy, not
  committed) driven with one and two fingers: 26 checks pass, the screens looked at beside the mockup.
- Not changed: Remove's brush still covers the same part of the photo at any zoom (its size is also the picked spot's).
- Not yet checked (needs phone): Shutterkeep's ROADMAP 0zzm; sideways.

### 2026-12-24 — Merges left to the owner's own server (Claude, CI dev-64)
- What and why: the owner can now have a merge server of their own (Shutterkeep's repo, `worker/cloud/`). While it is switched on in
  Shutterkeep, `MergeWorker` leaves sets to it until 20 minutes after they were asked for or after the server last did
  something (`MergeState.serverHas`, shared library), then makes them here. It looks again by itself then (`WORK_LATER`).
- Files: `shutterkeep/MergeWorker.kt`, `lightcraft-cloud/` (synced from 99fe2a2).
- Tests run / results: app unit tests and the shared library's pass.
- Not yet checked (needs phone): Shutterkeep's ROADMAP 0zzl.

### 2026-12-24 — The merge engine as a program; merges shared between devices (Claude, CI dev-63)
- What and why: for Shutterkeep's worker, which makes HDR merges on a Linux computer. New `apps/lightcraft-merge` (package
  `lightcraft-merge-tool`, program `lightcraft-merge`): one preview or full-size merge as JSON on standard input, the answer
  as JSON on standard output, through `MobileSession`; memory held to `LIGHTCRAFT_MERGE_MB`. In the app: `MergeWorker` says how long
  other devices should leave a set to this phone (`workUntil`: 2 hours while merging, 6 while only the DNG is to be saved) and
  takes over one whose time is up on another device (`freed`). `NefFront` and the partial downloads moved to the shared library (`MergeFiles`).
- Files: `apps/lightcraft-merge/` (new), `Cargo.toml`, `Cargo.lock`, `app/.../shutterkeep/MergeWorker.kt`, `CloudLibrary.kt`,
  `NefFront.kt` and its test (moved), `lightcraft-cloud/` (copied from Shutterkeep, 6d85eaa).
- Tests run / results: app unit tests pass; the program merged three real Z 8 NEFs through the worker's tests (about 20 s on 4 cores, no graphics card).
- Not yet checked (needs a phone): taking over a merge from another device.

### 2026-12-24 — A merge's preview downloads 1.3 MB a photo, not all of it (Claude, CI dev-62)
- What and why: a 1024 px preview of an HDR set or panorama downloaded every original (45 to 60 MB; 7 MB of a High
  Efficiency NEF). `NefFront.forPreview` finds a NEF's headers (320 KB) and the smallest picture of 1600 px or more the camera
  put in it (1620 x 1080, 0.4 to 1 MB); `CloudLibrary.downloadForPreview` writes them in their places in an otherwise empty
  file (`merges/<set>/small`, deleted after the preview). The engine's `merge.*` commands take `cameraPictures` (previews
  only): `lightcraft_merge::load_camera_picture` uses that picture with the raw's exposure and orientation. A photo that
  can't be read that way, and files that aren't NEFs: the whole originals as before. The originals are now downloaded when
  the user taps Merge. The set's note still says "from the camera's JPEGs" when a photo is High Efficiency.
- Files: `shutterkeep/NefFront.kt`, `CloudLibrary.kt`, `MergeWorker.kt`, `crates/merge/src/frame.rs`, `lib.rs`,
  `crates/engine/src/merge.rs`; tests `NefFrontTest.kt` (+2), `crates/merge/tests/it/camera_jpeg.rs` (+1), `crates/engine/src/tests/merge.rs`.
- Tests run / results: the app's unit tests, the engine's merge tests and the merge crate's camera picture tests pass.
  Tried on five real NEFs (Z 6, Z 8); a preview of three real Z 8 files cut down this way: 0.8 s, before 2.4 s, and the picture is right.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zzj.

### 2026-12-24 — Merges on battery when wanted; mask handles keep their size when zoomed (Claude, CI dev-61)
- What and why: the owner's requests. (1) Menu › Shutterkeep › "Merge only while charging" (`LibrarySettings.mergeCharging`, on by
  default). Off, or with the album's own setting off, a full-size merge also starts on battery, not below 20 %
  (`MergeWorker.mayMerge`, looked at again before each set). (2) Everything drawn on the photo in Masking, the range picker
  and Remove is inside the layer scaled by the zoom, so handles, lines and the finger's reach grew with it (a reach of
  36 dp was 300 dp at 8x). `Density.onZoomed` / `drawOnZoomed` (EditorScreen.kt) divide them by the zoom: use them for
  anything new drawn there. (3) Choosing Remove while zoomed in keeps the zoomed part sharp.
- Files: `shutterkeep/LibrarySettings.kt`, `MergeWorker.kt`, `ui/DrawerPages.kt`, `EditorScreen.kt`, `MaskTool.kt`, `RangePicker.kt`,
  `RemoveTool.kt`, `AppViewModel.kt`; tests `MergeWorkerTest.kt` (+2), `OverlayDensityTest.kt` (new).
- Tests run / results: the app's unit tests pass. The real editor was run under Robolectric in a scratch copy (not
  committed): pictures at about 9x, and a drag far from the handles no longer moves a linear or radial mask.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zzi. The plan for more touch controls: Shutterkeep's
  `docs/LIGHTCRAFT_UI_PLAN.md`.

### 2026-12-24 — Main edit shared with Shutterkeep; merges at full size again (Claude, CI dev-60)
- What and why: with Shutterkeep dev-127. (1) `EditRecord` has `mainAt` (when the main variant was chosen: `Variants.mainAt`)
  and a `thumbnail` for each variant but the main one (`EditSync.withLooks`, kept in memory by settings), so Shutterkeep
  can show and choose between them. Neither changes an edit's `signature()`. (2) `EditSync.takeMains`: a variant chosen
  in Shutterkeep (`meta.folders` › `mainEdits`) becomes the main one here at the next refresh, when it is the later choice.
  (3) `ClientEditsWorker` saves the variant a client album names (`ClientPhoto.variant`), not only the main one. (4) The
  owner's HDR was made at about 5 MP: `memory::room_now` took 3/4 of what Android calls available, little while other apps are
  kept in memory. Now at least a quarter of the RAM (`memory::room`); after LightCraft was closed during a merge
  (`Tries` ≥ 1) `careful` goes back to the free memory only, and from the third try to 5000 px. (5) `MergeSet.again`:
  a set merged already is made once more when asked for in Shutterkeep; `workAt` of a finished merge is later than the answer.
- Files: `shutterkeep/EditSync.kt`, `CloudEdits.kt`, `CloudLibrary.kt`, `ClientEditsWorker.kt`, `MergeWorker.kt`,
  `variants/Variants.kt`, `ui/AppViewModel.kt`, `crates/engine/src/memory.rs`, `merge.rs`, `lightcraft-cloud/` (copy); tests
  `CloudEditsTest.kt`, `ClientEditsTest.kt`, `VariantsTest.kt`, `crates/engine/src/tests/merge.rs`.
- Tests run / results: the app's unit tests and the engine's merge tests pass.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zzh; the memory of a full-size merge on the owner's phone.

### 2026-12-24 — Merges are there sooner; Shutterkeep opens a photo in the editor (Claude, CI dev-59)
- What and why: the owner found merging slow, and "Edit in LightCraft" opened the home page. (1) `MergeWorker.merge` works in
  two turns: it merges and saves the JPEG (record: `merging` with `picture`, which Shutterkeep shows in place of the
  photos), and only after every other set's merge and preview saves the DNG (about 170 MB). `Made.picture` remembers
  the first turn; the second doesn't wait for the charger. (2) `NefFront` + `CloudLibrary.downloadForMerge`: of a High
  Efficiency NEF only the front is downloaded (7 of 25 to 35 MB), the rest of the file is left empty; the engine only
  reads the camera's JPEG of it. (3) `CloudLibrary.keepMade`: the last six merged DNGs stay on the phone as downloaded
  originals. (4) An undone merge made again brings its files out of the trash (they were `AlreadyThere`, trashed).
  (5) `MainActivity` takes `ai.storyteller.lightcraft.EDIT_LIBRARY_PHOTO` (extra `entry`): `AppViewModel.openLibraryPhoto` looks the
  id up among the library's photos only, refreshing first when it isn't here yet. (6) The log gives the time of each part.
- Files: `shutterkeep/MergeWorker.kt`, `NefFront.kt` (new), `CloudLibrary.kt`, `engine/Engine.kt`, `MainActivity.kt`,
  `ui/AppViewModel.kt`, `AndroidManifest.xml`; tests `NefFrontTest.kt` (new, 2), `MergeWorkerTest.kt`,
  `LibraryPhotosTest.kt` (+1, on the emulator).
- Tests run / results: the app's unit tests pass; a real Z 8 High Efficiency file cut to its front, taken as three shots, merged full size on a computer.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zzg.

### 2026-12-24 — Full-size merges cut off are made again, with less memory (Claude, CI dev-58)
- What and why: on the owner's phone a merge stayed "Merging full size" with nothing running. A merge begun and never
  finished was to be retried after 2 h by treating it as FAILED, but `nextStep` leaves a FAILED set alone until the
  user answers again, so it never was. Now `MergeWorker.cutOff`: at the next run (only one runs at a time) it is made
  again. Stopped by Android (charger or connection gone): the set goes back to waiting. A lost connection no longer
  makes a set FAILED. `Made`: a finished merge is kept in the cache until saved. `Tries`: merges during which the app
  was closed; after two, photos at 5000 px (engine parameter `maxEdge`); after three, FAILED with a reason.
- Memory: `merge_hdr` works out saturation a row at a time and frees the photos before the overlay and the DNG: three
  45 MP photos 3.0 → 2.3 GB at most (the weights are unchanged). On Android photos that don't fit in 3/4 of the free memory
  together are read smaller (`memory::room_now`, `edge_in_memory`; `LIGHTCRAFT_MERGE_MB` tries it on a computer). The
  merge's info has `smaller` and `maxMemoryMb`. `examples/merge_bench.rs` measures it.
- File names: `_DSC0690-HDR.dng`, not `00-_DSC0690-HDR.dng` (the cache numbers its files).
- Log: "merges: full size: …" lines (began, downloaded, merged, saved, stopped, failed), and at start how the app last
  ended (`ApplicationExitInfo`).
- Files: `shutterkeep/MergeWorker.kt`, `engine/AppLog.kt`, `crates/merge/src/hdr.rs`, `crates/engine/src/merge.rs`,
  `memory.rs`, `examples/merge_bench.rs`; tests `MergeWorkerTest.kt` (+3), `crates/engine/src/tests/merge.rs` (+2).
- Tests run / results: lightcraft-merge, the engine's merge tests and the app's unit tests pass.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zzf; whether memory was why the app was closed.

### 2026-12-23 — Edits saved as files for Shutterkeep's client albums (Claude, CI dev-57)
- What and why: Shutterkeep hands photos to clients as copies; an edit kept only as settings has no file to
  copy. New `shutterkeep/ClientEditsWorker.kt`: reads the client album records (`lcclient.*`, shared library
  `ClientAlbums.kt`), and for each photo an album waits for downloads the original into the cache, applies the
  newest edit record (the variant shown in place of the photo), exports a full-size JPEG (quality 95) into the
  album's `Edited` folder like "Save to Shutterkeep", and notes the file (or why not) in this device's own
  record. In a library of its own in the cache, four photos per save, never beside a merge
  (`MergeWorker.runs`). Started by the `CLIENT_NUDGE` broadcast and after a refresh when the records changed;
  tells Shutterkeep with `CLIENT_EDITS_SAVED`. Runs on any network (Shutterkeep asks only on one it may use).
- Files: `shutterkeep/ClientEditsWorker.kt` (new), `CloudLibrary.kt`, `MergeWorker.kt`, `Shutterkeep.kt`,
  `AndroidManifest.xml`, `lightcraft-cloud/` (copy, 7a8da28); tests `ClientEditsTest.kt` (5), and
  `editsAreSavedForAClientAlbum` in `LibraryPhotosTest` (emulator, in CI).
- Tests run / results: shared-library and app unit tests pass; the emulator test runs in CI.
- Not yet checked (needs a phone): Shutterkeep's ROADMAP 0zze, steps 5 and 6.

### 2026-12-23 — A dropped HDR preview is made again (Claude, CI dev-56)
- What and why: copied from Shutterkeep (cf4eed2). After "Not this one", `MergeWorker` drops the set's preview;
  when that answer was taken back (or lost), the set counted as previewed without a preview and was never
  looked at again: Shutterkeep said "Found 2 sets" for ever. `MergeSet.needsPreview` / `nextStep` now ask for a
  new one. A set found again (`found`) no longer undoes a preview or a merge (`MergeState.of`).
- Files: `lightcraft-cloud/` (copy).
- Tests run / results: shared-library (2 new) and app unit tests pass.
- Not yet checked (needs a phone): Shutterkeep's ROADMAP 0zzd, step 4.

### 2026-12-23 — Shared library: OpenDrive's own thumbnails (Claude, no build)
- What and why: copied from Shutterkeep (d01b2de): `OpenDriveThumbs`, `Provider.readyPicture` and
  `Fleet.readyPicture` get the thumbnail OpenDrive makes of a file. Not used by this app yet.
- Files: `lightcraft-cloud/` (copy).
- Tests run / results: shared-library and app unit tests pass.
- Not yet checked: nothing new to check by hand.

### 2026-12-23 — Shared library: less of a JPEG read for its grid picture (Claude, no build)
- What and why: copied from Shutterkeep (fd671c6): `PieceReader` asks for 128 KB of a JPEG first, not 320, and
  for only the preview's own bytes; `MediaInfo.hasThumbnail`. No app change.
- Files: `lightcraft-cloud/` (copy).
- Tests run / results: shared-library and app unit tests / compile pass.
- Not yet checked: nothing new to check by hand.

### 2026-12-23 — Shared library: quicker give-up on a silent server; log by service (Claude, no build)
- What and why: copied from Shutterkeep (0686564): a request for part of a file gives up after 60 s without an
  answer (was 120), and `PictureLog` sums up background requests by service. No app change.
- Files: `lightcraft-cloud/` (copy).
- Tests run / results: see the commit; the library's own tests pass in Shutterkeep.
- Not yet checked: nothing new to check by hand.

### 2026-12-23 — Merge jobs no longer stuck behind Wi-Fi; High Efficiency NEFs merged (Claude, CI dev-55)
- What and why: the owner's album had 9 sets found and no preview. (1) `MergeWorker.schedule` appended to the
  unique work: a job made with "Use mobile data" off waited for Wi-Fi and every later one waited behind it, even
  with the switch on since. A job that hasn't begun is now replaced; the switch schedules one; the charging job
  likewise. (2) A refresh that found no new photos (and the background refresh) returned before looking at merge
  records. (3) `load_frame_with` failed on Nikon High Efficiency NEFs (JPEG XS, can't be decoded; reproduced with
  Z 8 samples), so their sets were written NO_MATCH: a raw that is `Unsupported` is now merged from the camera's
  largest JPEG in it (at least 1600 px), with the raw's exposure and orientation; the merge's info has
  `cameraJpegs`, the set's note "from the camera's JPEGs". Sets given up before are tried once more
  (`triedBeforeCameraJpegs`: old notes hold the file's path, new ones only its name). (4) A set's photos are
  downloaded 3 at a time; runs never overlap (`runs`); "merges:" lines in the shared log.
- Files: `shutterkeep/MergeWorker.kt`, `CloudLibrary.kt`, `ui/DrawerPages.kt`, `crates/merge/src/frame.rs`,
  `crates/engine/src/merge.rs`; tests `MergeWorkerTest.kt` (2), `crates/merge/tests/it/camera_jpeg.rs` (2).
- Tests run / results: lightcraft-merge and app unit tests pass; an HDR of a real Z 8 High Efficiency photo at
  three simulated exposures merges with the right exposures (-2, 0, +2 EV).
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zz; a full-size merge's memory on the phone.

### 2026-12-23 — Shared library: camera JPEGs' larger previews; storage rules kept (Claude, no build)
- What and why: copy of the shared library at 08977b9 (Shutterkeep dev-118). `MediaInspector` finds the 640 and
  1920 px previews Nikon and DJI JPEGs keep after the photo (MPF). `DriveSync.editPlacementRules` reads the
  library's storage rules before changing one (manager only: not used here). No change in this app's own code.
- Files: `lightcraft-cloud/`.
- Tests run / results: the shared library's and this app's unit tests pass.
- Not yet checked: nothing here.

### 2026-12-22 — Shared library: which photos get a packed grid picture (Claude, no build)
- What and why: copy of the shared library at c9d0852 (Shutterkeep dev-117): `ThumbPacks.worthPacking` and
  `ThumbPacks.around` as a function of its own (`Reader.around` uses it). Nothing changes in this app.
- Files: `lightcraft-cloud/`.
- Tests run / results: this app's unit tests pass.
- Not yet checked: nothing.

### 2026-12-22 — Grey tiles: leftover copies of an import cut short (Claude, CI dev-54)
- What and why: the owner's log settles it. The grey tiles had no library record: the engine tried to draw
  an original that isn't there ("No such file"), then nothing asked for a picture. All 515 December photos
  that do have a record had their picture on the phone. A refresh adds photos to the catalog and writes their records
  after; stopped in between (the likely cause: the out-of-memory crashes of 18 December), they stay without a
  record and the next refresh adds them again. Now each refresh, before adding anything,
  runs `CloudLibrary.tidyLeftovers`: `CloudPlanner.leftovers` (pure, tested) follows one copy of each photo and
  takes out the others. A copy that was edited, rated, flagged, labelled, has variants or is in an album is
  never taken out (it replaces a followed copy nothing was done to). No file is deleted. A photo deleted
  here doesn't come back through a copy. The log line "drawn by LightCraft" now says "it has no library record".
- Files: `apps/lightcraft-android/src/lib.rs` (`cloud_leftovers`, `cloud_photo_worked`,
  `drop_cloud_leftovers`), `src/tests.rs` (+1), `shutterkeep/CloudPhotos.kt`, `CloudLibrary.kt`,
  `ui/AppViewModel.kt`, `CloudPhotosTest.kt` (+4), `LibraryPhotosTest.kt` (+1, emulator).
- Tests run / results: `cargo test --lib cloud` and the app's unit tests pass; the emulator test runs in CI.
- Not yet checked (needs phone): ROADMAP 0zw. Also seen in the log, not changed: opening the index
  fills most of the 512 MB heap and other threads wait for memory for about 3 s.

### 2026-12-22 — A log of what happened to each grid picture (Claude, CI dev-53)
- What and why: the owner asked for a log to share when tiles stay grey. `AppLog.pictures` (shared
  library's `PictureLog`) notes each tile's wait, where its photo is kept, its requests and how it
  ended; "Share the log" on the Shutterkeep page adds a count of photos without a picture by month
  and account (`CloudLibrary.pictureReport`) and the app's own log, without email addresses.
- Files: `engine/AppLog.kt`, `LightcraftApplication.kt`, `shutterkeep/CloudLibrary.kt`,
  `shutterkeep/Shutterkeep.kt`, `ui/AppViewModel.kt`, `ui/DrawerPages.kt`, `LibraryPhotosTest.kt`,
  `lightcraft-cloud/` (synced).
- Tests run / results: app unit tests pass; the emulator test checks the log is written (CI).
- Not yet checked (needs phone): storage-distributor ROADMAP 0zv.

### 2026-12-22 — Grid pictures read less of each file (Claude, CI dev-52)
- What and why: dev-50 made no visible difference on 4G. The grey tiles are photos kept only on
  OpenDrive without a packed thumbnail; each cost megabytes to find a small JPEG in its RAW file. Now
  `CloudLibrary` reads them with `Fleet.reader(pieces = true)` and `MediaInspector.gridPicture` (shared
  library). Measured on real Z 8 and Z 6 files: 2 to 3 MB per tile before, 320 KB in one request now. The Shutterkeep page (On this phone) shows pictures fetched while scrolling, how long the
  last took, the last failure (`CloudLibrary.tilePictures`), and "Share the log" (`engine/AppLog.kt`,
  this app's log only).
- Files: `shutterkeep/CloudLibrary.kt`, `ui/DrawerPages.kt`, `ui/AppViewModel.kt`, `engine/AppLog.kt`
  (new), `engine/PhotoFiles.kt`, `lightcraft-cloud/` (synced).
- Tests run / results: app unit tests pass, emulator tests compile (CI runs them).
- Not yet checked (needs phone): storage-distributor ROADMAP 0zv.

### 2026-12-22 — Tiles on screen get their pictures at once, as in Shutterkeep (Claude, CI dev-50)
- What and why: the owner's video on 4G: grey tiles stayed grey for the 24 s filmed after LightCraft
  opened, while Shutterkeep filled the same ones. A tile's picture waited for, in turn: the engine
  opening, the link being checked on every account, the newest index being read (all inside
  `openLibrary`, under the `opening` lock), and Shutterkeep's thumbnail list being downloaded again at
  every start. From code, not from a phone log: which part took longest wasn't measured.
  Now: (1) `CloudLibrary.kept` opens the drive from the phone's copy (`Shutterkeep.openKept`, no
  network); `library(fresh = true)` checks the link and pulls afterwards, under `writing`; an
  original whose copy moved since is tried again after a pull. (2) An untouched library photo's
  picture is fetched without the engine (`AppViewModel.fetchedPicture`), and tried again while its
  tile is shown. (3) `TileAsks`: a tile drawn again while its picture downloads waits for that
  fetch (it used to be told no and stayed grey); ones scrolled past before their turn are dropped; a
  stalled one gives its turn back after 15 s. (4) The lists of packed pictures are kept on the phone
  (`picture-lists`, encrypted); a tile asks for its small picture first (`smallNow`), and every
  picture in the 4 MiB pieces downloaded for it is kept (`ThumbPacks.Reader.around`), so the tiles
  around it fill too; then the sharp one. (5) Background fetching lets tiles on screen go first.
- Files: `shutterkeep/CloudLibrary.kt`, `Shutterkeep.kt`, `CloudPhotos.kt`, `TileAsks.kt` (new, +
  `TileAsksTest`, 4), `ui/AppViewModel.kt`, `ui/LibraryScreen.kt`, `LibraryPhotosTest` (emulator: tiles
  get pictures while the accounts don't answer a listing), `lightcraft-cloud` synced from
  storage-distributor 9136fa5.
- **Don't use dev-49**: no picture could be saved (`File.createTempFile("p", …)`: a prefix needs 3
  letters or more). The emulator tests caught it; fixed in dev-50, and `smoke.sh` now prints the
  app's own log lines when an instrumented test fails.
- Tests run / results: `:app:testDebugUnitTest` passes; the emulator tests pass in CI (dev-50).
- Not yet checked (needs a phone): Shutterkeep's ROADMAP 0zu.

### 2026-12-22 — Performance review: faster dev builds, library list, tiles (Claude, CI dev-48)
- What and why: the owner asked for a performance review of the three apps. Measured on an
  85,000-photo library on a computer (`tests/large_library_timing.rs`): (1) the `dev-N` releases were
  the **debug** APK, which Android runs much slower: CI now publishes the new `phone` build type (same
  app id `.debug` and debug key, so it installs over the earlier ones; not debuggable, not shrunk by
  R8, its libraries' ART profiles kept; arm64 only). The emulator tests still run the debug APK.
  (2) `photos()` spent ~90 % of its time writing each photo's settings as JSON for `settings_hash`;
  `SettingsHashes` remembers the last few settings: 1.06 s → 0.18–0.20 s. (3) `library_overview`
  counts instead of listing and sorting: 0.73–0.82 s → 0.12–0.15 s. Both run on every
  `refreshPhotos()`. (4) `previewKey` (the preview files' names) without `"%02x".format`: ~1 s → 0.03 s
  for 85,000. (5) `CloudRecords` is read without a lock, so tiles don't wait while a refresh writes it;
  the start-up warm-up really reads it now.
- Bugs of dev-47 fixed: a grid picture drawn from the preview stayed after the original arrived
  (`TileStore.forget` on `install`; the folder is now `grid-tiles`, the old `tiles` is deleted);
  pictures read from Google Drive packs counted towards the day's OpenDrive number.
- dev-47's first emulator run failed ("a preview for the grid") and passed when run again. Cause not
  proven: the test fetched pictures only if the emulator's network counted as unmetered (no network
  yet counts as metered). The test now allows any network and says the state if it fails again.
- Files: `.github/workflows/android.yml`, `android/app/build.gradle.kts`, `src/lib.rs`, `src/tests.rs`,
  `shutterkeep/CloudPhotos.kt`, `CloudLibrary.kt`, `ui/TileStore.kt`, `ui/AppViewModel.kt`, tests.
- Tests run / results: Rust crate tests (30) and Android unit tests pass.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zt.

### 2026-12-22 — Opening as fast as Lightroom: quick start, albums kept, pictures kept (Claude, CI dev-47)
- What and why: the owner's screen recording showed Lightroom's grid in 2 s and LightCraft's
  "Opening your library…" for 10 s, the Shutterkeep albums ~15 s later and grey tiles. Measured
  on an 85,000-photo library (`tests/large_library_timing.rs`, ignored by default): opening read
  the 185 MB `catalog.snap` twice (header, then whole), then `photos()` and the overview took ~2 s.
  (1) `crates/catalog` journal: the snapshot is parsed once (its `format`/`version` checked after;
  the header pass only on a parse error, for the right message): open ~20 % faster.
  (2) `ui/QuickStart.kt`: the All photos list (gzip binary) kept 5 s after each change of the
  library's list; drawn at once at start while the engine opens; a tap before then opens the photo
  once the library is open. (3) `shutterkeep/KeptAlbums.kt`: the trips and day albums kept after
  each `makeAlbums`; `loadAlbums` shows them at once (the start refresh makes them again).
  (4) `ui/TileStore.kt`: grid pictures the engine renders kept in `noBackupFiles/tiles` (by photo
  id and settings hash, oldest dropped past 2 GB); `thumbnail()` reads kept pictures and library
  previews on 6 threads (`tileReads`) without waiting for the engine; RGB_565; memory cache a fifth
  of the heap (≤192 MB); `prefetchTiles` reads the next 60 photos' kept pictures in the scroll
  direction. (5) OpenDrive: instead of 100 a refresh, up to 10,000 pictures a day (`RATIONED_PER_DAY`,
  ~3 GB, on Wi-Fi) from files kept only on OpenDrive, all kept on the phone; on-screen ones as before.
- Files: `crates/catalog/src/journal.rs`, `apps/lightcraft-android/tests/large_library_timing.rs`,
  `ui/QuickStart.kt`, `ui/TileStore.kt`, `shutterkeep/KeptAlbums.kt`, `ui/AppViewModel.kt`,
  `ui/LibraryScreen.kt`, `shutterkeep/CloudLibrary.kt` (+ `QuickStartTest`, `KeptAlbumsTest`).
- Tests run / results: catalog tests pass (312); app unit tests pass; timing test.
- Not yet checked (needs a phone): Shutterkeep ROADMAP 0zs.

### 2026-12-21 — Select Subject, Sky and Object on the phone (Claude, CI dev-46)
- What and why: the owner approved the mockup (claude.ai/artifact/1GmNdhLQ9WE1KPYXas649C). The
  Android build leaves SAM 3 out, so the new mask sheet now has a first group of AI selections
  worked out on the phone with small ONNX models (ONNX Runtime Android 1.32.0, MIT), each
  downloaded the first time it is used (a dialog says its size) into `noBackupFilesDir/ai-models`,
  pinned by size and SHA-256: Select Subject = U²-Netp (4.6 MB, Apache-2.0, rembg's export);
  Select Sky = PP-MobileSeg-Base ADE20K, class 2 (24 MB, Apache-2.0); Object = MobileSAM encoder +
  decoder (45 MB, Apache-2.0). The answer is a `SegMask` (`ai/SegMaskCodec.kt`: logits ×8 in signed
  bytes, raw deflate, base64) passed as the mask's `seg`, so the engine needs no model: Subject/Sky
  add a `prompt` component (text "subject"/"sky"), Object adds an `object` component with its
  clicks and each later tap replaces it with `mask.update`. Add/Subtract work too (`op`). New
  engine call `segment_input_job` / uniffi `render_segment_input(id, edge)`: the photo as AI
  selections read it (uncropped, without lens corrections, Upright, Transform or masks).
  Sky's 150-class answer (157 MB) is written into JNA native memory (pinned output), not the
  Java heap. Taps go through `toPhoto` (the corrected frame), so on photos with strong lens
  corrections an Object tap can be slightly off; Make it sharper (SAM 3 on the worker) is later.
- Files: `crates/engine/src/segment.rs`, `apps/lightcraft-android/src/lib.rs`,
  `android/gradle/libs.versions.toml`, `android/app/build.gradle.kts`, `ai/AiModels.kt`,
  `ai/AiSelect.kt`, `ai/SegMaskCodec.kt` (+ `SegMaskCodecTest`, 4), `ui/AiSelectUi.kt`,
  `ui/AppViewModel.kt`, `ui/MaskTool.kt`, `ui/EditorScreen.kt`, `ui/LightcraftRoot.kt`.
- Tests run / results: `cargo check` of the engine and app crates; Kotlin compiles;
  `SegMaskCodecTest` passes; the models' inputs and outputs and the Object tap mapping checked
  with ONNX Runtime on a desktop (good Subject and Sky masks on test photos).
- Not yet checked (needs a phone): speed and memory on the phone (Sky is the heaviest), the
  download dialog, Object taps (Shutterkeep ROADMAP 0zr).

### 2026-12-21 — Swiping in the editor follows the grid's order (Claude, CI dev-45)
- What and why: in a Shutterkeep trip the owner swiped to the next photo and got the previous one.
  The grid shows a trip day by day, oldest day first (`tripSegments`), but the editor's neighbours
  came from `photos`, which is in the library's sort order (newest first). `AppViewModel.gridPhotos()`
  is now the list in the order the grid shows (the trip's segments flattened, else `photos`, kept
  until `photos`, `view` or `skAlbums` change); `neighbourInfo`, `showNeighbour` and
  `prefetchNeighbours` use it. The editor's previews are remembered per view as well.
- Files: `ui/AppViewModel.kt`, `ui/EditorScreen.kt`.
- Tests run / results: `:app:compileDebugKotlin` passes; CI runs the rest.
- Not yet checked (needs a phone): swiping left in a trip opens the next photo of the grid.

### 2026-12-21 — HDR sets and panoramas made for Shutterkeep (Claude, CI dev-44)
- What and why: the owner approved the merge mockup (claude.ai/artifact/WtzZ8LDAcEo47hZJ62cec3).
  Shutterkeep finds HDR sets and panoramas in albums where it is turned on and writes them as merge
  records (`lcmerge.*`, shared library `MergeSets.kt`); LightCraft makes them. New
  `shutterkeep/MergeWorker.kt`: for each set's next step (`MergeSet.nextStep`) it downloads the
  photos into the cache, opens a LightCraft library of its own there (never the user's), runs the
  engine's `merge.hdr` / `merge.panorama` / `merge.hdrPanorama`: a ≤1024 px preview first (written
  back as PREVIEWED, or NO_MATCH when a panorama doesn't come out wider than one photo or the merge
  fails), then, once the user taps Merge in Shutterkeep, the full-size DNG (`uploadMerged`, beside
  the first photo) and a 4096 px JPEG in the album's `Edited` folder (`uploadEdited`), with grid and
  small thumbnails packed from the JPEG (`ExportThumbs`). Full-size merges wait for the charger
  unless the album says otherwise; a merge left unfinished for 2 h is started again. Runs after each
  library refresh that sees merge records and when Shutterkeep sends `MERGE_NUDGE` (`MergeNudge`
  receiver, exported, it only schedules the worker). Respects "Use mobile data". Unlinking cancels it.
- Files: `shutterkeep/MergeWorker.kt` (new), `CloudLibrary.kt` (`downloadEntry`, schedule after
  refresh), `Shutterkeep.kt` (cancel on unlink), `AndroidManifest.xml`, `lightcraft-cloud/` (sync
  from storage-distributor ede4b71).
- Tests run / results: `:app:compileDebugKotlin` passes here; unit tests in CI.
- Not yet checked (needs phone): everything on a phone (Shutterkeep ROADMAP 0zp): memory of a
  full-size merge of 45 MP raws on the phone.

### 2026-12-21 — Variants sheet lists the variants again (Claude, CI dev-43)
- What and why: the owner saw the Variants sheet with only its heading and the New variant /
  Compare buttons. `LcSheet` scrolls its own column, so the list's `verticalScroll` plus
  `weight(1f, fill = false)` got no height. The list is now a plain column; the sheet scrolls it.
- Files: `ui/VariantsScreen.kt`.
- Tests run / results: `:app:compileDebugKotlin` passes.
- Not yet checked (needs phone): the list shows, tapping a row switches variant, ⋮ menu works.

### 2026-12-21 — Variant chip fits beside the download ring (Claude, CI dev-42)
- What and why: the owner's screenshots showed the variant chip squeezed to "Va…" / "…" while a
  library photo's original downloads ("Preview"/"Full quality" switch beside it). With that switch
  shown, the chip is now just the variants icon and the variant's letter (`VariantChip(compact)`).
- Files: `ui/VariantsScreen.kt`, `ui/EditorScreen.kt`, `AGENTS.md`.
- Tests run / results: app compiles.
- Shared library synced from: no change.
- Not yet checked (needs phone): the top bar of a library photo while its original downloads.

### 2026-12-21 — Edit variants, compare, synced, saved as variants (Claude, CI dev-41)
- What and why: the owner approved the "Edits like Lightroom" mockup
  (claude.ai/artifact/YHWM8o6AnFnXSkFj5PSYQJ). A photo can have several edits ("variants"): a chip
  at the top of the editor names the one being edited and opens the Variants sheet (tap to edit
  one; New variant from scratch or a copy of this one; rename, make main, delete). Compare shows
  two (or one and the original) side by side, split or flipped. Variants sync to other devices in
  the edit records (new optional keys `variants`, `variant`, `main`; the signature counts them only
  when present, so old records aren't sent again; the record's thumbnail is the main variant's look,
  which Shutterkeep shows in place of the photo). Save to Shutterkeep with variants offers which to
  save, named "DSC_1234 (Name).jpg" in the album's `Edited` folder; saving one again replaces its
  file (`Outbox` replace flag → `DriveSync.uploadEdited(replace = true)`, the old one to the trash).
  Engine: `version.set` (another device's versions); mobile `export_settings` (export a variant's
  settings without changing the photo's), via `Session::with_develop`.
- Files: `variants/Variants.kt` (new), `ui/VariantsScreen.kt` (new), `ui/AppViewModel.kt`,
  `ui/EditorScreen.kt`, `shutterkeep/CloudEdits.kt`, `EditSync.kt`, `Outbox.kt`, `SaveWorker.kt`,
  `Shutterkeep.kt`; `crates/engine/src/cmd/develop.rs`, `lib.rs`, `tests.rs`; `src/lib.rs`;
  shared library synced (`EditLooks.kt`, `DriveSync.uploadEdited(replace)`).
- Tests run / results: `:app:testDebugUnitTest` passes (new `VariantsTest`, records and outbox tests);
  `cargo test -p lightcraft-engine versions_` passes; shared-library tests pass in Shutterkeep's repo.
- Shared library synced from: storage-distributor 0d7f3a8.
- Not yet checked (needs phone): everything on screen (Shutterkeep ROADMAP 0zo); a variant made on
  one phone reaching another.

### 2026-12-21 — Pick/Reject and stars shared with Shutterkeep (Claude, CI dev-40)
- What and why: the owner asked for culling done in either app to show in the other. LightCraft's
  Pick/Reject flags and star ratings now go to the library's culling marks (the same ones
  Shutterkeep's Clean up uses; `AlbumFolders.setFlag/setRating`, no format change), and marks made
  in Shutterkeep come to LightCraft at each refresh. `EditSync.collect` reports each photo's flag
  and stars to `CullSync.noteLocal`; `EditWorker` (and the refresh, when marks wait) saves them with
  `TripFolders.save`; `CloudLibrary.refreshAlbums` then takes the library's changed marks in with
  `photo.rate`/`photo.flag` (not for photos open in the editor). A mark taken in is recorded as
  agreed, so it isn't sent back. The first time, LightCraft's existing flags and stars on library
  photos the library has no mark for are offered to it. The later change wins (each mark's
  `modified`). Unlinking clears `cull.json`.
- Files: `shutterkeep/CullSync.kt` (new), `EditSync.kt`, `EditWorker.kt`, `CloudLibrary.kt`,
  `Shutterkeep.kt`, test `CullStateTest` (6).
- Tests run / results: `:app:testDebugUnitTest` passes.
- Shared library: no change.
- Not yet checked (needs phone): Shutterkeep ROADMAP 0zn.

### 2026-12-21 — Shutterkeep trips and day albums in the albums menu; edits no longer listed twice (Claude, CI dev-39)
- What and why: the owner approved the mockup (storage-distributor change log, 2026-12-21) and saw
  their two exports (Save to Shutterkeep → the album's `Edited` folder) come back as new photos.
  (1) `CloudPlanner.shows` leaves out files in an `Edited` folder (any case, or below one:
  `isEditedVersion`); `plan(..., edits)` drops ones added before even if opened here. (2)
  `CloudAlbums.kt`: `SkAlbums.build(media, folders, photoOf)` gives trips (days in date order, the
  growing one first) and years (day albums newest first, labels "13 Jun · Venice" or "Andromeda 3 ›
  Lights"; Edited folders and albums with no LightCraft photo left out). `CloudLibrary`: the trips
  are kept in `filesDir/shutterkeep/trips.json` and read from the accounts only when the
  `meta.folders` entry changed (`trips.seen`); remade after each refresh; `loadAlbums` when the menu
  opens; `changeTrips` (read, change, `TripFolders.save`); unlink forgets them. UI
  (`ui/ShutterkeepAlbums.kt`): Shutterkeep section in `AlbumList` (Trips with "Show all N trips" and
  New trip, Years by year), `TripDayChips` over a trip's grid, headings "Day 2 · Fri 13 Jun ·
  Venice" (`vm.tripSegments`), trip options sheet, day card (Open in Shutterkeep needs the
  `<queries>` package entry), days picker for a new trip or an existing one. `LibraryView` has
  `photoIds`/`trip`/`day`; `refreshPhotos` narrows to `photoIds`.
- Files: `shutterkeep/CloudAlbums.kt` (new), `CloudLibrary.kt`, `CloudPhotos.kt`, `Shutterkeep.kt`,
  `ui/ShutterkeepAlbums.kt` (new), `ui/AppViewModel.kt`, `ui/LibraryModel.kt`, `ui/LibrarySheets.kt`,
  `ui/LibraryScreen.kt`, `AndroidManifest.xml`, tests `CloudAlbumsTest` (4), `CloudPhotosTest` (+2),
  `LargeLibraryTest`.
- Tests run / results: `:app:testDebugUnitTest` passes.
- Not yet checked (needs phone): the menu with 37 trips and ~6,000 day albums (speed); trip
  changes reaching Shutterkeep and Shutterlink; the two duplicate exports leaving the grid.

### 2026-12-20 — Honest count while getting pictures (Claude, CI dev-38)
- What and why: the owner saw "Getting pictures of the photos: 11 of 79,323" sit for a long time.
  The count was every photo without a picture, though a refresh only tries the packed ones, those
  on accounts without a download limit and 100 from OpenDrive. `CloudLibrary.pictures` now counts
  only those, so the bar can reach the end; the rest still wait for Shutterkeep's thumbnails.
- Files: `shutterkeep/CloudLibrary.kt`.
- Tests run / results: `:app:testDebugUnitTest` passes.
- Not yet checked (needs phone): the count on a large library.

### 2026-12-20 — Small pictures of the whole library; mobile data and other library settings (Claude, CI dev-37)
- What and why: the owner asked for every photo's low-res picture fetched once and kept on the phone,
  only new photos' pictures fetched later, and more settings, including using mobile data
  (unlimited plan). Shared library synced at 57ab2c3 (`ThumbPacks.Tier.SMALL`: `thumbs.sp.`/
  `thumbs.si.`, ≤160 px, 2,000 a pack; any app may pack). `CloudLibrary.pictures` first reads the
  small packs (`smallPictures`, files `<key>.s.jpg` beside the previews, deleted with them), then
  the grid pictures as before. Grid tiles show the small picture at once (`vm.smallPicture`,
  `smalls` cache) and then the sharp one. New `LibrarySettings` (prefs `shutterkeep_library`):
  "Use mobile data" (off: bulk pictures wait for Wi-Fi, on-screen/opened photos still come; on:
  no cap, background check on any network), "Small pictures of the whole library", "Check for
  new photos in the background" (`LibraryWorker.schedule` cancels or picks the network type).
  Shutterkeep page: Downloads group with the three switches, "On this phone" counts
  (`CloudLibrary.onPhone`: sharp/small pictures, originals, space used, last checked). Exports
  saved to the library get packed thumbnails (`ExportThumbs`, as Shutterlink's `BackupThumbs`).
  The old 1,000-a-refresh mobile cap (`MOBILE_PER_REFRESH`) is gone.
- Files: `shutterkeep/LibrarySettings.kt` (new), `ExportThumbs.kt` (new), `CloudLibrary.kt`,
  `LibraryWorker.kt`, `SaveWorker.kt`, `ui/AppViewModel.kt`, `ui/LibraryScreen.kt`,
  `ui/DrawerPages.kt`, `lightcraft-cloud/*` (sync).
- Tests run / results: `:app:testDebugUnitTest` passes.
- Not yet checked (needs phone): first refresh fills every tile with a small picture; switches;
  counts on the Shutterkeep page.

### 2026-12-20 — No "Can't show … No such file" while a photo opens; tiles fill faster (Claude, CI dev-36)
- What and why: the owner's second video (dev-35): tapping a library photo showed "Can't show
  _DSC….NEF: No such file" (the editor asked for a render before its preview was made), and tiles
  filled slowly. `EditorState.ready`: no view or detail render until the file or preview is ready.
  Tiles: an untouched Shutterkeep photo no longer asks the engine (busy adding photos) for a
  render; `pictureNow` uses the drive as open now instead of waiting for a refresh to read the
  newest index, tries Shutterkeep's thumbnail packs first (`lastThumbs`, as the last refresh read
  them), and fetches 6 at a time.
- Files: `shutterkeep/CloudLibrary.kt`, `ui/AppViewModel.kt`.
- Tests run / results: app unit tests pass.
- Not yet checked (needs phone): the error gone; tile speed on mobile data abroad.

### 2026-12-20 — Grey tiles fill by themselves; photos open at once (Claude, CI dev-35)
- What and why: the owner's video showed grey grid tiles that only filled after a tap, "No photos in
  LightCraft yet" for a few seconds at start, and a delay between tapping a photo and the editor.
  Grey tiles were photos kept only on OpenDrive, which waited for Shutterkeep's thumbnail packs.
  Now a tile on screen for 250 ms fetches its own picture (`CloudLibrary.pictureNow`: a few ranged
  reads, 4 at a time, never twice for one with none; a fast scroll past cancels it). The grid says
  "Opening your library…" until the photo list is read (`photosLoaded`). Tapping a photo opens the
  editor at once on the grid picture; the checks, the small preview (fetched if missing) and the
  smart preview are made meanwhile (`openEditorNow(prepare=)`, `Opening` LOCAL/CLOUD/DOWNLOAD), then
  the larger preview and the original load in the background as before. The Shutterkeep refresh at
  start waits 4 s so scrolling and opening come first.
- Files: `shutterkeep/CloudLibrary.kt`, `ui/AppViewModel.kt`, `ui/LibraryScreen.kt`.
- Tests run / results: app unit tests pass.
- Not yet checked (needs phone): tiles filling while scrolling an OpenDrive-only year; tap-to-open
  speed; the opening message.

### 2026-12-20 — Only what changed: quicker refresh, edit sharing and opening (Claude, CI dev-34)
- What and why: the owner asked for speed with a large library and to handle only what changed.
  - Refresh: after going through the library's photos it remembers the drive and the index's
    `changeCount`; the next refresh skips the photo list, plan and pictures when only edit records
    changed (`CloudPlanner.needsPlan` over `Manifest.changedSince`), and only takes edits. Not with
    `force` (the Refresh button), nor while pictures failed or wait for Wi-Fi. Engine lookups in 500s.
  - Edit sharing: `EditSync.collect` over all photos asks only about those changed since its last
    look (new Rust `catalog_revision`, `photos_touched_since`); all of them the first time.
  - Opening a library photo: if the engine has its preview already it opens at once (the preview
    was decoded, encoded and the photo's renders dropped on every open before).
- Files: `src/lib.rs`, `src/tests.rs`, `shutterkeep/CloudLibrary.kt`, `CloudPhotos.kt`, `EditSync.kt`,
  test `LargeLibraryTest` (85,000 photos: plan 25 ms, records written/read ~0.2 s, edit states 0.2 s).
- Tests: cargo `--lib` 29 pass; app unit tests pass.
- Not yet checked (needs phone): how quick opening and refreshing feel.

### 2026-12-20 — Phone warm, refresh stuck on "Reading edits from other devices" (Claude, CI dev-33)
- What and why: `EditStates` (edits.json, several MB with ~84k library photos) was written whole on
  every `put`/`markSeen`, and `EditSync.collect` (on every screen lock, `onStop`, and every refresh)
  called it for each never-touched photo and made two engine calls per photo. Hours of disk writes:
  the phone warmed up and the refresh notification never went away. Now changes are kept in memory
  and written once (`EditStates.flush`, at the end of collect and pull); untouched photos are skipped
  from `PhotoInfo` alone (no `editOf`, nothing stored); engine lookups go 500 photos per call.
  (A colour label alone on an otherwise untouched photo is not noticed until it is edited, rated or
  flagged: `PhotoInfo` has no label.)
- Files: `shutterkeep/CloudEdits.kt`, `shutterkeep/EditSync.kt`, test `CloudEditsTest`.
- Tests: app unit tests pass (new `manyChangesAreWrittenOnceWhenFlushed`).
- Not yet checked (needs phone): warmth, the notification clearing, edits reaching other devices.

### 2026-12-18 — Library photo LightCraft stopped following: relinked and downloaded again (Claude, CI dev-32)
- What and why: dev-31 didn't fix the owner's photo. A photo in `Shutterkeep/<entry>/` whose record was
  dropped (`removed`, e.g. deleted then restored with Undo) or lost isn't treated as a library photo, so
  opening it read the missing original. `CloudLibrary.originalLost(context, engine, photo)` (new Rust
  `photo_path(id)`) relinks it from its folder name: the record comes back (content from the old record
  or the index), not downloaded, and it opens from its preview and downloads. A forgotten record no longer
  deletes the original's folder (an Undo can bring the photo back).
- Files: `src/lib.rs`, `shutterkeep/CloudLibrary.kt`, `ui/AppViewModel.kt`.
- Tests: app unit tests pass. Not yet checked (needs phone): opening _DSC0964.NEF.

### 2026-12-18 — "Can't show … No such file" when opening a library photo (Claude, CI dev-31)
- What and why: opening a library photo showed "Can't show _DSC0964.NEF: …/Shutterkeep/drive.…/_DSC0964.NEF:
  No such file". The photo opened "from its preview", but the engine had no preview for it, so it read the
  missing original. Two causes: a larger preview made earlier (`.large` mark) was trusted without checking
  the engine still had it; and a photo recorded as downloaded whose original had gone from the phone.
  Now: Rust `has_smart_preview(id)`; `CloudLibrary.quickProxy` checks it and falls back to the grid
  preview (dropping the stale mark); `CloudLibrary.originalLost` marks a missing original as not
  downloaded, so the photo opens from its preview and downloads again.
- Files: `apps/lightcraft-android/src/lib.rs`, `src/tests.rs`, `shutterkeep/CloudLibrary.kt`,
  `ui/AppViewModel.kt`.
- Tests: `cargo test --lib cloud` (2 pass, new assertions); app unit tests pass.
- Not yet checked (needs phone): opening the photo that failed.

### 2026-12-18 — Crashes and lag with a large library fixed (Claude, CI dev-29)
- What and why: the owner's 84,000-photo library made LightCraft lag and then crash when "Send now"
  was tapped during the library refresh, and again on reopening. Cause: three separate `DriveSync`s
  (refresh, `SaveWorker`, `EditWorker`), each with its own state folder and its own full copy of the
  index in memory: a second copy ran the phone out of memory. Now there is ONE open library for the
  app (`CloudLibrary.library`, shared via `CloudLibrary.withLibrary`, one writer at a time, pulled
  first); a refresh only pulls the changed parts; it is opened again (link file re-read) only when
  the link changes or every 3 h, and the old one is dropped first. The old `state` and `edits-state`
  folders are deleted. Lag: the photo list (`photos()` + `libraryOverview()` on 84k photos) was
  rebuilt after every batch; now at most every 3 s (`conflate` + `LIBRARY_REFRESH_GAP_MS`).
  `android:largeHeap="true"` as a margin.
- Follow-up (CI's emulator test caught it): with the library kept open, a save after an unlink was
  still sent. `CloudLibrary.withLibrary` now reads the link file again before writing
  (`Shutterkeep.linkStillHolds`: unlinked → stop and drop the open library; changed → open again).
- Files: `shutterkeep/CloudLibrary.kt`, `SaveWorker.kt`, `EditWorker.kt`, `ui/AppViewModel.kt`,
  `AndroidManifest.xml`.
- Tests: app unit tests pass.
- Not yet checked (needs phone): Shutterkeep ROADMAP 0zg.

### 2026-12-18 — Save to Shutterkeep puts a library photo's export in its album's `Edited` folder (Claude, CI dev-28)
- What and why: the owner wants LightCraft's edited pictures to show in Shutterkeep's Edited tab.
  `Outbox` remembers the library photo of each export (a `<name>.for` file beside it);
  `SaveWorker` sends those with the shared library's `DriveSync.uploadEdited` (the photo's album ›
  `Edited`, earlier versions kept as `name (1).jpg`; archive photos read in place stored encrypted so
  the archive on OpenDrive is untouched). If the photo has left the library it goes to
  `LightCraft/<year>/<day>` as before, like exports of phone photos. `AppViewModel.saveToShutterkeep`
  passes the photo's entry from `CloudLibrary.records`.
- Files: `shutterkeep/Outbox.kt` (+ `OutboxTest`), `SaveWorker.kt`, `Shutterkeep.kt`,
  `ui/AppViewModel.kt`; shared library synced at ddbf714 (`uploadEdited`, `EditedSaveTest`).
- Tests: lightcraft-cloud and app unit tests pass.
- Not yet checked (needs phone): Shutterkeep ROADMAP 0zf.

### 2026-12-17 — Library refresh keeps going with the screen locked (Claude, CI dev-27)
- What and why: the owner's import stopped whenever the screen locked and resumed slowly: the
  refresh ran in the screen's ViewModel scope, which Android throttles once the app is in the
  background. It now runs as foreground work (`ImportWorker`, unique, one at a time, data-sync
  foreground service with the "Shutterkeep library" notification), using the app's engine
  (`LightcraftApplication.engine`); the open screen follows its changes through
  `CloudLibrary.changes()`, and photos being edited are kept from other devices' edits through
  `CloudLibrary.busy`. Unlinking cancels it.
- Build numbers: GitHub Actions works again for this (public) repo, and its `dev-N` releases are
  numbered by CI: CI dev-25 = the local "dev-23", CI dev-26 = the local "dev-24". From here on the
  owner installs from the CI releases, and this log uses CI's numbers.
- Files: `shutterkeep/ImportWorker.kt` (new), `shutterkeep/CloudLibrary.kt`, `shutterkeep/Shutterkeep.kt`,
  `ui/AppViewModel.kt`.
- Tests run / results: see CI run for this commit (build, unit tests, emulator smoke).
- Not yet checked (needs a phone): the import going on with the screen locked.

### 2026-12-17 — Library index kept on the phone; progress while reading it (Claude, dev-24)
- What and why: on dev-23 the owner's phone sat at "Reading the Shutterkeep library" for a long time
  with no count (roaming on mobile data). Every refresh opened the library in memory and read its
  whole index (~200 encrypted parts for 84k files) from the accounts again. Now the library reader
  keeps its own copy on the phone (`Shutterkeep.libraryStateDir`, `files/shutterkeep/library-state`),
  so after the first time a refresh reads only the changed parts; sending edits (`EditWorker`) has
  its own copy too (`edits-state`). Both are cleared on unlink and on a new link. While the index
  is read the page shows "Reading the library's index: N of M" with a bar (shared library
  `Fleet.onManifestParts`), then "Listing the library's photos". When notifications are off, the
  page says so and offers "Turn on notifications".
- Files: `shutterkeep/Shutterkeep.kt` (`openLibrary` takes an `onStep`, state dirs),
  `shutterkeep/CloudLibrary.kt`, `shutterkeep/EditWorker.kt`, `ui/DrawerPages.kt`,
  `lightcraft-cloud/` (synced from storage-distributor c72ce95).
- Tests run / results: `:lightcraft-cloud:test`, `:app:testDebugUnitTest` pass; debug APK builds.
- Not yet checked (needs a phone): the first read on mobile data (still the whole index once),
  then a second refresh being quick.

### 2026-12-17 — Library photos added at once; pictures from Shutterkeep's packs (Claude, dev-23)
- What and why: linked to the owner's 84k-photo library, LightCraft sat at "Adding photos from
  Shutterkeep: 0 of 84446". It fetched a preview from each file (several reads per file, mostly from
  OpenDrive, whose downloads are rationed) before adding it, 24 at a time, updating the text only
  per 24, with no notification: days of work, and most of OpenDrive's daily allowance. Now:
  1. Every new photo joins LightCraft's library at once, 500 at a time, with its date from the
     library (`taken`, else from its name/folder) and a small 3:2 shape until its picture is used.
  2. Pictures come next, newest first: from Shutterkeep's thumbnail packs on Google Drive first
     (`ThumbPacks.Reader`, a pack read once for ~400 pictures), then from files with a copy on an
     account without a download limit, and at most 100 a refresh from files kept only on OpenDrive
     (`Fleet.rationed`); the page says how many wait for Shutterkeep's thumbnails. On mobile data
     at most 1,000 pictures a refresh.
  3. The Shutterkeep page shows each step with a count and a progress bar ("Adding photos from
     Shutterkeep: 12,000 of 84,446", "Getting pictures of the photos: …"), notes what's left, and
     shows any error instead of stopping silently. A notification ("Shutterkeep library") shows
     the same; LightCraft asks for notification permission on the Shutterkeep page (Android 13+).
  4. The 6-hourly background refresh runs on Wi-Fi only, shows the notification while it works,
     and also gets pictures of photos already listed without one.
- Files: `shutterkeep/CloudLibrary.kt`, `shutterkeep/LibraryWorker.kt`, `ui/DrawerPages.kt`,
  `lightcraft-cloud/` (synced from storage-distributor bcbcbfd: `ThumbPacks.Reader`,
  `Fleet.rationed`/`freeToRead`, `DownloadMeter.knownAllowance`).
- Tests run / results: `:lightcraft-cloud:test`, `:app:testDebugUnitTest` pass; debug APK builds.
- Not yet checked (needs a phone): the import on the owner's library (how long the packs take on
  Wi-Fi; photos Shutterkeep hasn't packed yet show blank tiles until it does), the notification.

### 2026-12-17 — Shared library: culling marks kept (Claude, no build)
- What and why: copied the shared library at storage-distributor 2696c11 (album folders keep
  Shutterkeep's Clean up marks under `cull` and any top-level key they don't know). LightCraft
  doesn't write album folders, so nothing changes in the app; no new APK.
- Files: `apps/lightcraft-android/android/lightcraft-cloud/` (AlbumFolders.kt, CullMarksTest.kt,
  SHARED.txt).
- Tests run / results: `:lightcraft-cloud:test` passes.

### 2026-12-17 — Shared library synced; AGENTS.md added (Claude)
- Copied the shared library at storage-distributor 0be6e11 (this copy was several syncs behind:
  archiving, refresh reading only changed manifest parts, thumbnail/plain-folder fixes, restorable
  link claim keys). Added this AGENTS.md for handover.
- Tests: `:lightcraft-cloud:test`, app Kotlin compile.

### History before AGENTS.md (summary)
- 2026-12-08/09: CI for pushes (build, tests, `dev-N`, emulator smoke); shared library copied in;
  phase 1: linking UI, Save to Shutterkeep with outbox and worker.
- 2026-12-09/10: phase 2 step 1 (library photos, previews, background refresh) and step 2 (edit
  records synced); Rust `cloud_preview` from the embedded JPEG, WB carried to Kelvin; open at once
  from the preview with a background download and progress ring, Full quality toggle (dev-8).
- 2026-12-10 → 12-16: shared library re-synced with each Shutterkeep format change (single-use
  link codes, plain files, manifest in parts level 2, folders read in place, thumbnails, trips).
  Builds up to dev-22.
