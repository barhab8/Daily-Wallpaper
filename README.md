# Daily Wall

Tiny Android app (Java, zero dependencies) that sets a new wallpaper every day and explains what is in the picture.

- **Nature** (default): Bing image of the day, in Bing's portrait-framed 1080x1920 version on phones.
- **Windows Spotlight**: the curated Windows lock-screen photos, portrait version on phones.
- **Mixed**: Wikimedia Commons picture of the day, photos only (no panoramas, maps or scans).
- Every picture must stay sharp at full screen: the visible crop may be enlarged at most 1.75x.
  If today's picture does not qualify, the most recent one that does is used.
- Apply to home screen, lock screen, or both. Tap the picture to see it without text.
- A background job runs every ~6 hours with network; it downloads only when the date changes.

## Get the APK

Every push that touches this folder runs the **Build Daily Wall APK** GitHub Action.
Open the run, download the `DailyWall-apk` artifact, unzip it and install `app-release.apk` on the phone
(allow "Install unknown apps" for your browser or file manager).

## Build locally

Requires JDK 17 and the Android SDK (`ANDROID_HOME` or `local.properties` with `sdk.dir`).

```bash
./gradlew assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`. It is signed with the debug key, which is fine for personal side-loading but not for Google Play.

## Notes

- Min Android 8.0 (API 26).
- Bing images are copyrighted and licensed by Microsoft for wallpaper use only; Wikimedia pictures carry free licenses shown under the picture.
- Some phones (Xiaomi, Huawei, Samsung battery savers) delay background jobs. If the wallpaper does not change daily, exclude Daily Wall from battery optimization.
