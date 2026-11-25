package app.folio;

import com.tom_roush.pdfbox.cos.*;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream;
import com.tom_roush.pdfbox.io.ScratchFile;
import com.tom_roush.pdfbox.multipdf.PDFCloneUtility;
import com.tom_roush.pdfbox.pdfparser.PDFParser;
import com.tom_roush.pdfbox.pdmodel.*;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.*;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.*;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import com.tom_roush.pdfbox.contentstream.operator.Operator;
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.io.*;
import java.util.*;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Structural PDF operations. All files are private staging files, never provider paths. */
public final class PdfEngine {
    private PdfEngine() {}
    private static final long MIB = 1024L * 1024;
    public static final int MAX_PAGES = 10000;
    private static final Set<String> ANNOTATIONS = new HashSet<>(Arrays.asList(
        "Link", "Text", "FreeText", "Line", "Square", "Circle", "Polygon", "PolyLine",
        "Highlight", "Underline", "Squiggly", "StrikeOut", "Stamp", "Caret", "Ink"));

    public static final class Page {
        public final File source;
        public final int index;
        public final int rotation;
        public Page(File source, int index, int rotation) {
            this.source = source;
            this.index = index;
            this.rotation = rotation;
        }
    }

    public interface Progress { void update(int done, int total) throws IOException; }

    private static void check(Progress progress, int done, int total) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cancelled");
        if (progress != null) progress.update(done, total);
    }

    private static MemoryUsageSetting scratch(File file) {
        return MemoryUsageSetting.setupMixed(2 * MIB, 768 * MIB).setTempDir(file.getAbsoluteFile().getParentFile());
    }

    private static PDDocument open(File source) throws IOException {
        if (!source.isFile() || source.length() == 0 || source.length() > 512 * MIB)
            throw new IOException("Choose a nonempty PDF smaller than 512 MiB.");
        RandomAccessBufferedFileInputStream data = new RandomAccessBufferedFileInputStream(source);
        ScratchFile work = null;
        PDDocument doc = null;
        boolean accepted = false;
        try {
            work = new ScratchFile(scratch(source));
            PDFParser parser = new PDFParser(data, "", work);
            parser.setLenient(false);
            parser.parse();
            doc = parser.getPDDocument();
            if (doc.isEncrypted()) throw new IOException("Encrypted PDFs cannot be edited.");
            if (doc.getNumberOfPages() < 1 || doc.getNumberOfPages() > MAX_PAGES)
                throw new IOException("Choose a PDF with 1 to 10,000 pages.");
            accepted = true;
            return doc;
        } catch (InvalidPasswordException e) {
            throw new IOException("Password-protected PDFs cannot be opened.", e);
        } finally {
            if (!accepted) {
                try {
                    if (doc != null) doc.close();
                    else if (work != null) work.close();
                } finally { data.close(); }
            }
        }
    }

    public static int count(File source) throws IOException {
        try (PDDocument doc = open(source)) {
            return doc.getNumberOfPages();
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("The PDF structure is damaged or too complex.", e);
        }
    }

    private static void checkEditable(PDDocument doc, boolean pages) throws IOException {
        COSDictionary catalog = doc.getDocumentCatalog().getCOSObject();
        if (catalog.containsKey("Perms") || !doc.getSignatureDictionaries().isEmpty())
            throw new IOException("Editing this signed PDF would invalidate its signature.");
        if (pages && catalog.containsKey("AcroForm"))
            throw new IOException("Export a flattened copy of this form before editing its pages.");
        if (pages && catalog.containsKey("OCProperties"))
            throw new IOException("Export a flattened copy of this layered PDF before editing its pages.");
    }

    private static void destination(File out, File source) throws IOException {
        if (source.getCanonicalFile().equals(out.getCanonicalFile()) || (out.exists() && out.length() != 0))
            throw new IOException("Choose a new output file.");
    }

    /** Holds one validated source tree across a multi-output split. */
    public static final class SplitSession implements Closeable {
        private final File file;
        private final PDDocument document;
        private final List<PDPage> originals;

        public SplitSession(File file) throws IOException {
            this.file = file;
            this.document = open(file);
            boolean ready = false;
            try {
                checkEditable(document, true);
                originals = new ArrayList<>(document.getNumberOfPages());
                for (PDPage p : document.getPages()) {
                    if (originals.size() >= MAX_PAGES) throw new IOException("Too many PDF pages.");
                    originals.add(p);
                }
                if (originals.size() != document.getNumberOfPages()) throw new IOException("Damaged page tree.");
                ready = true;
            } catch (RuntimeException | StackOverflowError e) {
                throw new IOException("The PDF page tree is damaged or too complex.", e);
            } finally {
                if (!ready) document.close();
            }
        }

        public void extract(List<Page> pages, File out, Progress progress) throws IOException {
            for (Page p : pages) {
                if (!file.equals(p.source)) throw new IOException("Page is from a different split source.");
            }
            assemble(pages, out, progress, this);
        }

        @Override public void close() throws IOException { document.close(); }
    }

    public static void assemble(List<Page> pages, File out, Progress progress) throws IOException {
        assemble(pages, out, progress, null);
    }

    private static void assemble(List<Page> pages, File out, Progress progress, SplitSession existing) throws IOException {
        if (pages.isEmpty() || pages.size() > MAX_PAGES)
            throw new IOException("Choose between 1 and 10,000 output pages.");
        Map<File,List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < pages.size(); i++) {
            Page p = pages.get(i);
            if (p.rotation % 90 != 0) throw new IOException("Rotation must be a quarter turn.");
            List<Integer> indices = groups.get(p.source);
            if (indices == null) { indices = new ArrayList<>(); groups.put(p.source, indices); }
            indices.add(i);
        }
        for (File source : groups.keySet()) destination(out, source);
        boolean success = false;
        try {
            try (PDDocument result = new PDDocument(scratch(out))) {
                List<PDPage> targets = new ArrayList<>(pages.size());
                for (int i = 0; i < pages.size(); i++) {
                    PDPage p = new PDPage();
                    result.addPage(p);
                    targets.add(p);
                }
                int done = 0;
                for (Map.Entry<File,List<Integer>> group : groups.entrySet()) {
                    check(progress, done, pages.size());
                    try (SplitSession owned = existing == null ? new SplitSession(group.getKey()) : null) {
                        SplitSession session = existing == null ? owned : existing;
                        PDDocument source = session.document;
                        List<PDPage> originals = session.originals;
                        result.setVersion(Math.max(source.getVersion(), result.getVersion()));
                        PDFCloneUtility cloner = new PDFCloneUtility(result);
                        if (groups.size() == 1) {
                            result.setDocumentInformation(new PDDocumentInformation(
                                (COSDictionary)cloner.cloneForNewDocument(source.getDocumentInformation())));
                            copyKeys(source.getDocumentCatalog().getCOSObject(), result.getDocumentCatalog().getCOSObject(),
                                cloner, "OutputIntents", "Lang", "ViewerPreferences");
                        }
                        Map<COSDictionary,PDPage> mapping = new IdentityHashMap<>();
                        for (int position : group.getValue()) {
                            int index = pages.get(position).index;
                            if (index < 0 || index >= originals.size()) throw new IOException("Page is outside the document.");
                            COSDictionary key = originals.get(index).getCOSObject();
                            if (!mapping.containsKey(key)) mapping.put(key, targets.get(position));
                        }
                        for (int position : group.getValue()) {
                            Page spec = pages.get(position);
                            copyPage(source, originals.get(spec.index), targets.get(position), spec.rotation, cloner, mapping);
                            check(progress, ++done, pages.size());
                        }
                        copyOutline(source, result, mapping);
                    }
                }
                result.save(out);
            }
            if (count(out) != pages.size()) throw new IOException("Output page count did not match.");
            check(progress, pages.size(), pages.size());
            success = true;
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("The PDF structure is damaged or too complex.", e);
        } finally {
            if (!success) out.delete();
        }
    }

    private static void copyKeys(COSDictionary from, COSDictionary to, PDFCloneUtility cloner,
                                 String... keys) throws IOException {
        for (String key : keys) {
            COSBase value = from.getDictionaryObject(key);
            if (value != null) to.setItem(key, cloner.cloneForNewDocument(value));
        }
    }

    private static void copyPage(PDDocument document, PDPage source, PDPage target, int rotation,
                                 PDFCloneUtility cloner, Map<COSDictionary,PDPage> mapping) throws IOException {
        COSDictionary from = source.getCOSObject(), to = target.getCOSObject();
        for (String key : new String[]{"MediaBox", "CropBox", "Resources"}) {
            COSBase inherited = PDPageTree.getInheritableAttribute(from, COSName.getPDFName(key));
            if (inherited != null) to.setItem(key, cloner.cloneForNewDocument(inherited));
        }
        copyKeys(from, to, cloner, "Contents", "BleedBox", "TrimBox", "ArtBox", "Group", "UserUnit");
        target.setRotation(((source.getRotation() + rotation % 360) % 360 + 360) % 360);
        COSBase raw = from.getDictionaryObject("Annots");
        if (!(raw instanceof COSArray)) return;
        COSArray annotations = (COSArray)raw, copied = new COSArray();
        for (int i = 0; i < annotations.size(); i++) {
            COSBase item = annotations.getObject(i);
            if (!(item instanceof COSDictionary)) continue;
            COSDictionary annotation = (COSDictionary)item;
            String subtype = annotation.getNameAsString("Subtype");
            if (!ANNOTATIONS.contains(subtype)) continue;
            COSDictionary clone = new COSDictionary();
            copyKeys(annotation, clone, cloner, "Type", "Subtype", "Rect", "Contents", "NM", "M", "F",
                "AP", "AS", "Border", "C", "CA", "BS", "BE", "T", "Subj", "CreationDate",
                "QuadPoints", "InkList", "Vertices", "IC", "L", "LE", "DA", "Q", "RD", "Name",
                "Open", "State", "StateModel", "H", "CL", "IT", "DS", "RC", "Sy");
            if ("Link".equals(subtype)) {
                COSBase dest = annotation.getDictionaryObject("Dest");
                COSDictionary action = annotation.getCOSDictionary(COSName.A);
                if (action != null && "GoTo".equals(action.getNameAsString("S"))) dest = action.getDictionaryObject("D");
                COSArray remapped = remapDestination(document, dest, mapping);
                if (remapped != null) clone.setItem("Dest", remapped);
                else if (action != null && "URI".equals(action.getNameAsString("S"))) {
                    String uri = action.getString("URI");
                    if (uri != null && (uri.startsWith("https://") || uri.startsWith("http://") || uri.startsWith("mailto:"))) {
                        COSDictionary safe = new COSDictionary();
                        safe.setName("S", "URI");
                        safe.setString("URI", uri);
                        clone.setItem("A", safe);
                    }
                }
            }
            clone.setItem("P", to);
            copied.add(clone);
        }
        if (copied.size() > 0) to.setItem("Annots", copied);
    }

    private static COSArray remapDestination(PDDocument document, COSBase raw,
                                              Map<COSDictionary,PDPage> mapping) throws IOException {
        if (raw == null) return null;
        PDDestination dest = PDDestination.create(raw);
        if (dest instanceof PDNamedDestination) dest = document.getDocumentCatalog().findNamedDestinationPage((PDNamedDestination)dest);
        if (!(dest instanceof PDPageDestination)) return null;
        COSArray old = ((PDPageDestination)dest).getCOSObject();
        PDPage target = mapping.get(old.getObject(0));
        if (target == null) return null;
        COSArray revised = new COSArray();
        revised.add(target);
        for (int i = 1; i < old.size(); i++) {
            COSBase scalar = old.getObject(i);
            if (scalar == null) scalar = COSNull.NULL;
            if (!(scalar instanceof COSName || scalar instanceof COSNull || scalar instanceof COSNumber)) return null;
            revised.add(scalar);
        }
        return revised;
    }

    private static void copyOutline(PDDocument src, PDDocument dst, Map<COSDictionary,PDPage> mapping) throws IOException {
        PDDocumentOutline old = src.getDocumentCatalog().getDocumentOutline();
        if (old == null) return;
        PDDocumentOutline outline = dst.getDocumentCatalog().getDocumentOutline();
        if (outline == null) { outline = new PDDocumentOutline(); dst.getDocumentCatalog().setDocumentOutline(outline); }
        copyBranch(src, old.getFirstChild(), outline, mapping, new HashSet<COSDictionary>(), 0);
    }

    private static void copyBranch(PDDocument doc, PDOutlineItem item, PDOutlineNode parent,
                                   Map<COSDictionary,PDPage> mapping, Set<COSDictionary> seen, int depth) throws IOException {
        if (depth > 64) throw new IOException("Bookmark hierarchy is too deep.");
        while (item != null) {
            if (seen.size() > 50000 || !seen.add(item.getCOSObject())) throw new IOException("Invalid bookmark hierarchy.");
            PDPage page = item.findDestinationPage(doc);
            PDPage mapped = page == null ? null : mapping.get(page.getCOSObject());
            PDOutlineNode childParent = parent;
            if (mapped != null || (page == null && item.getFirstChild() != null)) {
                PDOutlineItem child = new PDOutlineItem();
                child.setTitle(item.getTitle() == null ? "" : item.getTitle());
                if (mapped != null) child.setDestination(mapped);
                parent.addLast(child);
                childParent = child;
            }
            if (item.getFirstChild() != null) copyBranch(doc, item.getFirstChild(), childParent, mapping, seen, depth + 1);
            item = item.getNextSibling();
        }
    }

    public enum Level {
        LOW(270, 88), MEDIUM(175, 74), HIGH(120, 52);
        final int dpi, quality;
        Level(int dpi, int quality) { this.dpi = dpi; this.quality = quality; }
    }

    // Keep the PDF policy independent of the platform JPEG codec so the host tests
    // can exercise the same object rewriting and sampling with a desktop codec.
    interface JpegCodec {
        Raster decode(COSStream stream, int width, int height, int sample) throws IOException;
        boolean encode(Raster image, int quality, File output) throws IOException;
    }

    static final class Raster {
        final int width, height;
        final int[] pixels;
        Raster(int width, int height) {
            this.width = width;
            this.height = height;
            pixels = new int[width * height];
        }
    }

    private static final JpegCodec ANDROID_JPEG = new JpegCodec() {
        public Raster decode(COSStream stream, int width, int height, int sample) throws IOException {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            try (InputStream in = stream.createRawInputStream()) {
                BitmapFactory.decodeStream(in, null, options);
            }
            if (options.outWidth != width || options.outHeight != height) return null;
            options.inJustDecodeBounds = false;
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream in = stream.createRawInputStream()) {
                Bitmap bitmap = BitmapFactory.decodeStream(in, null, options);
                if (bitmap == null) return null;
                try {
                    Raster result = new Raster(bitmap.getWidth(), bitmap.getHeight());
                    bitmap.getPixels(result.pixels, 0, result.width, 0, 0, result.width, result.height);
                    return result;
                } finally { bitmap.recycle(); }
            }
        }
        public boolean encode(Raster image, int quality, File output) throws IOException {
            Bitmap bitmap = Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888);
            try (OutputStream raw = new BufferedOutputStream(new FileOutputStream(output))) {
                return bitmap.compress(Bitmap.CompressFormat.JPEG, quality, raw);
            } finally { bitmap.recycle(); }
        }
    };

    // Only ordinary opaque images with self-contained semantics are interchangeable.
    // Preserve masks, profiles, Decode arrays, metadata, tagging and alternate images.
    private static final Set<String> IMAGE_KEYS = new HashSet<>(Arrays.asList(
            "Type", "Subtype", "Width", "Height", "ColorSpace", "BitsPerComponent", "Filter", "Length"));

    private static boolean simpleImage(COSStream stream) {
        for (COSName key : stream.keySet()) if (!IMAGE_KEYS.contains(key.getName())) return false;
        String space = stream.getNameAsString("ColorSpace");
        COSBase filter = stream.getDictionaryObject("Filter");
        return "Image".equals(stream.getNameAsString("Subtype")) &&
                ("DeviceRGB".equals(space) || "DeviceGray".equals(space)) &&
                (filter == null || COSName.FLATE_DECODE.equals(filter) || COSName.DCT_DECODE.equals(filter)) &&
                stream.getInt("BitsPerComponent") == 8;
    }

    // Parse placement only on simple pages. Resource uses inside forms, tiling
    // patterns and glyph streams can have a different CTM from the page itself.
    private static Map<COSName, Double> placement(PDPage page, COSDictionary xobjects) throws IOException {
        COSDictionary resources = page.getResources().getCOSObject();
        if (resources.containsKey("Pattern")) return Collections.emptyMap();
        COSDictionary spaces = resources.getCOSDictionary(COSName.COLORSPACE);
        if (spaces != null && (spaces.containsKey("DefaultRGB") || spaces.containsKey("DefaultGray")))
            return Collections.emptyMap();
        COSDictionary states = resources.getCOSDictionary(COSName.EXT_G_STATE);
        if (states != null) for (COSName key : states.keySet()) {
            COSDictionary state = states.getCOSDictionary(key);
            if (state == null || state.getDictionaryObject("SMask") instanceof COSDictionary)
                return Collections.emptyMap();
        }
        COSDictionary fonts = resources.getCOSDictionary(COSName.FONT);
        if (fonts != null) for (COSName key : fonts.keySet()) {
            COSDictionary font = fonts.getCOSDictionary(key);
            if (font == null || "Type3".equals(font.getNameAsString("Subtype"))) return Collections.emptyMap();
        }
        for (COSName key : xobjects.keySet()) {
            COSDictionary obj = xobjects.getCOSDictionary(key);
            if (obj == null || !"Image".equals(obj.getNameAsString("Subtype"))) return Collections.emptyMap();
        }
        // Bound decoded content before tokenization (including inline-image data).
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        try (InputStream in = page.getContents()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (content.size() + n > 1024 * 1024) return Collections.emptyMap();
                content.write(buf, 0, n);
            }
        }
        PDFStreamParser parser = new PDFStreamParser(content.toByteArray());
        Map<COSName, Double> inchesPerPixel = new HashMap<>();
        ArrayDeque<double[]> stack = new ArrayDeque<>();
        double[] m = {1, 0, 0, 1};
        List<Object> operands = new ArrayList<>(6);
        Object token;
        while ((token = parser.parseNextToken()) != null) {
            if (!(token instanceof Operator)) {
                if (operands.size() < 7) operands.add(token);
                continue;
            }
            String op = ((Operator)token).getName();
            if ("q".equals(op)) {
                if (stack.size() == 128) return Collections.emptyMap();
                stack.push(m);
            } else if ("Q".equals(op)) {
                if (stack.isEmpty()) return Collections.emptyMap();
                m = stack.pop();
            } else if ("cm".equals(op)) {
                if (operands.size() != 6) return Collections.emptyMap();
                for (Object v : operands) if (!(v instanceof COSNumber)) return Collections.emptyMap();
                double a = number(operands, 0), b = number(operands, 1);
                double c = number(operands, 2), d = number(operands, 3);
                m = new double[]{m[0]*a+m[2]*b, m[1]*a+m[3]*b, m[0]*c+m[2]*d, m[1]*c+m[3]*d};
            } else if ("Do".equals(op) && operands.size() == 1 && operands.get(0) instanceof COSName) {
                COSName key = (COSName)operands.get(0);
                COSDictionary image = xobjects.getCOSDictionary(key);
                if (image != null) {
                    double pitch = page.getUserUnit()/72d * Math.max(Math.hypot(m[0],m[1])/image.getInt("Width"),
                            Math.hypot(m[2],m[3])/image.getInt("Height"));
                    if (pitch > 0 && Double.isFinite(pitch))
                        inchesPerPixel.put(key, Math.max(inchesPerPixel.getOrDefault(key, 0d), pitch));
                }
            }
            operands.clear();
        }
        return inchesPerPixel;
    }

    private static double number(List<Object> operands, int index) {
        return ((COSNumber)operands.get(index)).floatValue();
    }

    private static Raster readSamples(COSStream stream, int width, int height, int channels, int sample)
            throws IOException {
        Raster result = new Raster((width+sample-1)/sample, (height+sample-1)/sample);
        byte[] row = new byte[width*channels];
        try (InputStream raw = stream.createRawInputStream();
             DataInputStream in = new DataInputStream(stream.getFilters() == null ? raw : new InflaterInputStream(raw))) {
            int[] sums = new int[result.width * 3];
            for (int top = 0; top < height; top += sample) {
                Arrays.fill(sums, 0);
                int rows = Math.min(sample, height - top);
                for (int y = 0; y < rows; y++) {
                    in.readFully(row);
                    for (int x = 0; x < width; x++) {
                        int i = x * channels, offset = x / sample * 3, red = row[i] & 255;
                        sums[offset] += red;
                        sums[offset+1] += channels == 1 ? red : row[i+1] & 255;
                        sums[offset+2] += channels == 1 ? red : row[i+2] & 255;
                    }
                }
                for (int x = 0; x < result.width; x++) {
                    int n = Math.min(sample, width-x*sample) * rows;
                    result.pixels[top/sample * result.width+x] = 0xff000000 |
                            (sums[x*3]/n)<<16 | (sums[x*3+1]/n)<<8 | sums[x*3+2]/n;
                }
                check(null, 0, 1);
            }
            if (in.read() != -1) throw new IOException("Unexpected image sample length.");
        }
        return result;
    }

    private static Raster reduce(Raster input, int width, int height) throws IOException {
        if (width == input.width && height == input.height) return input;
        Raster result = new Raster(width, height);
        for (int y=0; y<height; y++) {
            int top=y*input.height/height, bottom=(y+1)*input.height/height;
            for (int x=0; x<width; x++) {
                int left=x*input.width/width, right=(x+1)*input.width/width;
                int r=0, g=0, b=0;
                for (int yy=top; yy<bottom; yy++) for (int xx=left; xx<right; xx++) {
                    int pixel=input.pixels[yy*input.width+xx];
                    r+=(pixel>>16)&255; g+=(pixel>>8)&255; b+=pixel&255;
                }
                int n=(bottom-top)*(right-left);
                result.pixels[y*width+x]=0xff000000 | (r/n)<<16 | (g/n)<<8 | b/n;
            }
            check(null, 0, 1);
        }
        return result;
    }

    private static boolean plainJpeg(COSStream image, int channels) throws IOException {
        // An embedded ICC profile or Adobe color transform can change the platform decoder's colors.
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(image.createRawInputStream()))) {
            if (in.readUnsignedShort() != 0xffd8) return false;
            boolean frame = false;
            for (int segments = 0; segments < 4096; segments++) {
                if (in.read() != 255) return false;
                int tag;
                do { tag = in.read(); } while (tag == 255);
                if (tag == 0xda) return frame;
                if (tag < 0 || tag == 0xd9 || tag == 0xe2 || tag == 0xee) return false;
                int remaining = in.readUnsignedShort() - 2;
                if (remaining < 0) return false;
                if (tag == 0xc0 || tag == 0xc1 || tag == 0xc2) {
                    if (remaining < 6 || in.readUnsignedByte() != 8 ||
                            in.readUnsignedShort() != image.getInt("Height") ||
                            in.readUnsignedShort() != image.getInt("Width") ||
                            in.readUnsignedByte() != channels) return false;
                    frame = true;
                    remaining -= 6;
                }
                if (in.skipBytes(remaining) != remaining) return false;
            }
        } catch (EOFException truncated) { return false; }
        return false;
    }

    /** Pack confirmed black/white pixels exactly, without thresholding gray antialiased text. */
    private static boolean packMono(Raster image, File output) throws IOException {
        byte[] row = new byte[(image.width+7)/8];
        try (OutputStream zip = new DeflaterOutputStream(new BufferedOutputStream(new FileOutputStream(output)))) {
            for (int y = 0; y < image.height; y++) {
                Arrays.fill(row, (byte)0);
                for (int x = 0; x < image.width; x++) {
                    int rgb = image.pixels[y*image.width+x] & 0xffffff;
                    if (rgb == 0xffffff) row[x/8] |= 128 >> (x%8);
                    else if (rgb != 0) return false;
                }
                zip.write(row);
                check(null,0,1);
            }
        }
        return true;
    }

    private static COSStream optimizeImage(PDDocument doc, COSStream src, double pitch, Level level,
                                           JpegCodec codec, File candidate) throws IOException {
        int w=src.getInt("Width"), h=src.getInt("Height");
        if (w<1 || h<1 || Math.max(w,h)>32768 || (long)w*h>100_000_000L || src.getLength()<4096) return src;
        boolean jpeg=COSName.DCT_DECODE.equals(src.getDictionaryObject("Filter"));
        int sample=1;
        // Reserve extra resolution for fine print until we have classified the image.
        double upper=Math.min(1, pitch * Math.max(level.dpi, Math.min(300, level.dpi*1.3)));
        while (sample<=64 && 2*sample*upper<=1) sample*=2;
        if (!jpeg && sample > 1) {
            // A small unprofiled lossless image may be a diagram. Keep its original
            // sample grid for classification, or preserve the encoded stream intact.
            if (src.getLength() < (long) w*h/12) return src;
        }
        long pixels=(long)((w+sample-1)/sample)*((h+sample-1)/sample);
        if (pixels > Math.min(6_000_000L, Runtime.getRuntime().maxMemory()/24)) return src;
        int channels="DeviceGray".equals(src.getNameAsString("ColorSpace")) ? 1 : 3;
        if (jpeg && !plainJpeg(src,channels)) return src;
        Raster image=jpeg ? codec.decode(src,w,h,sample) : readSamples(src,w,h,channels,sample);
        if (image==null) return src;
        int light=0, dark=0, points=0;
        Set<Integer> palette=new HashSet<>();
        int step=Math.max(1,image.pixels.length/8191);
        for (int i=0;i<image.pixels.length;i+=step) {
            int color=image.pixels[i], r=(color>>16)&255, g=(color>>8)&255, b=color&255;
            if (Math.min(r,Math.min(g,b))>210) light++;
            if (Math.max(r,Math.max(g,b))<105) dark++;
            if (palette.size()<=32) palette.add(color);
            points++;
        }
        boolean monochrome = palette.size() <= 2 && sample == 1 &&
                packMono(image, candidate);
        int targetW = w, targetH = h;
        if (!monochrome) {
            // Other flat-color artwork retains its original lossless representation.
            if (palette.size() <= 32) return src;
            boolean paper = light > points*.55 && dark > points*.006;
            double scale = Math.min(1, pitch * (paper ? Math.min(300,level.dpi*1.3) : level.dpi));
            if (scale > .85) scale = 1;
            if (jpeg && scale == 1 && src.getLength() < (long)w*h*.24) return src;
            targetW = Math.min(image.width, Math.max(1,(int)Math.ceil(w*scale)));
            targetH = Math.min(image.height, Math.max(1,(int)Math.ceil(h*scale)));
            Raster result = reduce(image,targetW,targetH);
            if (!codec.encode(result, Math.min(92,level.quality+(paper ? 5 : 0)),candidate)) return src;
        }
        if (candidate.length() == 0 || candidate.length()+128 >= src.getLength()*.98) return src;
        COSStream replacement=doc.getDocument().createCOSStream();
        replacement.setItem(COSName.TYPE,COSName.XOBJECT);
        replacement.setItem(COSName.SUBTYPE,COSName.IMAGE);
        replacement.setInt("Width",targetW);
        replacement.setInt("Height",targetH);
        replacement.setInt("BitsPerComponent", monochrome ? 1 : 8);
        replacement.setName("ColorSpace", monochrome ? "DeviceGray" : "DeviceRGB");
        replacement.setItem(COSName.FILTER, monochrome ? COSName.FLATE_DECODE : COSName.DCT_DECODE);
        try (InputStream in=new FileInputStream(candidate); OutputStream out=replacement.createRawOutputStream()) {
            copy(in,out,new byte[32768]);
        }
        return replacement;
    }

    private static String imageKey(COSStream image) throws IOException {
        MessageDigest hash;
        try { hash=MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        try (InputStream in=image.createRawInputStream()) {
            byte[] buffer=new byte[32768];
            int n;
            while ((n=in.read(buffer))!=-1) {
                hash.update(buffer,0,n);
                check(null,0,1);
            }
        }
        return image.getInt("Width")+":"+image.getInt("Height")+":"+image.getNameAsString("ColorSpace")+":"+
                image.getInt("BitsPerComponent")+":"+image.getNameAsString("Filter")+":"+Arrays.toString(hash.digest());
    }

    private static final class ImagePlan {
        final PDPage page;
        final COSDictionary resources, images;
        final Map<COSName,Double> uses;

        ImagePlan(PDPage page, COSDictionary resources, COSDictionary images, Map<COSName,Double> uses) {
            this.page = page;
            this.resources = resources;
            this.images = images;
            this.uses = uses;
        }
    }

    private static void optimizePages(PDDocument doc, Level level, JpegCodec codec, File temp, Progress progress)
            throws IOException {
        List<ImagePlan> plans = new ArrayList<>();
        Map<COSStream,Double> largestUse = new IdentityHashMap<>();
        int index = 0, entries = 0;
        for (PDPage page : doc.getPages()) {
            check(progress,index++,doc.getNumberOfPages());
            PDResources resources = page.getResources();
            if (resources == null) continue;
            COSDictionary images = resources.getCOSObject().getCOSDictionary(COSName.XOBJECT);
            if (images == null) continue;
            Map<COSName,Double> uses = placement(page,images);
            if (uses.isEmpty()) continue;
            entries += uses.size();
            if (entries > 100_000) return; // Keep the lossless pass for exceptionally complex files.
            plans.add(new ImagePlan(page,resources.getCOSObject(),images,uses));
            for (Map.Entry<COSName,Double> use : uses.entrySet()) {
                COSBase object = images.getDictionaryObject(use.getKey());
                if (!(object instanceof COSStream) || !simpleImage((COSStream)object)) continue;
                COSStream image = (COSStream)object;
                largestUse.put(image,Math.max(use.getValue(),largestUse.getOrDefault(image,0d)));
            }
        }

        // Encode each shared original once for its largest known placement. Install
        // substitutions only in analyzed page resources; other contexts keep their originals.
        Map<COSStream,COSStream> substitutions = new IdentityHashMap<>();
        Map<String,COSStream> unique = new HashMap<>();
        index = 0;
        for (Map.Entry<COSStream,Double> use : largestUse.entrySet()) {
            check(progress,index++,largestUse.size());
            COSStream source = use.getKey();
            COSStream best = optimizeImage(doc,source,use.getValue(),level,codec,temp);
            COSStream equivalent = unique.putIfAbsent(imageKey(best),best);
            substitutions.put(source,equivalent == null ? best : equivalent);
        }
        for (ImagePlan plan : plans) {
            COSDictionary replacements = null;
            for (COSName name : plan.uses.keySet()) {
                COSBase source = plan.images.getDictionaryObject(name);
                COSStream best = substitutions.get(source);
                if (best != null && best != source) {
                    if (replacements == null) replacements = new COSDictionary(plan.images);
                    replacements.setItem(name,best);
                }
            }
            if (replacements != null) {
                COSDictionary local = new COSDictionary(plan.resources);
                local.setItem(COSName.XOBJECT,replacements);
                plan.page.setResources(new PDResources(local));
            }
        }
    }

    public static void compress(File source, File out, Progress progress) throws IOException {
        compress(source, out, Level.MEDIUM, progress);
    }

    public static void compress(File source, File out, Level level, Progress progress) throws IOException {
        compress(source, out, level, progress, ANDROID_JPEG);
    }

    static void compress(File source, File out, Level level, Progress progress, JpegCodec codec) throws IOException {
        destination(out, source);
        boolean success = false;
        File temp = File.createTempFile("deflate-", ".tmp", out.getAbsoluteFile().getParentFile());
        try {
            List<float[]> geometry = new ArrayList<>();
            try (PDDocument doc = open(source)) {
                checkEditable(doc, false);
                for (PDPage page : doc.getPages()) geometry.add(geometry(page));
                optimizePages(doc,level,codec,temp,progress);
                List<COSObject> objects = doc.getDocument().getObjects();
                byte[] buf = new byte[32768];
                for (int i = 0; i < objects.size(); i++) {
                    check(progress, i, objects.size());
                    COSBase object = objects.get(i).getObject();
                    if (!(object instanceof COSStream)) continue;
                    COSStream stream = (COSStream)object;
                    if (stream.containsKey("Filter") || stream.containsKey("F") || stream.containsKey("DecodeParms") ||
                        stream.getLength() < 128 || "Metadata".equals(stream.getNameAsString("Type"))) continue;
                    Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
                    try (InputStream in = stream.createRawInputStream();
                         OutputStream raw = new FileOutputStream(temp);
                         OutputStream zip = new DeflaterOutputStream(raw, deflater, buf.length)) {
                        copy(in, zip, buf);
                    } finally { deflater.end(); }
                    if (temp.length() + 32 >= stream.getLength()) continue;
                    try (InputStream in = new FileInputStream(temp); OutputStream raw = stream.createRawOutputStream()) {
                        copy(in, raw, buf);
                    }
                    stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
                }
                doc.save(out);
            }
            if (out.length() >= source.length()) {
                try (InputStream in = new FileInputStream(source); OutputStream raw = new FileOutputStream(out)) {
                    copy(in, raw, new byte[32768]);
                }
            }
            try (PDDocument verified = open(out)) {
                if (verified.getNumberOfPages() != geometry.size()) throw new IOException("Page count changed.");
                int index = 0;
                for (PDPage page : verified.getPages()) {
                    if (index >= geometry.size() || !Arrays.equals(geometry.get(index++), geometry(page)))
                        throw new IOException("Could not verify the compressed page geometry.");
                }
                if (index != geometry.size()) throw new IOException("Incomplete page tree.");
            }
            check(progress, 1, 1);
            success = true;
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("The PDF structure is damaged or too complex.", e);
        } finally {
            temp.delete();
            if (!success) out.delete();
        }
    }

    private static float[] geometry(PDPage page) {
        com.tom_roush.pdfbox.pdmodel.common.PDRectangle media = page.getMediaBox(), crop = page.getCropBox();
        return new float[]{media.getLowerLeftX(),media.getLowerLeftY(),media.getUpperRightX(),media.getUpperRightY(),
                crop.getLowerLeftX(),crop.getLowerLeftY(),crop.getUpperRightX(),crop.getUpperRightY(),
                page.getRotation(),page.getUserUnit()};
    }

    private static void copy(InputStream in, OutputStream out, byte[] buf) throws IOException {
        int n;
        while ((n = in.read(buf)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cancelled");
            out.write(buf, 0, n);
        }
    }
}
