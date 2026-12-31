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
- Copying never uses the internet, and the app never talks to Yoto. The only thing it goes online for is to look for
  a new version of itself on this page.

Every copy is written as if the card were brand new. The app wipes every data page to zero, writes the "advanced
value" (`E1 10 06 00`), writes the link, then reads the whole card back to check it.

A new copy downloads its audio the first time you play it. Play it in your player on Wi-Fi before you link your
original card to a different playlist.

## Install it

1. On the phone, open the [latest release](../../releases/latest), download the `CardCopier` APK, and open it. Android
   may ask you to let your browser install apps. If an earlier version is already on the phone, it's updated in place
   and keeps your saved cards. If Android won't install it, see [If Android blocks it](#if-android-blocks-it).
2. Open Card Copier. It asks once to be allowed to install its own updates: press **Turn on updates**, turn on
   **Allow from this source**, and go back.

## Updates

Card Copier keeps itself up to date from this repository's [releases](../../releases).

- It looks for a new version when you open it, at most once an hour. The **Check for updates** button at the bottom
  looks right away. Without a connection nothing happens, and everything else works the same.
- On Android 12 or newer, a new version installs itself once you leave the app. On older phones, or to have it right
  away, press **Update now**.
- It never starts installing while a card is being used, and a card tapped during an update isn't touched.
- It only installs a download that has the size and checksum listed in the release, that Android confirms is signed
  with the same key as the installed app, and that has a higher version code.
- It sends nothing about the phone or the cards.

### If Android blocks it

Card Copier isn't registered with Google, and from 2027 on Android will start to
[block](https://developer.android.com/developer-verification/guides/faq) installs and updates of apps that aren't. The
version already on the phone keeps working, and one phone setting lets new ones in. Card Copier shows these steps when
an update is blocked:

1. Turn on the phone's developer options: in **Settings → About phone**, tap **Build number** seven times. On a Samsung
   it's under **Software information**.
2. In **Settings → System → Developer options**, turn on **Allow apps from unverified developers** and follow the
   steps. Android makes you wait 24 hours.
3. Press **Update now** in Card Copier, or open the APK again if it isn't on the phone yet. Android still warns you:
   press **Install anyway** or **Update anyway**.

The setting is for every app, so only do that for ones you trust. If the steps look different on your phone, follow
[Google's own](https://support.google.com/android/answer/17588095).

## Making a new release

1. Make the change, and run the tests: `./gradlew testDebugUnitTest`.
2. In `app/build.gradle`, raise `versionCode` by one and set a new `versionName`.
3. Add a section for the new version at the top of `CHANGELOG.md`. The app shows it as what's new, so write it for the
   people who use it.
4. Push to `main`. The [Build and release](.github/workflows/release.yml) workflow tests it, builds the APK, signs
   it, checks the signature, and publishes release `v<versionName>` with the changelog section as its notes. It also
   adds `latest.json`, which is what the app reads to find out about it. Phones pick it up the next time the app is
   opened.

If a version turns out to be bad, delete its release: phones that haven't installed it yet drop it. Android never goes
back to a lower version, so to undo it on the other phones, publish the old code again under a higher `versionCode` and
a new `versionName`.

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
