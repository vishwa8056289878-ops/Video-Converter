# FastMedia Converter

Offline Android video converter project for 64-bit ARM Android phones, including the Redmi Note 13 5G class of device. Video selection uses Android's document picker and converted files are saved to `Movies/ConvertedVideos`.

## Folder layout

This repository has exactly two top-level folders: `app/` and `.github/`. The complete Gradle Android application project is directly inside `app/`; there is no nested `app/app/` module directory. The standard Android source layout (`app/src/main/...`) is retained.

## Build with GitHub Actions

1. Upload the extracted `app/` and `.github/` folders to the repository root.
2. Push to the `main` branch, or start **Build FastMedia Converter APK** manually from the Actions tab.
3. Download `FastMediaConverter-debug-apk` or `FastMediaConverter-release-apk` from the successful workflow run.

The release variant is debug-signed for device testing. Configure a private signing key before store distribution.

## Conversion paths

- **Auto:** uses Android MediaCodec through Media3 for compatible conversions.
- **Software:** uses the bundled FFmpeg library as a compatibility path.
- **Remux Only:** copies supported streams without re-encoding.

Keep resolution and frame rate set to Original for the fastest conversion. Actual speed depends on the phone's codec support, input format, thermal state, and storage speed. The phone may not hardware-encode every codec or profile.

## Build configuration

- Android Gradle Plugin: 8.9.1
- Gradle in GitHub Actions: 8.11.1
- JDK: 17
- Compile SDK: 36; target SDK: 35; minimum SDK: 26
- ABI filter: `arm64-v8a`

The bundled FFmpeg full-GPL dependency contains GPL-licensed components. Review its license and distribution obligations before redistributing the APK.
