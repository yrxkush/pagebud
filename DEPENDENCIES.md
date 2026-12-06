# Dependency and license inventory

Pagebud source is Apache-2.0. Third-party code, fonts, data and tools retain their own licenses. The direct scanner dependencies and original PDF dependencies are listed below.

| Shipped runtime dependency | Version | License |
|---|---|---|
| androidx.camera:camera-camera2, camera-lifecycle, camera-view | 1.4.2 | Apache-2.0 |
| androidx.camera:camera-core, camera-video (transitive) | 1.4.2 | Apache-2.0. Camera core also declares the BSD libyuv license. |
| org.opencv:opencv | 4.12.0 | Apache-2.0, with bundled native component notices |
| com.tom-roush:pdfbox-android | 2.0.27.0 | Apache-2.0, with component notices below |
| org.bouncycastle:bcprov-jdk15to18 | 1.87 | Bouncy Castle permissive license (MIT-style) |
| org.bouncycastle:bcpkix-jdk15to18 | 1.87 | Bouncy Castle permissive license (MIT-style) |
| org.bouncycastle:bcutil-jdk15to18 | 1.87 | Bouncy Castle permissive license (MIT-style) |

PDFBox includes legacy PDFBox/FontBox contributions under BSD-style terms, PaDaF under Apache-2.0, Adobe Core 14 AFM files under Adobe’s AFM distribution terms, Adobe CMaps and glyph data with Adobe notices, Unicode script data with Unicode notices, and Liberation Sans 2.1.5 under SIL OFL-1.1. Android supplies PDFium (BSD-style core with third-party components), codecs, storage pickers and UI at runtime. System implementation details vary by Android release.

[PDFBox license](licenses/PDFBox-LICENSE.txt) · [PDFBox notices](licenses/PDFBox-NOTICE.txt) · [Bouncy Castle license](licenses/Bouncy-Castle.txt) · [Font license](licenses/Liberation-fonts.txt)

## Scanner runtime

The official OpenCV Android Maven AAR supplies the Java wrappers and optimized native libraries for armeabi-v7a, arm64-v8a, x86 and x86_64. Release APKs each carry one ARM ABI. The universal debug APK includes all four. Pagebud loads OpenCV locally. OpenCV uses a C++ shared runtime under the LLVM Apache-2.0 license with LLVM exceptions. CameraX brings AndroidX lifecycle, core, futures, tracing, UI compatibility libraries, Kotlin stdlib and coroutines, JetBrains annotations, AutoValue annotations and Guava ListenableFuture. Their Maven POMs or parent POMs declare Apache-2.0, with the additional BSD libyuv notice in camera-core. The transitive camera-video dependency comes from camera-view. Pagebud binds Preview, ImageAnalysis and ImageCapture. No model, OCR runtime or downloaded service is used.

The OpenCV native objects in the AAR matched the 4.12.0 Android SDK release byte-for-byte for each ABI. The SDK license directory is bundled verbatim with supplemental WebP, Carotene, KleidiCV, libyuv and LLVM notices. OpenCV uses BSD-licensed ITT notification code under its BSD/GPL dual license. **The x86 and x86_64 builds also include Intel IPP and IPP IW under the Intel Simplified Software License.** It permits redistribution of the unmodified binaries with notices and restricts modification and reverse engineering. The ARM binaries use Carotene, with Apache-2.0 KleidiCV on arm64. These native component terms are separate from Pagebud’s Apache license.

The scanner code was written for Pagebud. The reference apps informed algorithm choices. Their code, models and example photographs are excluded from the shipped application. Research revisions and source paths are in [RESEARCH.md](RESEARCH.md). The APK includes [scanner third-party notices](app/src/main/assets/scanner-notices.zip).

## Build, automation and optional verification dependencies

| Component | Version or scope | License |
|---|---|---|
| Gradle and wrapper | 8.13 | Apache-2.0 with Gradle distribution notices |
| Android Gradle Plugin | 8.11.1 | Apache-2.0. Its resolved dependencies are individually listed in the linked build inventory. |
| Android SDK Platform, Build Tools, Platform Tools, command-line tools | Platform 35, Build Tools 35.0.0 | Google Android SDK License Agreement for distributed SDK packages, plus package-specific open-source notices |
| Eclipse Temurin / OpenJDK | 17 | **GPL-2.0 with Classpath Exception**, plus bundled component notices |
| GitHub Actions checkout, setup-java, upload-artifact | v4 each | MIT for each action |
| Python runtime and standard library | Python 3, optional host verification | PSF License |
| PyMuPDF and underlying MuPDF | Optional fixture generation and independent PDF checks | **AGPL-3.0 or Artifex commercial license** |
| Poppler pdftotext | Optional host verification | **GPL**. The tested Poppler package includes GPL-2 and GPL-3 terms. |
| Bash | Shell build/test scripts | **GPL**. Version depends on the host. |
| Info-ZIP UnZip | Host test archive extraction | Info-ZIP license |

[Build plugin classpath and license for each resolved module](licenses/BUILD-CLASSPATH.md) · [Android SDK terms](https://developer.android.com/studio/terms) · [PyMuPDF license](https://pymupdf.readthedocs.io/en/latest/about.html#license) · [Poppler](https://poppler.freedesktop.org/)

## Copyleft findings

No GPL or AGPL library was identified among the PDF runtime artifacts. PyMuPDF/MuPDF and Poppler are optional host test tools. Using those tools for local verification does not by itself change the license of the independently built Android app. Redistribution of the tools or incorporating them into a product is a separate licensing decision.

The build plugin graph includes javax.activation and javax.annotation-api with CDDL/GPLv2 and Classpath Exception terms, and JNA/JNA Platform with LGPL-2.1 or Apache-2.0 options. These are build-time components. The JDK and shell are also build tools. For redistribution of a complete SDK, JDK, Gradle installation or runner image, consult that distribution’s own component notices.
