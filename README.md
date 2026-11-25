# Pagebud

Pagebud is a free, offline PDF toolbox for Android 8.0 and later. Pick files with Android’s system picker, arrange or edit them, and save a new document where you choose. Pagebud 1.1.0 requests zero Android permissions, including network permissions. It has no accounts, advertisements, analytics or subscriptions.

## What you can do

| Tool | Use it for |
|---|---|
| Merge PDF | Preview documents, drag their handles into order, and name the combined PDF in the save dialog. |
| Image to PDF | Arrange JPEG, PNG, WebP or device-supported HEIC images. Choose original dimensions, A3, A4 or Letter, orientation, margins and quality. Original is the default. |
| Organize pages | Select multiple pages, drag to reorder, rotate, duplicate, delete or extract. Insert pages from another PDF or an image. Undo or redo changes before saving. |
| Split PDF | Preview page ranges or individual pages. One output saves as a PDF. Multiple outputs save together as a ZIP of separate PDFs. |
| Compress PDF | See the measured saving before exporting. Lossless compression can leave an already optimized document at its original size. |
| PDF viewer | Open a PDF from the app or a file manager. Scroll, pinch to zoom, swipe horizontally at fit width, jump by thumbnail, enter full screen or share using the Android Sharesheet. |

Use the appearance control on the home screen to follow the system theme or choose light, dark or AMOLED black. A tap on a reorder handle also opens the position menu.

## How it works and how it differs

Cloud converters typically require uploading a document. Pagebud reads user-selected files into a private local session and processes them on the device. Choose a local folder for fully offline access. Sharing is explicit and grants the recipient read access to the selected PDF.

Structural page editing copies PDF objects so text remains searchable and vector artwork retains its resolution. A separate isolated Android process renders the previews. Image conversion handles orientation, preserves eligible original JPEG streams and processes other images one at a time. Saving stages the output before opening Android’s destination picker. Your source files remain available for another edit.

## Project structure and stack

| Path | Contents |
|---|---|
| app/src/main/java/app/folio | Native Java activity and Views, editor, viewer, PDF and image engines, isolated rendering service, session storage and share provider |
| app/src/main/res and AndroidManifest.xml under app/src/main | Icons, themes, components and intent filters |
| app/src/androidTest | On-device UI and provider tests with synthetic fixtures |
| tests, tools/checks and verification | Host PDF, storage, image and split checks |
| gradle/wrapper and Gradle Kotlin DSL files | Gradle 8.13, Android Gradle Plugin 8.11.1, compile and target SDK 35, minimum SDK 26 |
| .github/workflows/debug-apk.yml | Debug build and artifact upload |

PDFBox-Android handles structural editing. Android provides PdfRenderer, bitmap decoders, storage pickers and sharing. The release application ID is app.folio for compatibility with earlier Folio installs. The debug ID is app.folio.debug.

## Open and build on a Mac

1. Extract this ZIP. In VS Code, choose **File → Open Folder** and select the Pagebud folder containing settings.gradle.kts. Browsing the code requires only an editor.
2. To build, install JDK 17 and install Android SDK Platform 35, Build Tools 35.0.0 and Platform Tools using Android Studio’s SDK Manager. Android Studio can also open this same root folder directly.
3. In a terminal at the project root, set the following variables. Adjust the SDK path if SDK Manager shows a different location.

~~~sh
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
export ANDROID_HOME="$HOME/Library/Android/sdk"
bash ./gradlew :app:assembleDebug
~~~

The first build downloads Gradle and dependencies. The installed app works offline. The installable debug file is **app/build/outputs/apk/debug/app-debug.apk**. Transfer it to your phone and open it, or connect a USB-debugging device and run:

~~~sh
"$ANDROID_HOME/platform-tools/adb" install -r app/build/outputs/apk/debug/app-debug.apk
~~~

## Get a debug APK from GitHub

Once the repository is on GitHub with Actions enabled, a push or pull request starts **Build debug APK**. You can also select **Actions → Build debug APK → Run workflow** on the default branch. Open a successful run, download **Pagebud-debug** under **Artifacts**, then extract the APK. The workflow uses read-only repository access, needs no signing secrets and retains artifacts for 14 days. GitHub-hosted jobs can generate different debug keys across runs. Android requires matching keys to update an existing installation.

Release upgrades of Pagebud require the original release signing key. Keep signing material outside the repo. The Gradle configuration reads release signing settings from the process environment.

## Known issues and limits

- Encrypted PDFs cannot be edited. Structural page operations also reject interactive forms, signed documents and layered PDFs. Some advanced annotations, tags and document-level metadata can be lost during page assembly.
- Imported files are limited to 512 MiB each. Very large images may exceed a phone’s memory budget. HEIC depends on device codecs. Original JPEG streams can retain EXIF location metadata.
- Interrupted editing sessions lose unsaved work. An interrupted provider write can leave a partial destination file.
- The Android PDFBox port trails upstream Apache PDFBox. One debug emulator test timed out during renderer startup. Reopening the document retries the preview. The signed release passed the recorded swipe and sharing checks.

See [test results](TESTS.md), [engineering decisions](RESEARCH.md), [security details](SECURITY.md), [dependencies and licenses](DEPENDENCIES.md) and [GitHub About settings](.github/ABOUT.md). Pagebud’s own source is licensed under [Apache-2.0](LICENSE).
