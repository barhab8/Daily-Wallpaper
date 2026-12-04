# Daily Wall

Tiny Android app (Java, zero dependencies) that sets a new wallpaper every day and explains what is in the picture.

- **A different source every day.** Bing (landscapes and wildlife), Windows Spotlight (curated photos)
  and Wikimedia Commons (photos only, no panoramas, maps or scans) take turns. The app remembers the
  last 60 pictures, so none repeats even when a source has not published a new one yet.
- **Changes at midnight.** An exact alarm at 00:00 switches to a picture downloaded earlier in the
  day, so the change is instant and needs no connection. A background job every ~6 hours catches up
  if the phone was off and prepares the next picture.
- **Keep a picture.** Tap the heart to keep the picture as your wallpaper; daily changes pause until
  you tap the heart again (or set another picture as wallpaper).
- **Not your taste?** The shuffle button at the top shows a picture from the source you choose;
  tap "Set as wallpaper" to use it.
- Every picture must stay sharp at full screen: the visible crop may be enlarged at most 1.75x.
  Phones get the portrait-framed version where the source has one.
- Apply to home screen, lock screen, or both. Tap the picture to see it without text.
- **Quiet, photo-first look (1.4).** White on black over the photo, a small date line
  ("Today · Bing"), the story in two lines (tap to read it all), and bottom sheets for the source
  and settings. Built with plain framework views, vector icons and the system font.

## Get the APK

Every push runs the **Build Daily Wall APK** GitHub Action. It builds the APK, tests it on an
Android emulator and publishes it as a release. The latest APK is always at:

https://github.com/barhab8/Daily-Wallpaper/releases/latest/download/DailyWall.apk

Open that link on the phone and install it (allow "Install unknown apps" for your browser).
New versions install as an update over the old one: every release is signed with the same key.

If the release step fails with a permissions error: repo **Settings → Actions → General →
Workflow permissions → Read and write permissions**, then re-run the workflow.

## Signing

Releases are signed with the permanent Daily Wall key, kept in two repository secrets
(Settings → Secrets and variables → Actions): `DAILYWALL_KEYSTORE` (the PKCS12 keystore, base64)
and `DAILYWALL_KEY_PASSWORD`. The build checks the result against the certificate fingerprint in
`ci/signing-cert-sha256.txt` and stops if they do not match. Keep a private backup of the key: an
APK signed with any other key cannot update an installed Daily Wall.

## Build locally

Requires JDK 17 and the Android SDK (`ANDROID_HOME` or `local.properties` with `sdk.dir`).

```bash
./gradlew assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`. Without the signing secrets it is signed with the debug key, so it cannot update a Daily Wall installed from the releases.

## Notes

- Min Android 8.0 (API 26).
- Bing images are copyrighted and licensed by Microsoft for wallpaper use only; Wikimedia pictures carry free licenses shown under the picture.
- Some phones (Xiaomi, Huawei, Samsung battery savers) delay alarms and background jobs. If the wallpaper does not change daily, exclude Daily Wall from battery optimization.
