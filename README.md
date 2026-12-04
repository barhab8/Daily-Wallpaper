# Daily Wall

Tiny Android app (Java, zero dependencies) that sets a new wallpaper every day and explains what is in the picture.

- **Nature** source: Bing image of the day (mostly landscapes and wildlife).
- **Mixed** source: Wikimedia Commons picture of the day (nature, architecture, space, history, art).
- Apply to home screen, lock screen, or both.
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
