# Verification
The engine tests passed with a 48 MiB JVM heap, including a 600-page reversal, a 36 MB file, mixed page sizes, text, links, rotation, insertion, deletion, duplication, extraction, split, lossless compression, invalid input, encrypted input, overwrite rejection and cancellation. RESEARCH.md records the fixture measurements and independent readers. Split range parser tests and session isolation and cleanup tests passed.

The APKs passed Android apksigner verification, zip alignment and manifest permission checks. Remaining device coverage includes touch drag and drop, theme switching, process interruption, platform-specific photo picker behavior and additional storage providers.
The final signed release installed successfully on the API 28 emulator and Android reported a successful MainActivity launch.

## Editor layout regression

On the API 28 emulator the 1.0.0 Merge screen showed only a back arrow. The 1.0.1 release installed using an in-place update. Each of the five editors was opened from Home and captured on screen, and Back returned to Home between tools. Merge showed **Choose PDFs**, Image to PDF showed **Choose images**, and Organizer, Split and Compress each showed **Choose PDF**. The title and instructions were visible on every screen. The six on-device captures are in `output/screenshots/`.

The 1.0.1 release also completed a real Storage Access Framework round trip on Android 9. Organizer opened `Downloads/FolioQA/Two pages.pdf` through the system DocumentsUI picker. Saving with **Save organized PDF** and confirming the system Save button created a 2,028-byte `Organized.pdf`. After pulling the result, independent Poppler tools read two 420 × 595 pt pages and extracted each page's distinct source text. The source SHA-256 remained `5d51309a9f4729b5280d5aac376c494875b91f1cd169a7f6529a877fcdbaef96` on the device.

## Editor export instrumentation on Android 9

The debug APK and its separate instrumentation APK ran on the API 28 emulator. The runner operates the app's controls and supplies picker results from a test-only content provider. The app imports and writes real files through its ContentResolver. The runner reopens each saved artifact. The test provider and instrumentation classes are confined to the test APK.

| Workflow | Observed result |
| --- | --- |
| Merge | Two documents produced three pages in the selected source order, with widths of 450, 160 and 260 pt. |
| Image to PDF | A PNG and a JPEG produced two pages with their original widths of 90 and 180 pt. Both input thumbnails were visible in the populated editor. |
| Organize | Rotated, duplicated, deleted, undid and redid edits, then inserted a PDF and a PNG. Extracted the selected page and moved a page using the position control. The final PDF contained four pages with widths of 160, 90, 260 and 450 pt and rotations of 90°, 0°, 0° and 0°. |
| Split | The review listed two PDFs. The saved ZIP contained two valid single-page PDFs with the corresponding source widths. |
| Compress | The app offered its measured saving, wrote a smaller PDF and preserved both page dimensions. |

To reproduce these checks, build and install the debug app and the Android test APK, then run `adb shell am instrument -w -e tool merge app.folio.debug.test/app.folio.EditorChecks`. The other tool arguments are `image`, `organize`, `split` and `compress`. A successful run prints PASS.

## Pagebud 1.1.0
The signed update installed over Folio on the API 28 emulator. The release opened a two-page PDF from an independent app and accepted horizontal swipes in both directions. Share opened Android’s ChooserActivity. An independent recipient received Field notes.pdf as application/pdf with read access, denied write access, and a SHA-256 identical to the original 2,092 bytes. Captures are in output/pagebud-screenshots.

Debug instrumentation confirmed direct grip drags changed exported order for merged PDFs, images and organizer pages, including undo and redo. The merge input injector needed a retry. A separate debug viewer run timed out binding the preview service; the signed release completed the viewer and sharing checks above. Provider tests passed for safe display names, read-only access, expiry and survival after source-session cleanup.
