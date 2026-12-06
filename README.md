<h1 align="center">Pagebud</h1>
<p align="center">An offline PDF toolbox for Android — merge, organize, split and convert on your device.</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&amp;logoColor=white" alt="Android 8.0 or later, API 26">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue" alt="Apache-2.0 license"></a>
</p>
<p align="center">
  <a href="https://github.com/yrxkush/pagebud/releases/latest/download/Pagebud.apk"><img src="https://img.shields.io/badge/Download%20APK-2EA043?style=for-the-badge&amp;logo=android&amp;logoColor=white" alt="Download the latest released Pagebud APK"></a>
</p>

## Overview

Pagebud brings everyday PDF tasks into a native Android app. Choose documents with the system file picker, make your changes, and save a new file to a destination you choose.

Processing happens on your device. Only the scanner requests camera access. Gallery import works after camera denial. The app has no internet permission, accounts, advertising or analytics. Use local files for fully offline access; cloud storage providers shown in the system picker may need their own connection.

## Features

| Tool | What it does |
|---|---|
| Scan Document | Capture paper automatically or manually, or import images. Correct corners, apply filters and save the batch as PDF or the current page as JPEG. |
| Merge PDFs | Preview documents and arrange them before combining them. |
| Image to PDF | Arrange images and choose original dimensions, A3, A4 or Letter, orientation, margins and image quality. |
| Organize pages | Reorder, rotate, duplicate, delete or extract pages; insert PDFs or images; undo and redo edits. |
| Split PDFs | Choose page ranges or individual pages. Save one output as a PDF or multiple outputs together in a ZIP. |
| Compress PDFs | Check the measured savings from lossless compression before saving. |
| PDF to Image | Export selected pages as JPEG or PNG, individually or in a ZIP. |
| Protect and Unlock | Encrypt a copy with a password or save a decrypted copy with the required password. |
| Page Numbering | Add numbers to selected pages. |
| Crop PDF | Adjust visible page margins. Cropped content remains in the file and can be recovered. |
| PDF viewer | Scroll, pinch to zoom, navigate with thumbnails, use full screen and share through Android's Sharesheet. |
| Appearance | Follow the system theme or select light, dark or AMOLED black. |

### Scanning pages

Open **Scan Document** and frame all four corners. In Auto mode, hold the camera still until capture. **Batch on** keeps the camera open between pages. Move the scanned page out of view before framing the next one, or tap **Capture**. Tap **Pages** to review the batch.

Drag corners in **Crop**, or choose **Full page** to keep the entire image. **Auto** and **Color** retain coloured marks. **Original** keeps the source colours after cropping and rotation. Use **Page options** to move, retake or delete the current page. **Save** offers A4, Letter or original PDF dimensions and three quality levels. JPEG saves the selected page. Scanner exports contain newly rendered pixels and omit input EXIF location data.

## How it works

1. **Choose files.** Android's system picker grants access to selected documents, which Pagebud copies into a private local session.
2. **Make changes.** PDFBox-Android handles PDF operations. Android's PDF renderer generates previews in an isolated process. Image conversion uses Android's image decoders.
3. **Save or share.** Pagebud stages the output before opening the destination picker. Sharing grants the receiving app read access to the selected PDF.

## How it is different

Pagebud processes documents locally without an upload service or account. Structural page editing copies PDF objects instead of turning every page into an image, preserving searchable text and vector artwork in supported documents. File selection and export use Android's standard storage interface.

## Install

Requires **Android 8.0 or later (API 26)**.

1. Download **Pagebud.apk** using the button above or choose a device-specific build from [GitHub Releases](https://github.com/yrxkush/pagebud/releases). Choose ARM64 for 64-bit ARM phones and ARMv7 for 32-bit ARM phones. For a private repository, sign in with an account that has access.
2. Save any documents you still need from older or debug builds. Android installs the signed `app.pagebud` release separately from builds with a different package ID. Future releases with the same package ID and signing key can update it in place.
3. Open the APK on your device. If prompted, enable **Install unknown apps** (unknown sources) for the browser or file manager opening it.
4. Complete installation. You can turn that installation permission off afterward.

The download button follows the latest tagged GitHub Release. Builds from main can include newer features. Find the commit and its downloadable `Pagebud-debug` artifact in [GitHub Actions](https://github.com/yrxkush/pagebud/actions/workflows/debug-apk.yml).

## Build from source

Use **JDK 17** and an Android SDK with **Platform 35** and **Build Tools 35.0.0**. Open the project in Android Studio, or configure your local SDK and run from the repository root:

```sh
git clone https://github.com/yrxkush/pagebud.git
cd pagebud
./gradlew --no-daemon :app:assembleDebug
```

The universal debug APK is written to `app/build/outputs/apk/debug/app-universal-debug.apk` and includes the ARM and x86 architectures. The first build needs internet access to download dependencies.

The [debug APK workflow](.github/workflows/debug-apk.yml) also provides a `Pagebud-debug` artifact. The [release workflow](.github/workflows/release.yml) builds a debug APK when a `v*` tag is pushed and publishes it as `Pagebud.apk` on a GitHub Release.

For a signed production build, create a local, ignored `keystore.properties` at the repository root. Set `storeFile` to the path of your release keystore, then set `storeType`, `storePassword`, `keyAlias` and `keyPassword` to match the key. Keep a secure backup of the key and passwords.

```sh
bash scripts/local-build.sh
```

The script verifies the signatures and writes standalone ARM64 and ARMv7 release APKs under `builds/`. Production builds use R8 and Android resource shrinking.

## Tech stack

- **Java and native Android Views** for the interface.
- **CameraX and OpenCV** for offline capture and document detection.
- **PDFBox-Android** for PDF editing and assembly.
- **Android PdfRenderer and bitmap decoders** for previews and images.
- **Android storage picker and Sharesheet** for file access and sharing.
- **Gradle with Kotlin DSL** for builds and **GitHub Actions** for automation.

See [Dependencies](DEPENDENCIES.md) for versions and third-party licenses.

## Project structure

| Path | Purpose |
|---|---|
| `app/src/main/java/app/pagebud/` | Interface, PDF and image engines, viewer, rendering service and session storage |
| `app/src/main/res/` | Themes and drawable resources |
| `app/src/main/AndroidManifest.xml` | App components and file-opening intent filters |
| `app/src/androidTest/` | On-device checks and synthetic fixtures |
| `tests/`, `tools/checks/`, `verification/` | Host checks and verification helpers |
| `gradle/` | Gradle wrapper |
| `.github/workflows/` | Debug APK and tagged release builds |
| `licenses/` | Third-party licenses and notices |

## Known issues

- **Compression needs improvement.** Lossless compression may provide little or no reduction for an already optimized PDF.
- Use Unlock PDF before editing an encrypted file. Structural page operations reject interactive forms, signed documents and layered PDFs. Some annotations, tags and document-level metadata may be lost during page assembly.
- Imports are limited to 512 MiB per file. Large images can exceed available memory; HEIC support depends on device codecs.
- Preserved original JPEG data can include EXIF location metadata.
- Interrupted sessions lose unsaved work. An interrupted export can leave a partial destination file.

## Contributing

Issues and pull requests are welcome. Include reproduction steps, the Android version and a non-sensitive sample document when reporting a problem. Keep changes focused and explain how you verified them.

Read [TESTS.md](TESTS.md) for verification guidance, [RESEARCH.md](RESEARCH.md) for engineering context and [SECURITY.md](SECURITY.md) for security considerations. Do not include private documents, credentials or signing material in contributions.

## License

Pagebud's source is licensed under [Apache-2.0](LICENSE). Third-party components retain their respective licenses; see [DEPENDENCIES.md](DEPENDENCIES.md) and [licenses/](licenses/).
