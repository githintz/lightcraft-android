# Shutterkeep library (optional)

LightCraft is a local app: your photos stay on the phone and it sends nothing anywhere, unless you
link it to **Shutterkeep**.

Shutterkeep is a separate app that keeps an encrypted photo library on your own storage accounts
(Google Drive). There's no server in between: the apps talk only to your storage accounts.

## What linking gives you

- **The library's photos in LightCraft.** Every photo and raw file in the Shutterkeep library
  appears in LightCraft's library, with the ones Shutterlink sends from the camera. That includes
  every folder except `LightCraft/`, where LightCraft's own saves go. The grid shows each one's
  preview. Only that preview is fetched until you open the photo.
- **One photo, one tile.** A merged HDR or panorama stands in place of the photos it was made from
  ("HDR ⧉ 3"), and a raw for the JPEG taken with it ("RAW+JPG"), as in Shutterkeep. Chips under the open
  photo lead to each part. Stars, flags and removing go to both files of a pair. The grid's options have a
  switch, **Stack HDRs and RAW+JPG**, that shows every file by itself.
- **Merge by hand.** Choose the shots of a bracket or a panorama and tap the button that appears (or More ›
  Merge photos). You see a preview, leave shots out, and choose how much movement to remove or the panorama's
  shape and edges. The merge goes on in the background and takes its shots' place in the album; open it to make
  it again or undo it. Photos already merged by Shutterkeep's own finding are never merged twice.
- **Search by words.** Type what is in a photo ("sunset over the sea", "snow december 2025", also in other
  languages), or a trip, day, camera or file. **More like this** finds photos that look like one you chose.
  It is off until you turn it on: one download of 305 MB, then the phone looks at each photo's small
  picture once, while it charges. Nothing you type or look for leaves the phone. What it noted of the photos is kept
  encrypted in your library, so your tablet needn't look at them again (Settings › Search by words turns that off).
  It uses SigLIP 2 (Google, Apache-2.0), made smaller.
- **Opening a library photo** is immediate. You edit it from its preview: first the grid's, then
  within a few seconds the largest preview the file embeds (a raw's full-size camera JPEG, read
  without the raw data). Meanwhile the original downloads, checked against the library's content
  id. A ring in the editor's top bar shows how far it is. Your edits move to the original when you
  zoom in, tap **Preview** to switch to **Full quality**, or export the photo; until then the
  preview is what you see. Only the photos you open are downloaded. They stay on the phone in
  `LightCraft Library/Shutterkeep/`. Leaving a photo before its download finishes stops it; it
  starts again next time you open the photo.
- **What the preview changes.** It is the camera's rendering, so the photo may look a little
  different once the original is used. Its sliders act as on the raw, so an edit or a preset looks alike
  on both. Edits are kept as they are. A white balance set on the
  preview becomes the Kelvin value that looks the same on the raw. A white balance in Kelvin (from a
  preset or another device) shows on the preview as the change from what the camera used; when the
  file doesn't say, the preview keeps its colours until the original is used.
- **New photos arrive by themselves.** LightCraft checks the library when it opens and comes back
  to the front (at most every ten minutes), and Settings › Shutterkeep › Refresh checks now. A
  background job fetches the previews of new photos every few hours, even with LightCraft closed.
- **Photos taken out of the library** leave LightCraft too, unless you opened them here: those stay.
  A library photo you delete in LightCraft isn't added back.
- **Edits on all your devices.** The edits, ratings, flags and colour labels of the library's
  photos reach LightCraft on your other phones and tablets linked to the same library, and theirs
  come here. Only the list of settings travels, never a new image. An edit from another device is
  one step in the photo's history ("From Pixel 8"), so Undo goes back. If both devices changed
  the same photo, the later edit wins and the other stays a step back in the history. Edits made
  offline wait on the phone and go once there is a network, even with LightCraft closed. A photo
  open in the editor takes other devices' edits once you leave it. What was drawn in place of an object
  you removed goes along (a small file for each), so it is gone on the other devices too.
- **Share › Save to Shutterkeep** in the editor. It renders the photo at your last export
  settings and sends it, encrypted, into `LightCraft/<year>/<day>` in the library. Shutterkeep
  shows it there.
- **Saving works offline.** The photo waits on the phone and goes in the background once there is
  a network, even with LightCraft closed. It leaves the phone only once the library holds it.
- **Opening photos from the library.** While Shutterkeep is unlocked, its library appears in the
  file picker LightCraft's Device tab opens. This needs no link.

- **Presets for client albums:** Shutterkeep can have every new photo of a rolling client album
  developed with one of your presets. It asks LightCraft on the same phone, which downloads the RAW,
  develops it in the background and hands the JPEG back. Your photos and their edits aren't changed.
  Other apps can't ask: only one linked to the same library is answered.
- **Presets from Lightroom** come out about as bright as in Lightroom: the sliders and curves follow
  Adobe's own results, as in LightCraft on the desktop. Photos you edited before keep about their look; tap a preset
  again to bring one to the new look.

## Linking

1. In Shutterkeep: **Settings › Library › Link an app**. Choose LightCraft and enter your passphrase.
   Shutterkeep shows a code.
2. On the same phone, tap **Open LightCraft on this phone** there. On another one, open
   **Settings › Link to Shutterkeep** in LightCraft and scan the code or paste it.
3. LightCraft names the library's accounts. Go on only if they are yours. If saves are still waiting
   for another library, it asks what to do with them.
4. LightCraft shows a number. Tap the same number in Shutterkeep.

The code alone opens nothing: LightCraft is linked only once you tap its number in Shutterkeep. It
keeps the link on the phone, encrypted with a key that can't leave the phone, and needs no passphrase
and no sign-in of its own.

## Changes Shutterkeep makes

Before each run, LightCraft reads its link again.

- **Accounts:** accounts that Shutterkeep adds or removes are followed.
- **Unlinking:** if Shutterkeep unlinks LightCraft (Settings › Library › Linked apps), saving stops and
  a notification says so. Saves that were waiting are kept until you link again or discard them.
  Library photos stay in LightCraft. The ones not downloaded can't be opened until you link again.
- **Newer Shutterkeep:** if a newer Shutterkeep changed the library, LightCraft keeps the waiting
  saves and asks you to update it.
- **Unlinking here:** Settings › Shutterkeep › Unlink only forgets the link on this phone.

## What is stored in the library

For each photo you change, each device keeps one small encrypted file in the library: its develop
settings, rating, flag and colour label as JSON, and a small picture of the edited look so other
devices can show it before downloading the original. Shutterkeep keeps these like any other file;
they don't show in My files. The format is in Shutterkeep's
`android/docs/LIGHTCRAFT_ANDROID_PLAN.md` (phase 2, step 2).

The pixels drawn in place of removed objects are kept beside it (`lcpatch.*`), encrypted like the rest, and cleared
away once no edit has needed them for 30 days.

## How it's built

LightCraft uses a copy of Shutterkeep's shared storage library: the module
`apps/lightcraft-android/android/lightcraft-cloud`.

- **Source:** githintz/storage-distributor, `android/lightcraft-cloud`. That library writes
  LightCraft's own cloud format and is tested against LightCraft's Rust code.
- **Don't edit it here.** Change it there, then copy it again with
  `android/tools/shared-library/sync.sh`. CI fails if the copy was edited.

The app's code for this is in `app/src/main/java/ai/storyteller/lightcraft/shutterkeep/`, and its
end-to-end tests are `SaveToShutterkeepTest` and `LibraryPhotosTest`.
