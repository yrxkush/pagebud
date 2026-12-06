package app.pagebud;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.SystemClock;

import com.tom_roush.pdfbox.contentstream.operator.Operator;
import com.tom_roush.pdfbox.cos.COSNumber;
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font;
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipFile;
import java.util.zip.ZipEntry;

final class PdfToolChecks {
    private static final PdfEngine.Progress QUIET = (done, total) -> {};
    private static final char[] PASSWORD = "Synthetic pdf test 91".toCharArray();

    private PdfToolChecks() {}

    static String run(MainActivity activity) throws Exception {
        File dir = Files.createTempDirectory(activity.getCacheDir().toPath(), "pdf-tools-checks-").toFile();
        try (PreviewLoader renderer = new PreviewLoader(activity)) {
            File source = new File(dir, "rotated.pdf");
            fixture(source, 4);
            try (PDDocument doc = PDDocument.load(source)) { structure(doc); }
            byte[] original = Files.readAllBytes(source.toPath());
            long[] security = security(dir, source);
            PdfToolEngine.Geometry[] geometry = PdfToolEngine.geometry(source, QUIET);
            PdfToolEngine.Geometry scaled = new PdfToolEngine.Geometry(scaledPage());
            check(scaled.width() == 600 && scaled.pixels(scaled.width(), 150) == 1250, "UserUnit at 150 DPI");
            BitSet ranges = PdfToolEngine.ranges("4, 2–3, 2", 4);
            check(ranges.equals(BitSet.valueOf(new long[]{14})), "Deduplicated document-order ranges");
            long raster = images(dir, source, geometry, renderer, ranges);
            long numbers = numbering(activity, dir, source);
            long crop = cropping(dir, source, geometry, renderer);
            failures(dir, source, geometry, renderer);
            check(Arrays.equals(original, Files.readAllBytes(source.toPath())), "Original PDF changed");
            return String.format(Locale.ROOT, "PDF tools, AES-256 protect %d ms, unlock %d ms, " +
                    "12-page Letter 300-DPI JPG ZIP %d ms, 4-page numbering %d ms, 4-page crop %d ms",
                    security[0], security[1], raster, numbers, crop);
        } finally {
            File[] outputs = dir.listFiles();
            if (outputs != null) for (File file : outputs) file.delete();
            dir.delete();
        }
    }

    private static PDPage scaledPage() {
        PDPage page = new PDPage(new PDRectangle(200, 300));
        page.setUserUnit(2);
        page.setRotation(90);
        return page;
    }

    private static void fixture(File source, int count) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            for (int p = 0; p < count; p++) {
                boolean simple = count == 4;
                PDPage page = new PDPage(simple ? new PDRectangle(0, 0, 250, 360) : PDRectangle.LETTER);
                if (simple) page.setCropBox(new PDRectangle(20, 40, 200, 300));
                page.setRotation((p % 4) * 90);
                doc.addPage(page);
                try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                    stream.setNonStrokingColor(210, 20, 30);
                    stream.addRect(60, 90, 15, 25);
                    stream.fill();
                    stream.setNonStrokingColor(0, 0, 0);
                    stream.beginText();
                    stream.setFont(PDType1Font.HELVETICA, 12);
                    stream.newLineAtOffset(100, 180);
                    stream.showText("Original " + (p + 1));
                    stream.endText();
                }
                if (p == 0) {
                    PDAnnotationLink link = new PDAnnotationLink();
                    link.setRectangle(new PDRectangle(70, 95, 15, 15));
                    page.getAnnotations().add(link);
                    PDDocumentOutline outline = new PDDocumentOutline();
                    PDOutlineItem item = new PDOutlineItem();
                    item.setTitle("Start");
                    item.setDestination(page);
                    outline.addLast(item);
                    doc.getDocumentCatalog().setDocumentOutline(outline);
                    doc.getDocumentInformation().setTitle("PDF tool fixture");
                }
            }
            doc.save(source);
        }
    }

    private static long[] security(File dir, File source) throws Exception {
        File encrypted = new File(dir, "protected.pdf"), decrypted = new File(dir, "unlocked.pdf");
        check(PdfToolEngine.protection(source) == PdfToolEngine.Protection.NONE, "Plain detection");
        long start = SystemClock.elapsedRealtime();
        PdfToolEngine.protect(source, encrypted, PASSWORD, QUIET);
        long protect = SystemClock.elapsedRealtime() - start;
        check(PdfToolEngine.protection(encrypted) == PdfToolEngine.Protection.PASSWORD, "Encrypted detection");
        try (PDDocument ignored = PDDocument.load(encrypted)) {
            throw new AssertionError("Protected PDF accepted empty password");
        } catch (InvalidPasswordException expected) { }
        try (PDDocument doc = PDDocument.load(encrypted, new String(PASSWORD))) {
            check(doc.getEncryption().getLength() == 256 && doc.getEncryption().getRevision() == 6, "AES-256 revision");
            structure(doc);
            assertStreams(source, doc);
        }
        fails("Incorrect password", () -> PdfToolEngine.unlock(encrypted, decrypted, "bad".toCharArray(), QUIET));
        check(!decrypted.exists(), "Wrong password produced output");
        start = SystemClock.elapsedRealtime();
        PdfToolEngine.unlock(encrypted, decrypted, PASSWORD, QUIET);
        long unlock = SystemClock.elapsedRealtime() - start;
        try (PDDocument doc = PDDocument.load(decrypted)) {
            check(!doc.isEncrypted(), "Unlocked PDF encryption");
            structure(doc);
            assertStreams(source, doc);
        }

        File restricted = new File(dir, "restricted.pdf");
        try (PDDocument doc = PDDocument.load(source)) {
            AccessPermission access = new AccessPermission();
            access.setCanModify(false);
            access.setCanExtractContent(false);
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner credential", "reader credential", access);
            policy.setEncryptionKeyLength(128);
            policy.setPreferAES(true);
            doc.protect(policy);
            doc.save(restricted);
        }
        File denied = new File(dir, "denied.pdf");
        fails("owner password", () -> PdfToolEngine.unlock(restricted, denied, "reader credential".toCharArray(), QUIET));
        check(!denied.exists(), "Reader password removed restrictions");
        PdfToolEngine.unlock(restricted, denied, "owner credential".toCharArray(), QUIET);
        try (PDDocument doc = PDDocument.load(denied)) { structure(doc); }

        File opensEmpty = new File(dir, "opens-empty.pdf");
        try (PDDocument doc = PDDocument.load(source)) {
            AccessPermission access = new AccessPermission();
            access.setCanModify(false);
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner credential", "", access);
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            doc.save(opensEmpty);
        }
        check(PdfToolEngine.protection(opensEmpty) == PdfToolEngine.Protection.OPENS_EMPTY, "Empty user password detection");
        fails("owner password", () -> PdfToolEngine.unlock(opensEmpty, new File(dir, "empty-denied.pdf"), new char[0], QUIET));
        fails("Unlock PDF", () -> PdfToolEngine.geometry(opensEmpty, QUIET));
        return new long[]{protect, unlock};
    }

    private static void structure(PDDocument doc) throws IOException {
        check(doc.getNumberOfPages() == 4 && doc.getPage(1).getRotation() == 90, "Page tree or rotation changed");
        check(doc.getPage(0).getAnnotations().size() == 1, "Link annotation missing");
        check(doc.getDocumentCatalog().getDocumentOutline().getFirstChild().getTitle().equals("Start"), "Outline missing");
        check("PDF tool fixture".equals(doc.getDocumentInformation().getTitle()), "Metadata missing");
        String text = new PDFTextStripper().getText(doc);
        check(text.contains("Original 1"), "Searchable text missing in fixture copy: " + text);
    }

    private static void assertStreams(File original, PDDocument copy) throws IOException {
        try (PDDocument source = PDDocument.load(original)) {
            for (int p = 0; p < copy.getNumberOfPages(); p++) {
                try (InputStream a = source.getPage(p).getContents(); InputStream b = copy.getPage(p).getContents()) {
                    int value;
                    while ((value = a.read()) != -1) check(value == b.read(), "Page content stream changed");
                    check(b.read() == -1, "Page content stream has extra bytes");
                }
            }
        }
    }

    private static long images(File dir, File source, PdfToolEngine.Geometry[] geometry, PreviewLoader renderer,
                               BitSet ranges) throws IOException {
        File jpeg = new File(dir, "page.jpg"), png = new File(dir, "pages.zip");
        PdfImageExport.write(source, jpeg, geometry, pages(0), 200, false, 86, false, renderer, QUIET);
        try (DataInputStream in = new DataInputStream(new FileInputStream(jpeg))) {
            byte[] header = new byte[18];
            in.readFully(header);
            check(header[13] == 1 && (header[15] & 255) == 200 && (header[17] & 255) == 200, "JPEG density");
        }
        assertImage(BitmapFactory.decodeFile(jpeg.getPath()), 556, 833, 0);

        PdfImageExport.write(source, png, geometry, ranges, 150, true, 1, true, renderer, QUIET);
        try (ZipFile zip = new ZipFile(png)) {
            check(zip.size() == 3 && zip.getEntry("Page-0001.png") == null, "ZIP range selection");
            for (int p = 1; p < 4; p++) {
                boolean sideways = p % 2 == 1;
                ZipEntry entry = zip.getEntry("Page-000" + (p + 1) + ".png");
                try (InputStream image = zip.getInputStream(entry)) {
                    assertImage(BitmapFactory.decodeStream(image), sideways ? 625 : 417, sideways ? 417 : 625, p);
                }
                try (DataInputStream in = new DataInputStream(zip.getInputStream(entry))) {
                    in.readLong();
                    boolean found = false;
                    while (in.available() > 0) {
                        int size = in.readInt(), name = in.readInt();
                        if (name == 0x70485973) {
                            check(size == 9 && in.readInt() == 5906 && in.readInt() == 5906 && in.read() == 1, "PNG density");
                            found = true;
                            break;
                        }
                        for (int i = 0; i < size + 4; i++) in.readByte();
                    }
                    check(found, "PNG missing physical DPI");
                }
            }
        }

        File large = new File(dir, "letter.pdf"), archive = new File(dir, "letter.zip");
        fixture(large, 12);
        PdfToolEngine.Geometry[] letter = PdfToolEngine.geometry(large, QUIET);
        long start = SystemClock.elapsedRealtime();
        PdfImageExport.write(large, archive, letter, PdfToolEngine.all(12), 300, false, 90, true, renderer, QUIET);
        long elapsed = SystemClock.elapsedRealtime() - start;
        try (ZipFile zip = new ZipFile(archive)) {
            check(zip.size() == 12, "12-page benchmark ZIP incomplete");
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            try (InputStream image = zip.getInputStream(zip.getEntry("Page-0002.jpg"))) {
                BitmapFactory.decodeStream(image, null, options);
                check(options.outWidth == 3300 && options.outHeight == 2550, "300-DPI Letter landscape");
            }
        }
        return elapsed;
    }

    private static void assertImage(Bitmap bitmap, int width, int height, int rotation) {
        check(bitmap != null, "Unreadable raster");
        try {
            check(bitmap.getWidth() == width && bitmap.getHeight() == height, "Incorrect raster dimensions");
            // The centre of an asymmetric red mark, measured from each displayed page corner.
            float[][] positions = {{.238f, .792f}, {.208f, .238f}, {.762f, .208f}, {.792f, .762f}};
            float[] point = positions[rotation];
            int color = bitmap.getPixel((int) (width * point[0]), (int) (height * point[1]));
            check(Color.red(color) > 150 && Color.green(color) < 65 && Color.blue(color) < 90,
                    "Raster orientation or crop origin at " + (rotation * 90) + " degrees");
        } finally { bitmap.recycle(); }
    }

    private static long numbering(MainActivity activity, File dir, File source) throws IOException {
        long elapsed = 0;
        for (int place = 0; place < 6; place++) {
            final int placement = place;
            File out = new File(dir, "number-" + placement + ".pdf");
            PdfToolEngine.Numbers style = new PdfToolEngine.Numbers(9, 14, 12, placement, placement % 3, Color.BLUE);
            long start = SystemClock.elapsedRealtime();
            PdfToolEngine.number(source, out, PdfToolEngine.all(4), style, activity.getAssets(), QUIET);
            elapsed += SystemClock.elapsedRealtime() - start;
            try (PDDocument doc = PDDocument.load(out)) {
                structure(doc);
                String[][] labels = {{"9", "10", "11", "12"}, {"Page 9", "Page 10", "Page 11", "Page 12"},
                        {"9 of 12", "10 of 12", "11 of 12", "12 of 12"}};
                for (int p = 0; p < 4; p++) {
                    PDFTextStripper text = new PDFTextStripper();
                    text.setStartPage(p + 1);
                    text.setEndPage(p + 1);
                    String expected = labels[placement % 3][p];
                    check(text.getText(doc).contains(expected), "Number is not searchable: " + expected);
                    assertPlacement(doc.getPage(p), p, placement, expected);
                }
            }
        }
        File ranges = new File(dir, "number-ranges.pdf");
        PdfToolEngine.number(source, ranges, pages(1, 3), new PdfToolEngine.Numbers(20, 12, 12, 0, 1, Color.BLACK),
                activity.getAssets(), QUIET);
        try (PDDocument doc = PDDocument.load(ranges)) {
            String text = new PDFTextStripper().getText(doc);
            check(text.contains("Page 20") && text.contains("Page 21") && !text.contains("Page 22"), "Numbering range");
            PDFTextStripper first = new PDFTextStripper();
            first.setEndPage(1);
            check(!first.getText(doc).contains("Page "), "Numbering modified an unselected page");
        }
        return Math.round(elapsed / 6d);
    }

    private static void assertPlacement(PDPage page, int rotation, int placement, String label) throws IOException {
        PDFStreamParser parser = new PDFStreamParser(page);
        parser.parse();
        List<Object> tokens = parser.getTokens();
        int tm = -1;
        for (int i = 0; i < tokens.size(); i++)
            if (tokens.get(i) instanceof Operator && "Tm".equals(((Operator) tokens.get(i)).getName())) tm = i;
        check(tm >= 6, "Vector text matrix missing");
        float a = ((COSNumber) tokens.get(tm - 6)).floatValue();
        float b = ((COSNumber) tokens.get(tm - 5)).floatValue();
        near(a, (float) Math.cos(rotation * Math.PI / 2), .001f, "Text rotation cosine");
        near(b, (float) Math.sin(rotation * Math.PI / 2), .001f, "Text rotation sine");
        float x = ((COSNumber) tokens.get(tm - 2)).floatValue() - 20;
        float y = ((COSNumber) tokens.get(tm - 1)).floatValue() - 40;
        float[] left = {x, y, 200 - x, 300 - y};
        float[] down = {300 - y, x, y, 200 - x};
        float w = rotation % 2 == 0 ? 200 : 300, h = rotation % 2 == 0 ? 300 : 200;
        float advance = PDType1Font.HELVETICA.getStringWidth(label) * 14 / 1000;
        float expectedX = placement % 3 == 0 ? 12 : placement % 3 == 1 ? (w - advance) / 2 : w - 12 - advance;
        near(left[rotation], expectedX, .3f, "Visual horizontal placement");
        near(down[rotation], placement < 3 ? 24.67f : h - 14.968f, .02f, "Visual vertical placement");
    }

    private static long cropping(File dir, File source, PdfToolEngine.Geometry[] geometry, PreviewLoader renderer) throws IOException {
        PdfToolEngine.Bounds b = new PdfToolEngine.Bounds(.1f, .2f, .7f, .9f);
        PdfToolEngine.Bounds[] plan = {b, b, b, b};
        File out = new File(dir, "cropped.pdf");
        long start = SystemClock.elapsedRealtime();
        PdfToolEngine.crop(source, out, plan, QUIET);
        long elapsed = SystemClock.elapsedRealtime() - start;
        float[][] expected = {{40, 70, 160, 280}, {60, 70, 200, 250}, {80, 100, 200, 310}, {40, 130, 180, 310}};
        try (PDDocument doc = PDDocument.load(out)) {
            structure(doc);
            assertStreams(source, doc);
            for (int p = 0; p < 4; p++) {
                PDPage page = doc.getPage(p);
                PDRectangle box = page.getCropBox();
                float[] actual = {box.getLowerLeftX(), box.getLowerLeftY(), box.getUpperRightX(), box.getUpperRightY()};
                for (int c = 0; c < 4; c++) near(actual[c], expected[p][c], .01f, "Crop coordinate " + p + "/" + c);
                check(page.getMediaBox().getWidth() == 250 && page.getMediaBox().getHeight() == 360, "Crop changed MediaBox");
            }
        }
        File blank = new File(dir, "blank.pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.save(blank);
        }
        check(renderer.contentBounds(blank, 0, PdfToolEngine.geometry(blank, QUIET)[0]).isFull(), "Blank page cropped");
        for (int p = 0; p < 4; p++) {
            PdfToolEngine.Bounds auto = renderer.contentBounds(source, p, geometry[p]);
            check(!auto.isFull() && auto.left > 0 && auto.top > 0 && auto.right < 1 && auto.bottom < 1,
                    "Auto crop of rotated page " + p);
        }
        return elapsed;
    }

    private static void failures(File dir, File source, PdfToolEngine.Geometry[] geometry, PreviewLoader renderer) throws IOException {
        File partial = new File(dir, "cancelled.zip");
        fails("test cancellation", () -> PdfImageExport.write(source, partial, geometry, PdfToolEngine.all(4), 150,
                false, 90, true, renderer, (done, total) -> {
                    if (done == 1) throw new InterruptedIOException("test cancellation");
                }));
        check(!partial.exists(), "Cancelled job left a ZIP");
        File damaged = new File(dir, "damaged.pdf");
        Files.write(damaged.toPath(), "%PDF-1.7\ninvalid".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        fails("", () -> PdfToolEngine.geometry(damaged, QUIET));
        fails("new output", () -> PdfToolEngine.crop(source, source, new PdfToolEngine.Bounds[4], QUIET));
    }

    private static BitSet pages(int... indices) {
        BitSet result = new BitSet();
        for (int index : indices) result.set(index);
        return result;
    }

    interface Action { void run() throws IOException; }

    private static void fails(String message, Action action) throws IOException {
        try {
            action.run();
            throw new AssertionError("Expected error: " + message);
        } catch (IOException expected) {
            check(message.isEmpty() || (expected.getMessage() != null && expected.getMessage().contains(message)),
                    "Unexpected error: " + expected.getMessage());
        }
    }

    private static void near(float actual, float expected, float tolerance, String label) {
        check(Math.abs(actual - expected) <= tolerance, label + " expected " + expected + ", got " + actual);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
