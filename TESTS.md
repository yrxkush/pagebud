# Verification
The engine tests passed with a 48 MiB JVM heap, including a 600-page reversal, a 36 MB file, mixed page sizes, text, links, rotation, insertion, deletion, duplication, extraction, split, lossless compression, invalid input, encrypted input, overwrite rejection and cancellation. RESEARCH.md records the fixture measurements and independent readers. Split range parser tests and session isolation and cleanup tests passed.

The APKs passed Android apksigner verification, zip alignment and manifest permission checks. Remaining device coverage includes touch drag and drop, theme switching, process interruption, platform-specific photo picker behavior and additional storage providers.
The final signed release installed successfully on the API 28 emulator and Android reported a successful MainActivity launch.

## Editor layout regression

On the API 28 emulator the 1.0.0 Merge screen showed only a back arrow. The 1.0.1 release installed using an in-place update. Each of the five editors was opened from Home and captured on screen, and Back returned to Home between tools. Merge showed **Choose PDFs**, Image to PDF showed **Choose images**, and Organizer, Split and Compress each showed **Choose PDF**. The title and instructions were visible on every screen. The six on-device captures are in `output/screenshots/`.

The 1.0.1 release also completed a real Storage Access Framework round trip on Android 9. Organizer opened `Downloads/PagebudQA/Two pages.pdf` through the system DocumentsUI picker. Saving with **Save organized PDF** and confirming the system Save button created a 2,028-byte `Organized.pdf`. After pulling the result, independent Poppler tools read two 420 × 595 pt pages and extracted each page's distinct source text. The source SHA-256 remained `5d51309a9f4729b5280d5aac376c494875b91f1cd169a7f6529a877fcdbaef96` on the device.

## Editor export instrumentation on Android 9

The debug APK and its separate instrumentation APK ran on the API 28 emulator. The runner operates the app's controls and supplies picker results from a test-only content provider. The app imports and writes real files through its ContentResolver. The runner reopens each saved artifact. The test provider and instrumentation classes are confined to the test APK.

| Workflow | Observed result |
| --- | --- |
| Merge | Two documents produced three pages in the selected source order, with widths of 450, 160 and 260 pt. |
| Image to PDF | A PNG and a JPEG produced two pages with their original widths of 90 and 180 pt. Both input thumbnails were visible in the populated editor. |
| Organize | Rotated, duplicated, deleted, undid and redid edits, then inserted a PDF and a PNG. Extracted the selected page and moved a page using the position control. The final PDF contained four pages with widths of 160, 90, 260 and 450 pt and rotations of 90°, 0°, 0° and 0°. |
| Split | The review listed two PDFs. The saved ZIP contained two valid single-page PDFs with the corresponding source widths. |
| Compress | The app offered its measured saving, wrote a smaller PDF and preserved both page dimensions. |

To reproduce these checks, build and install the debug app and the Android test APK, then run `adb shell am instrument -w -e tool merge app.pagebud.debug.test/app.pagebud.EditorChecks`. The other tool arguments are `image`, `organize`, `split` and `compress`. A successful run prints PASS.

## Pagebud 1.1.0
The signed update installed over the previous build on the API 28 emulator. The release opened a two-page PDF from an independent app and accepted horizontal swipes in both directions. Share opened Android’s ChooserActivity. An independent recipient received Field notes.pdf as application/pdf with read access, denied write access, and a SHA-256 identical to the original 2,092 bytes. Captures are in output/pagebud-screenshots.

Debug instrumentation confirmed direct grip drags changed exported order for merged PDFs, images and organizer pages, including undo and redo. The merge input injector needed a retry. A separate debug viewer run timed out binding the preview service; the signed release completed the viewer and sharing checks above. Provider tests passed for safe display names, read-only access, expiry and survival after source-session cleanup.

## Offline document scanner

The scanner engine ran on arm64 emulators at the minimum Android API (26) and on API 35 with both 4 KiB and 16 KiB memory pages. Each run located all four corners within 2.5% of the image diagonal on 60 generated scenes after five warmups. The largest corner error was 2.022%. Times below are individual emulator runs.

| Android emulator | Detection p50 / p95 | Locate a 2560 × 1920 page | Enhance and encode JPEG | Export 100 pages |
| --- | --- | --- | --- | --- |
| API 26 | 1.17 / 2.71 ms | 10 ms | 24 ms | 0.87 s |
| API 35, 4 KiB | 2.29 / 10.28 ms | 46 ms | 189 ms | 3.76 s |
| API 35, 16 KiB | 2.24 / 7.09 ms | 74 ms | 216 ms | 2.48 s |

The engine check reopened the 100-page PDF and compared its embedded JPEG with the encoded scan byte for byte. On three labelled development photographs, the worst corner error per photo was 0.61% (desk), 0.27% (printed page) and 1.91% (striped fabric). These photos informed development. Accuracy on unseen photographs and performance on physical phones remain unmeasured.

On API 35, the camera-to-export check exercised shutter capture, gallery batch import, corner adjustment, rotation, filtering, page order, retake, deletion, JPEG save and multipage PDF save. It passed with both memory page sizes. Additional checks covered all four appearance modes, gallery export after camera permission denial and a stable virtual camera scene that triggered exactly one automatic capture in continuous batch mode.

For a local run, install the debug app and instrumentation APKs on the same emulator. Grant camera access for the camera workflow. Run each command separately and inspect the instrumentation output for PASS.

```sh
adb shell am instrument -w -e tool scanner-engine app.pagebud.debug.test/app.pagebud.EditorChecks
adb shell am instrument -w -e tool scanner app.pagebud.debug.test/app.pagebud.EditorChecks
python3 verification/ScannerApk.py app/build/outputs/apk/debug/app-universal-debug.apk
```

The API 26 emulator imported a gallery page and saved a readable JPEG with camera access denied. It also streamed camera preview frames. Its virtual camera provider crashed in the system JPEG thumbnail encoder at shutter time. End-to-end camera capture on Android 8.0 still needs verification on another device.

## Manual checks for the minified release

Install the signed APK for your phone's architecture. Use non-sensitive samples and reopen the outputs in another app where possible.

1. Open a PDF from Android's Files app. Check preview rendering, zoom, thumbnails, sharing and saving a copy.
2. Merge two PDFs with different page sizes and check page order and searchable text. Split a PDF into two ranges, export the ZIP and open both PDFs. Organize a PDF by inserting an image, rotating and reordering pages, then save it.
3. Compress a scanned PDF and compare the original and output visually. Convert JPEG and PNG images to PDF and check orientation.
4. Protect a PDF with a password, verify it opens with the correct password and rejects an incorrect one, then unlock a copy. Add page numbers and check the embedded font. Crop a page and export selected pages to PNG and JPEG.
5. Scan with the camera, check automatic edge detection and corner adjustment, apply a filter, then export a JPEG and a multipage PDF. Deny camera permission and check gallery import separately.
6. Repeat the scanner and PDF checks on a 32-bit ARM phone when available. For the next signed version, install it over this release and verify that your appearance settings persist.
