# Card Copier

An Android app for backing up your own **Yoto Make Your Own** cards. Tap the card you want to copy, then tap a
blank NFC card, and the blank becomes a copy that plays the same playlist.

It's a personal project and isn't made by or affiliated with Yoto.

## What it will and won't do

- It copies the link from your own Make Your Own cards, and nothing else.
- It refuses shop-bought cards. Those are locked, and Card Copier won't copy them.
- The card you copy from is never written, not even by accident. Card Copier reads it without any write command
  and remembers it, so it refuses to write it later too.
- It won't write over a Yoto card it didn't make, unless that card holds the same playlist and you say it's your
  copy. It saves whatever it overwrites first, so you can put it back (Check a card → Put back).
- It never sets passwords or lock bits, so it can't lock a card for good.
- It has no internet permission and never talks to Yoto or anything else.

Every copy is written as if the card were brand new. The app wipes every data page to zero, writes the "advanced
value" (`E1 10 06 00`), writes the link, then reads the whole card back to check it.

A new copy downloads its audio the first time you play it. Play it in your player on Wi-Fi before you link your
original card to a different playlist.

## Install it and keep it up to date

Updates come from this repository's [releases](../../releases). The easiest way to get them is
[Obtainium](https://github.com/ImranR98/Obtainium), a free app that installs and updates apps from GitHub releases.

1. Install Obtainium from its [releases page](https://github.com/ImranR98/Obtainium/releases) (most phones: the
   file ending `arm64-v8a-release.apk`) or from [F-Droid](https://f-droid.org/packages/dev.imranr.obtainium.fdroid/).
2. In Obtainium, go to **Add App**, paste this repository's address, and add it.
3. Install Card Copier from Obtainium. If an earlier version is already on the phone, it updates in place and
   keeps your saved cards.
4. For updates without asking: Obtainium **Settings** → turn on **Enable background silent installs** (Android 12
   or newer). The first update after installing by hand still asks once.

You can also download the APK from the latest release and open it on the phone.

## Making a new release

1. Make the change, and run the tests: `./gradlew testDebugUnitTest`.
2. In `app/build.gradle`, raise `versionCode` by one and set a new `versionName`.
3. Add a section for the new version at the top of `CHANGELOG.md`.
4. Push to `main`. The [Build and release](.github/workflows/release.yml) workflow tests it, builds the APK, signs
   it, checks the signature, and publishes release `v<versionName>` with the changelog section as its notes.

Signing uses two repository secrets: `CC_KEYSTORE_B64` (the keystore, base64-encoded) and `CC_KEY_PASS` (its
password). The keystore is never committed. Every release must be signed with the same key, or phones won't
install it over the old version. The workflow refuses to publish an APK signed with any other key. If the secrets
aren't set, it still builds and tests, but publishes nothing and shows a warning: add them, then run the workflow
again (Actions → Build and release → Run workflow).

## Building it yourself

You need JDK 17 or newer and the Android SDK (API 35). Then:

```
./gradlew testDebugUnitTest      # card logic tests
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
```

Set `CC_PREVIEW_DIR` to a folder to also render screen previews during the tests.
