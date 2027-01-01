# Hopdrop

Sends original photos, videos and files from one phone to another over a private Wi-Fi link. No internet needed.

## Get the APK without a computer

1. Put this project in a GitHub repository. `.github` must be at the top level.
2. Open **Actions > Build APK** and wait for the run to finish.
3. Download **Hopdrop-apk**, unzip it and install `app-release.apk`. Android asks you to allow installs from your browser.

Cloud builds reuse one test key, so a new build normally installs over the old one. If Android says the app was not installed, uninstall the old version first.

## Build in Android Studio

Open the folder, let it sync, connect a phone and press Run.

## Use it

- **Nearby phones:** both tap *Connect a nearby phone*. Touch them back to back (NFC), or pick the other one from the list (Bluetooth). Check that both show the same number, then tap *Connect* on each.
- **Two Android phones with a code:** one taps *Connect with a code*, the other taps *Scan a code*. Each phone can then browse the other's photos and videos, download any of them, or send its own. Only what each owner has allowed Hopdrop to use is visible.
- **Send only chosen files:** one phone taps *Send only what I choose*, the other taps *Scan a code*.
- **Android to iPhone:** tap *Send only what I choose*, pick files and open the *iPhone* tab. On the iPhone, scan the Wi-Fi code, then tap the button on the Android phone and scan the page code.
- **iPhone to Android:** tap *Receive from iPhone* on the Android phone, scan both codes, then choose files on the page.

## Where things are

| Folder | What it does |
|---|---|
| `core` | Transfer engine and iPhone page. Plain Kotlin with tests. |
| `nearby` | Finds the other phone by NFC or Bluetooth. |
| `net` | Creates and joins the Wi-Fi link. |
| `media` | Reads originals and saves to the gallery. |
| `ui` | Screens. |

Run the engine tests with `./gradlew testDebugUnitTest`.

## Known limits

- Android 10 or newer.
- Android downloads are verified with SHA-256. Browser transfers are not, because browsers only allow that on HTTPS pages.
- If the receiving app is closed mid-file, that file starts again. Dropped connections resume by themselves.
- The iPhone photo picker may convert files. Choosing them from the Files app avoids this.
- Before publishing on Google Play, add your own signing key, raise `targetSdk` to Play's current minimum and complete the photo access declaration.
