# Save to Shutterkeep (optional)

LightCraft is a local app: your photos stay on the phone and it sends nothing anywhere, unless you
link it to **Shutterkeep**.

Shutterkeep is a separate app that keeps an encrypted photo library on your own storage accounts
(Google Drive). There's no server in between: the apps talk only to your storage accounts.

## What linking gives you

- **Share › Save to Shutterkeep** in the editor. It renders the photo at your last export
  settings and sends it, encrypted, into `LightCraft/<year>/<day>` in the library. Shutterkeep
  shows it there.
- **Saving works offline.** The photo waits on the phone and goes in the background once there is
  a network, even with LightCraft closed. It leaves the phone only once the library holds it.
- **Opening photos from the library.** While Shutterkeep is unlocked, its library appears in the
  file picker LightCraft's Device tab opens. This needs no link.

## Linking

1. In Shutterkeep: **Settings › Linked apps › Link an app**. Give it a name and enter your
   passphrase. Shutterkeep shows a QR code.
2. In LightCraft: **Menu › Shutterkeep › Link to Shutterkeep**. Scan the code or paste it. On the
   same phone, you can instead use **Send** in Shutterkeep and pick LightCraft.

**Keeping the code safe:** the code opens the library, so keep it to yourself. LightCraft keeps it
on the phone, encrypted with a key that can't leave the phone. It needs no passphrase and no
sign-in of its own.

## Changes Shutterkeep makes

Before each run, LightCraft reads its link again.

- **Accounts:** accounts that Shutterkeep adds or removes are followed.
- **Unlinking:** if Shutterkeep unlinks LightCraft (Settings › Linked apps), saving stops and
  LightCraft says so. Saves that were waiting are kept until you link again or discard them.
- **Newer Shutterkeep:** if a newer Shutterkeep changed the library, LightCraft keeps the waiting
  saves and asks you to update it.
- **Unlinking here:** Menu › Shutterkeep › Unlink only forgets the link on this phone.

## How it's built

LightCraft uses a copy of Shutterkeep's shared storage library: the module
`apps/lightcraft-android/android/lightcraft-cloud`.

- **Source:** githintz/storage-distributor, `android/lightcraft-cloud`. That library writes
  LightCraft's own cloud format and is tested against LightCraft's Rust code.
- **Don't edit it here.** Change it there, then copy it again with
  `android/tools/shared-library/sync.sh`. CI fails if the copy was edited.

The app's code for this is in `app/src/main/java/ai/storyteller/lightcraft/shutterkeep/`, and its
end-to-end test is `SaveToShutterkeepTest`.
