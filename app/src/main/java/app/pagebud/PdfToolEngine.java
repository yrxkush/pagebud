package app.pagebud;

import android.content.res.AssetManager;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.pdmodel.encryption.PDEncryption;
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font;
import com.tom_roush.pdfbox.util.Matrix;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.BitSet;

/** Operations that edit the original document tree and save a new, verified copy. */
final class PdfToolEngine {
    static final String NUMBER_FONT = "com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
    private static final long FREE_RESERVE = 24L << 20;

    private PdfToolEngine() {}

    enum Protection { NONE, PASSWORD, OPENS_EMPTY }

    static Protection protection(File source) throws IOException {
        try (PDDocument doc = PdfEngine.openToolDocument(source, "", false)) {
            return doc.isEncrypted() ? Protection.OPENS_EMPTY : Protection.NONE;
        } catch (InvalidPasswordException locked) {
            return Protection.PASSWORD;
        }
    }

    static Geometry[] geometry(File source, PdfEngine.Progress progress) throws IOException {
        try (PDDocument doc = plain(source)) {
            Geometry[] result = new Geometry[doc.getNumberOfPages()];
            int i = 0;
            for (PDPage page : doc.getPages()) {
                PdfEngine.check(progress, i, result.length);
                if (i >= result.length) throw new IOException("Damaged PDF page tree.");
                result[i++] = new Geometry(page);
            }
            if (i != result.length) throw new IOException("Damaged PDF page tree.");
            PdfEngine.check(progress, i, result.length);
            return result;
        }
    }

    static BitSet ranges(String specification, int count) {
        BitSet pages = new BitSet(count);
        for (SplitPlan group : SplitPlan.parse(specification, count))
            pages.set(group.first, group.last + 1);
        return pages;
    }

    static BitSet all(int count) {
        BitSet pages = new BitSet(count);
        pages.set(0, count);
        return pages;
    }

    /** The normalized rectangle on the upright preview, with the origin at top left. */
    static final class Bounds {
        static final Bounds FULL = new Bounds(0, 0, 1, 1);
        final float left, top, right, bottom;

        Bounds(float left, float top, float right, float bottom) {
            if (!(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left < right && top < bottom))
                throw new IllegalArgumentException("Crop margins must leave a visible page.");
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        boolean isFull() {
            return left == 0 && top == 0 && right == 1 && bottom == 1;
        }

        boolean same(Bounds other) {
            return other != null && left == other.left && top == other.top &&
                    right == other.right && bottom == other.bottom;
        }
    }

    static final class Geometry {
        final float x, y, w, h, unit;
        final int rotation;

        Geometry(PDPage page) throws IOException {
            PDRectangle box = page.getCropBox();
            x = box.getLowerLeftX();
            y = box.getLowerLeftY();
            w = box.getWidth();
            h = box.getHeight();
            unit = page.getUserUnit();
            rotation = page.getRotation();
            if (!(w > 0 && h > 0 && unit > 0) || !Float.isFinite(x) || !Float.isFinite(y) ||
                    !Float.isFinite(width()) || !Float.isFinite(height()))
                throw new IOException("The PDF contains an invalid page size.");
        }

        private boolean sideways() { return rotation == 90 || rotation == 270; }
        float width() { return (sideways() ? h : w) * unit; }
        float height() { return (sideways() ? w : h) * unit; }

        int pixels(float points, int dpi) throws IOException {
            double size = points * (double) dpi / 72;
            if (size > 32768) throw new IOException("A page is too large at this resolution. Choose a lower DPI.");
            return Math.max(1, (int) Math.round(size));
        }

        private float pdfX(float right, float down) {
            switch (rotation) {
                case 90: return x + down / unit;
                case 180: return x + w - right / unit;
                case 270: return x + w - down / unit;
                default: return x + right / unit;
            }
        }

        private float pdfY(float right, float down) {
            switch (rotation) {
                case 90: return y + right / unit;
                case 180: return y + down / unit;
                case 270: return y + h - right / unit;
                default: return y + h - down / unit;
            }
        }

        Matrix textMatrix(float left, float baseline) {
            return Matrix.getRotateInstance(Math.toRadians(rotation), pdfX(left, baseline), pdfY(left, baseline));
        }

        PDRectangle crop(Bounds b) {
            float ax = pdfX(b.left * width(), b.top * height());
            float bx = pdfX(b.right * width(), b.bottom * height());
            float ay = pdfY(b.left * width(), b.top * height());
            float by = pdfY(b.right * width(), b.bottom * height());
            return new PDRectangle(Math.min(ax, bx), Math.min(ay, by), Math.abs(bx - ax), Math.abs(by - ay));
        }

        Bounds margins(float left, float top, float right, float bottom) {
            return new Bounds(left / width(), top / height(), 1 - right / width(), 1 - bottom / height());
        }
    }

    static final class Numbers {
        final int start, placement, format, color;
        final float size, margin;

        Numbers(int start, float size, float margin, int placement, int format, int color) {
            if (start < 1 || start > 9999999 || !(size >= 1 && size <= 144) ||
                    !(margin >= 0 && margin <= 1440) || placement < 0 || placement > 5 || format < 0 || format > 2)
                throw new IllegalArgumentException("Enter a start from 1 to 9,999,999, size from 1 to 144 pt, and margin from 0 to 1,440 pt.");
            this.start = start;
            this.size = size;
            this.margin = margin;
            this.placement = placement;
            this.format = format;
            this.color = color;
        }

        String label(int ordinal, int count) {
            int number = start + ordinal;
            if (format == 1) return "Page " + number;
            if (format == 2) return number + " of " + (start + count - 1);
            return Integer.toString(number);
        }

        float left(Geometry page, float advance) {
            switch (placement % 3) {
                case 0: return margin;
                case 1: return (page.width() - advance) / 2;
                default: return page.width() - margin - advance;
            }
        }

        float baseline(Geometry page) {
            // Use the same line box for the embedded font and its Android preview.
            return placement < 3 ? margin + .905f * size : page.height() - margin - .212f * size;
        }

        boolean fits(Geometry page, float advance) {
            float left = left(page, advance);
            return left >= 0 && left + advance <= page.width() &&
                    margin + 1.117f * size <= page.height();
        }
    }

    static void validatePassword(char[] password) {
        int bytes = 0;
        for (int i = 0; i < password.length;) {
            int codePoint = Character.codePointAt(password, i);
            if (Character.isISOControl(codePoint) || (codePoint >= 0xd800 && codePoint <= 0xdfff))
                throw new IllegalArgumentException("Use valid characters without control codes in the password.");
            i += Character.charCount(codePoint);
            bytes += codePoint < 0x80 ? 1 : codePoint < 0x800 ? 2 : codePoint < 0x10000 ? 3 : 4;
        }
        if (bytes == 0 || bytes > 127) throw new IllegalArgumentException("Use a password of 1 to 127 UTF-8 bytes.");
    }

    static void protect(File source, File out, char[] password, PdfEngine.Progress progress) throws IOException {
        validatePassword(password);
        String secret = new String(password);
        if (Normalizer.normalize(secret, Normalizer.Form.NFKC).getBytes(StandardCharsets.UTF_8).length > 127)
            throw new IOException("Choose a shorter password. Some characters expand during PDF password normalization.");
        PdfEngine.destination(out, source);
        boolean complete = false;
        try {
            int count;
            try (PDDocument doc = plain(source)) {
                PdfEngine.checkEditable(doc, false);
                count = doc.getNumberOfPages();
                StandardProtectionPolicy policy = new StandardProtectionPolicy(secret, secret, new AccessPermission());
                policy.setEncryptionKeyLength(256);
                policy.setPreferAES(true);
                doc.setVersion(Math.max(1.7f, doc.getVersion()));
                try {
                    doc.protect(policy);
                    save(doc, out, progress, 0, 2);
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("This password contains characters that PDF encryption cannot use.");
                }
            }
            PdfEngine.check(progress, 1, 2);
            try (PDDocument verified = PdfEngine.openToolDocument(out, secret, true)) {
                PDEncryption encryption = verified.getEncryption();
                if (verified.getNumberOfPages() != count || !verified.isEncrypted() || encryption == null ||
                        encryption.getLength() != 256 || encryption.getRevision() != 6 ||
                        encryption.getStdCryptFilterDictionary() == null ||
                        !"AESV3".equals(encryption.getStdCryptFilterDictionary().getCryptFilterMethod().getName()))
                    throw new IOException("Could not verify AES-256 encryption.");
            }
            try (PDDocument ignored = PdfEngine.openToolDocument(out, "", true)) {
                throw new IOException("Choose a password that remains nonempty under PDF password normalization.");
            } catch (InvalidPasswordException expected) {
                PdfEngine.check(progress, 2, 2);
                complete = true;
            }
        } finally {
            if (!complete) out.delete();
        }
    }

    static void unlock(File source, File out, char[] password, PdfEngine.Progress progress) throws IOException {
        PdfEngine.destination(out, source);
        boolean complete = false;
        try {
            int count;
            try (PDDocument doc = PdfEngine.openToolDocument(source, new String(password), false)) {
                if (!doc.isEncrypted()) throw new IOException("This PDF is already unlocked.");
                if (!doc.getCurrentAccessPermission().isOwnerPermission())
                    throw new IOException("Enter the owner password to remove this PDF’s restrictions.");
                PdfEngine.checkEditable(doc, false);
                count = doc.getNumberOfPages();
                doc.setAllSecurityToBeRemoved(true);
                save(doc, out, progress, 0, 2);
            } catch (InvalidPasswordException wrong) {
                throw new IOException("Incorrect password. Check it and try again.");
            } catch (IllegalArgumentException invalidPassword) {
                throw new IOException("This password contains characters that PDF encryption cannot use.");
            }
            PdfEngine.check(progress, 1, 2);
            try (PDDocument verified = plainOutput(out, count)) {
                if (verified.getEncryption() != null) throw new IOException("Could not verify removal of encryption.");
            }
            PdfEngine.check(progress, 2, 2);
            complete = true;
        } finally {
            if (!complete) out.delete();
        }
    }

    static void number(File source, File out, BitSet pages, Numbers style, AssetManager assets,
                       PdfEngine.Progress progress) throws IOException {
        PdfEngine.destination(out, source);
        boolean complete = false;
        try {
            int count;
            try (PDDocument doc = plain(source); InputStream asset = assets.open(NUMBER_FONT)) {
                PdfEngine.checkEditable(doc, false);
                count = doc.getNumberOfPages();
                requirePages(pages, count);
                PDType0Font font = PDType0Font.load(doc, asset, true);
                int i = 0, ordinal = 0;
                int total = pages.cardinality();
                for (PDPage page : doc.getPages()) {
                    PdfEngine.check(progress, i, count + 1);
                    if (pages.get(i)) {
                        Geometry g = new Geometry(page);
                        String label = style.label(ordinal++, total);
                        float advance = font.getStringWidth(label) * style.size / 1000;
                        if (!style.fits(g, advance))
                            throw new IOException("The number does not fit on page " + (i + 1) + ". Use a smaller font or margin.");
                        try (PDPageContentStream stream = new PDPageContentStream(doc, page,
                                PDPageContentStream.AppendMode.APPEND, true, true)) {
                            stream.beginText();
                            stream.setFont(font, style.size / g.unit);
                            stream.setNonStrokingColor((style.color >> 16) & 255, (style.color >> 8) & 255, style.color & 255);
                            stream.setTextMatrix(g.textMatrix(style.left(g, advance), style.baseline(g)));
                            stream.showText(label);
                            stream.endText();
                        }
                    }
                    i++;
                }
                save(doc, out, progress, count, count + 1);
            }
            try (PDDocument verified = plainOutput(out, count)) {
                int i = 0;
                for (PDPage page : verified.getPages()) {
                    PdfEngine.check(progress, count, count + 1);
                    if (pages.get(i) && (!page.hasContents() || page.getResources() == null ||
                            !page.getResources().getFontNames().iterator().hasNext()))
                        throw new IOException("Could not verify the page numbering.");
                    i++;
                }
                if (i != count) throw new IOException("Damaged output page tree.");
            }
            PdfEngine.check(progress, count + 1, count + 1);
            complete = true;
        } finally {
            if (!complete) out.delete();
        }
    }

    static void crop(File source, File out, Bounds[] plan, PdfEngine.Progress progress) throws IOException {
        PdfEngine.destination(out, source);
        boolean complete = false;
        try {
            PDRectangle[] expected = new PDRectangle[plan.length];
            try (PDDocument doc = plain(source)) {
                PdfEngine.checkEditable(doc, false);
                if (doc.getNumberOfPages() != plan.length) throw new IOException("The crop plan does not match this PDF.");
                int i = 0;
                for (PDPage page : doc.getPages()) {
                    PdfEngine.check(progress, i, plan.length + 1);
                    Bounds crop = plan[i];
                    if (crop != null && !crop.isFull()) {
                        expected[i] = new Geometry(page).crop(crop);
                        if (!(expected[i].getWidth() > 0 && expected[i].getHeight() > 0))
                            throw new IOException("The crop is too small on page " + (i + 1) + ".");
                        page.setCropBox(expected[i]);
                    }
                    i++;
                }
                save(doc, out, progress, plan.length, plan.length + 1);
            }
            try (PDDocument verified = plainOutput(out, plan.length)) {
                int i = 0;
                for (PDPage page : verified.getPages()) {
                    PdfEngine.check(progress, plan.length, plan.length + 1);
                    if (expected[i] != null && !sameBox(expected[i], page.getCropBox()))
                        throw new IOException("Could not verify the crop on page " + (i + 1) + ".");
                    i++;
                }
                if (i != plan.length) throw new IOException("Damaged output page tree.");
            }
            PdfEngine.check(progress, plan.length + 1, plan.length + 1);
            complete = true;
        } finally {
            if (!complete) out.delete();
        }
    }

    private static boolean sameBox(PDRectangle a, PDRectangle b) {
        return Math.abs(a.getLowerLeftX() - b.getLowerLeftX()) < .01f &&
                Math.abs(a.getLowerLeftY() - b.getLowerLeftY()) < .01f &&
                Math.abs(a.getUpperRightX() - b.getUpperRightX()) < .01f &&
                Math.abs(a.getUpperRightY() - b.getUpperRightY()) < .01f;
    }

    private static void requirePages(BitSet pages, int count) throws IOException {
        if (pages.isEmpty() || pages.length() > count)
            throw new IOException("Choose pages within this document.");
    }

    private static PDDocument plain(File file) throws IOException {
        try {
            PDDocument doc = PdfEngine.openToolDocument(file, "", false);
            if (!doc.isEncrypted()) return doc;
            doc.close();
        } catch (InvalidPasswordException locked) {
            // Both password-required and empty-user-password files must use Unlock first.
        }
        throw new IOException("Open this PDF in Unlock PDF first.");
    }

    private static PDDocument plainOutput(File file, int count) throws IOException {
        PDDocument doc = PdfEngine.openToolDocument(file, "", true);
        if (!doc.isEncrypted() && doc.getNumberOfPages() == count) return doc;
        doc.close();
        throw new IOException("Could not verify the output PDF.");
    }

    private static void save(PDDocument doc, File out, PdfEngine.Progress progress, int done, int total) throws IOException {
        try (OutputStream output = checkedOutput(out, () -> PdfEngine.check(progress, done, total))) {
            doc.save(output);
        }
    }

    interface Check { void run() throws IOException; }

    static void requireSpace(File file) throws IOException {
        if (file.getAbsoluteFile().getParentFile().getUsableSpace() < FREE_RESERVE)
            throw new IOException("There is insufficient free space to prepare this output.");
    }

    static OutputStream checkedOutput(File file, Check check) throws IOException {
        requireSpace(file);
        return new BufferedOutputStream(new FileOutputStream(file), 65536) {
            private long sinceCheck;
            private void checkpoint(int bytes) throws IOException {
                check.run();
                sinceCheck += bytes;
                if (sinceCheck >= (4L << 20)) {
                    requireSpace(file);
                    sinceCheck = 0;
                }
            }
            @Override public synchronized void write(byte[] bytes, int start, int length) throws IOException {
                checkpoint(length);
                super.write(bytes, start, length);
            }
            @Override public synchronized void write(int value) throws IOException {
                if (count == 0 || count == buf.length) checkpoint(buf.length);
                super.write(value);
            }
        };
    }
}
