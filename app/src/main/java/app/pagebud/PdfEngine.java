package app.pagebud;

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
import com.tom_roush.pdfbox.pdmodel.common.PDStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import com.tom_roush.pdfbox.text.TextPosition;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;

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
        final String mergeName;
        public Page(File source, int index, int rotation) {
            this(source, index, rotation, null);
        }
        Page(File source, int index, int rotation, String mergeName) {
            this.mergeName = mergeName;
            this.source = source;
            this.index = index;
            this.rotation = rotation;
        }
    }

    public interface Progress { void update(int done, int total) throws IOException; }

    static void check(Progress progress, int done, int total) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cancelled");
        if (progress != null) progress.update(done, total);
    }

    private static MemoryUsageSetting scratch(File file) {
        return MemoryUsageSetting.setupMixed(2 * MIB, 768 * MIB).setTempDir(file.getAbsoluteFile().getParentFile());
    }

    private static PDDocument open(File source) throws IOException {
        return open(source, null);
    }

    private static final class ParseFailure extends IOException {
        ParseFailure(Throwable cause) { super(cause.getMessage(), cause); }
    }

    private static PDDocument open(File source, String mergeName) throws IOException {
        PDDocument doc;
        try {
            try {
                doc = parse(source, "", false);
            } catch (ParseFailure strict) {
                if (mergeName == null) throw strict;
                try {
                    doc = parse(source, "", true);
                } catch (ParseFailure damaged) {
                    throw new IOException("This file looks damaged or incomplete — " + mergeName, damaged);
                }
            }
        } catch (InvalidPasswordException e) {
            throw new IOException("Password-protected PDFs cannot be opened.", e);
        }
        if (doc.isEncrypted()) {
            doc.close();
            throw new IOException("Encrypted PDFs cannot be edited.");
        }
        return doc;
    }

    static PDDocument openToolDocument(File source, String password, boolean output) throws IOException {
        check(null, 0, 0);
        return parse(source, password, false, output ? Long.MAX_VALUE : 512 * MIB);
    }

    private static PDDocument parse(File source, String password, boolean lenient) throws IOException {
        return parse(source, password, lenient, 512 * MIB);
    }

    private static PDDocument parse(File source, String password, boolean lenient, long maxBytes) throws IOException {
        if (!source.isFile() || source.length() == 0 || source.length() > maxBytes)
            throw new IOException("Choose a nonempty PDF smaller than 512 MiB.");
        RandomAccessBufferedFileInputStream data = new RandomAccessBufferedFileInputStream(source);
        ScratchFile work = null;
        PDDocument doc = null;
        boolean accepted = false;
        try {
            work = new ScratchFile(scratch(source));
            PDFParser parser = new PDFParser(data, password, work);
            parser.setLenient(lenient);
            try {
                parser.parse();
            } catch (InvalidPasswordException protectedFile) {
                throw protectedFile;
            } catch (IOException | RuntimeException | StackOverflowError damaged) {
                throw new ParseFailure(damaged);
            }
            doc = parser.getPDDocument();
            if (doc.getNumberOfPages() < 1 || doc.getNumberOfPages() > MAX_PAGES)
                throw new IOException("Choose a PDF with 1 to 10,000 pages.");
            accepted = true;
            return doc;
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
        return count(source, null);
    }

    static int count(File source, String mergeName) throws IOException {
        try (PDDocument doc = open(source, mergeName)) {
            return doc.getNumberOfPages();
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("The PDF structure is damaged or too complex.", e);
        }
    }

    static void checkEditable(PDDocument doc, boolean pages) throws IOException {
        COSDictionary catalog = doc.getDocumentCatalog().getCOSObject();
        if (catalog.containsKey("Perms") || !doc.getSignatureDictionaries().isEmpty())
            throw new IOException("Editing this signed PDF would invalidate its signature.");
        if (pages && catalog.containsKey("AcroForm"))
            throw new IOException("Export a flattened copy of this form before editing its pages.");
        if (pages && catalog.containsKey("OCProperties"))
            throw new IOException("Export a flattened copy of this layered PDF before editing its pages.");
    }

    static void destination(File out, File source) throws IOException {
        if (source.getCanonicalFile().equals(out.getCanonicalFile()) || (out.exists() && out.length() != 0))
            throw new IOException("Choose a new output file.");
    }

    /** Holds one validated source tree across a multi-output split. */
    public static final class SplitSession implements Closeable {
        private final File file;
        private final PDDocument document;
        private final List<PDPage> originals;

        public SplitSession(File file) throws IOException {
            this(file, null);
        }

        private SplitSession(File file, String mergeName) throws IOException {
            this.file = file;
            this.document = open(file, mergeName);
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
                    try (SplitSession owned = existing == null ? new SplitSession(group.getKey(), pages.get(group.getValue().get(0)).mergeName) : null) {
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
        LOW(150, 80), MEDIUM(110, 60), HIGH(72, 40);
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

    // Only the linear part of the CTM affects the drawn dimensions of an image.
    private static final double[] IDENTITY = {1, 0, 0, 1};

    private static double[] concat(double[] parent, double[] local) {
        return new double[]{
                parent[0]*local[0] + parent[2]*local[1], parent[1]*local[0] + parent[3]*local[1],
                parent[0]*local[2] + parent[2]*local[3], parent[1]*local[2] + parent[3]*local[3]};
    }

    private static final class Draw {
        final COSName name;
        final double[] matrix;
        Draw(COSName name, double[] matrix) { this.name = name; this.matrix = matrix; }
    }

    // Cap inline-image/parser allocations. If a placement cannot be measured,
    // abandon the placement pass before modifying any shared image resources.
    private static List<Draw> draws(InputStream contents, CompressionResult report) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = contents) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (bytes.size() + n > 2 * MIB) return null;
                bytes.write(buffer, 0, n);
            }
        }
        PDFStreamParser parser = new PDFStreamParser(bytes.toByteArray());
        List<Draw> draws = new ArrayList<>();
        ArrayDeque<double[]> stack = new ArrayDeque<>();
        double[] matrix = IDENTITY;
        List<Object> args = new ArrayList<>(7);
        Object token;
        while ((token = parser.parseNextToken()) != null) {
            if (!(token instanceof Operator)) {
                if (args.size() < 7) args.add(token);
                continue;
            }
            switch (((Operator)token).getName()) {
                case "q":
                    if (stack.size() >= 256) return null;
                    stack.push(matrix);
                    break;
                case "Q":
                    if (stack.isEmpty()) return null;
                    matrix = stack.pop();
                    break;
                case "cm":
                    if (args.size() != 6) return null;
                    double[] next = new double[4];
                    for (int i = 0; i < 4; i++) {
                        if (!(args.get(i) instanceof COSNumber)) return null;
                        next[i] = ((COSNumber)args.get(i)).floatValue();
                    }
                    matrix = concat(matrix, next);
                    break;
                case "BI":
                    report.skip("inline", 1);
                    break;
                case "Do":
                    if (args.size() != 1 || !(args.get(0) instanceof COSName) || draws.size() >= 50000)
                        return null;
                    draws.add(new Draw((COSName)args.get(0), matrix));
                    break;
            }
            args.clear();
        }
        return draws;
    }

    private static final class Placement {
        final Map<COSDictionary, Set<COSName>> references = new IdentityHashMap<>();
        double widthInches, heightInches;
        COSDictionary resources;
        boolean conflictingSpaces;
        String skipReason;

        COSStream skip(COSStream source, String reason) {
            skipReason = reason;
            return source;
        }

        void record(COSDictionary objects, COSName name, COSDictionary context, double width, double height) {
            references.computeIfAbsent(objects, unused -> new HashSet<>()).add(name);
            if (resources != null && resources.getDictionaryObject("ColorSpace") != context.getDictionaryObject("ColorSpace"))
                conflictingSpaces = true;
            resources = context;
            widthInches = Math.max(widthInches, width);
            heightInches = Math.max(heightInches, height);
        }
    }

    private static final class ImageSurvey {
        final Map<COSStream, Placement> images = new IdentityHashMap<>();
        final Set<COSStream> active = Collections.newSetFromMap(new IdentityHashMap<>());
        int visits;
        final CompressionResult report;
        ImageSurvey(CompressionResult report) { this.report = report; }

        boolean visit(List<Draw> draws, COSDictionary resources, double[] parent) throws IOException {
            if (draws == null) return false;
            COSDictionary objects = resources.getCOSDictionary(COSName.XOBJECT);
            if (objects == null) return true;
            for (Draw draw : draws) {
                check(null, 0, 1);
                if (++visits > 250000) return false;
                COSBase value = objects.getDictionaryObject(draw.name);
                if (!(value instanceof COSStream)) continue;
                COSStream stream = (COSStream)value;
                double[] m = concat(parent, draw.matrix);
                if ("Form".equals(stream.getNameAsString("Subtype"))) {
                    if (active.size() >= 48 || !active.add(stream)) return false;
                    COSArray transform = stream.getCOSArray(COSName.MATRIX);
                    if (transform != null) {
                        if (transform.size() != 6) return false;
                        double[] local = new double[4];
                        for (int i = 0; i < 4; i++) {
                            if (!(transform.getObject(i) instanceof COSNumber)) return false;
                            local[i] = ((COSNumber)transform.getObject(i)).floatValue();
                        }
                        m = concat(m, local);
                    }
                    COSDictionary local = stream.getCOSDictionary(COSName.RESOURCES);
                    if (!visit(draws(stream.createInputStream(), report), local == null ? resources : local, m)) return false;
                    active.remove(stream);
                } else if ("Image".equals(stream.getNameAsString("Subtype"))) {
                    double width = Math.hypot(m[0], m[1]), height = Math.hypot(m[2], m[3]);
                    if (width > 0 && height > 0 && Double.isFinite(width) && Double.isFinite(height))
                        images.computeIfAbsent(stream, unused -> new Placement())
                                .record(objects, draw.name, resources, width, height);
                }
            }
            return true;
        }
    }

    private static Raster readSamples(COSStream stream, int width, int height, int channels, int sample)
            throws IOException {
        Raster result = new Raster((width+sample-1)/sample, (height+sample-1)/sample);
        byte[] row = new byte[width*channels];
        try (DataInputStream in = new DataInputStream(stream.createInputStream())) {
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

    private static boolean writeBilevel(Raster raster, File temp) throws IOException {
        byte[] row = new byte[(raster.width + 7) / 8];
        try (OutputStream zip = new DeflaterOutputStream(new BufferedOutputStream(new FileOutputStream(temp)))) {
            for (int y = 0; y < raster.height; y++) {
                check(null, 0, 1);
                Arrays.fill(row, (byte)0);
                for (int x = 0; x < raster.width; x++) {
                    int rgb = raster.pixels[y*raster.width+x] & 0xffffff;
                    if (rgb == 0xffffff) row[x/8] |= 128 >> (x%8);
                    else if (rgb != 0) return false;
                }
                zip.write(row);
            }
        }
        return true;
    }

    private static COSBase singleFilter(COSStream image) {
        COSBase filter = image.getFilters();
        if (filter instanceof COSArray && ((COSArray)filter).size() == 1)
            return ((COSArray)filter).getObject(0);
        return filter;
    }

    private static boolean identityDecode(COSStream image, int channels) {
        COSBase value = image.getDictionaryObject(COSName.DECODE);
        if (value == null) return true;
        if (!(value instanceof COSArray)) return false;
        COSArray decode = (COSArray)value;
        if (decode.size() != channels * 2) return false;
        for (int i = 0; i < decode.size(); i++) {
            COSBase number = decode.getObject(i);
            if (!(number instanceof COSNumber) || ((COSNumber)number).floatValue() != i % 2) return false;
        }
        return true;
    }

    private static COSStream encodeImage(PDDocument doc, COSStream source, Placement use,
                                         Level level, JpegCodec codec, File temp) throws IOException {
        int width = source.getInt("Width"), height = source.getInt("Height");
        if (width < 1 || height < 1 || width > 32768 || height > 32768 ||
                (long)width * height < 4096) return use.skip(source, "dimensions");
        if (use.conflictingSpaces) return use.skip(source, "color space");
        if (source.getBoolean("ImageMask", false) || source.containsKey("SMask") ||
                source.containsKey("Mask") || source.containsKey("Alternates") ||
                source.getInt("SMaskInData", 0) != 0) return use.skip(source, "mask/alternate");
        if (source.containsKey("F")) return use.skip(source, "external stream");

        int targetWidth = Math.min(width, Math.max(1, (int)Math.ceil(use.widthInches * level.dpi)));
        int targetHeight = Math.min(height, Math.max(1, (int)Math.ceil(use.heightInches * level.dpi)));
        double scale = Math.max((double)targetWidth / width, (double)targetHeight / height);
        int sample = 1;
        while (sample < 128 && 2 * sample * scale <= 1) sample *= 2;
        // Decode a finer grid when it fits so the final area average retains thin strokes.
        long budget = Math.min(4_000_000L, Runtime.getRuntime().maxMemory() / 32);
        while (sample > 1) {
            int finer = sample / 2;
            if ((long)((width+finer-1)/finer) * ((height+finer-1)/finer) > budget) break;
            sample = finer;
        }
        long sampledPixels = (long)((width+sample-1)/sample) * ((height+sample-1)/sample);
        while (sampledPixels > budget && sample < 128) {
            sample *= 2;
            sampledPixels = (long)((width+sample-1)/sample) * ((height+sample-1)/sample);
        }
        if (sampledPixels > budget) return use.skip(source, "memory limit");

        COSBase filter = singleFilter(source);
        boolean jpeg = COSName.DCT_DECODE.equals(filter);
        boolean samples = filter == null || COSName.FLATE_DECODE.equals(filter) ||
                COSName.LZW_DECODE.equals(filter) || COSName.RUN_LENGTH_DECODE.equals(filter);
        // JPX can carry embedded alpha. Unsupported codecs retain their original stream.
        boolean fax = COSName.CCITTFAX_DECODE.equals(filter);
        if (!jpeg && !samples && !fax)
            return use.skip(source, filter instanceof COSName ? ((COSName)filter).getName() : "filter chain");
        String space = source.getNameAsString("ColorSpace");
        COSDictionary spaces = use.resources.getCOSDictionary(COSName.COLORSPACE);
        if (space != null && spaces != null && spaces.getDictionaryObject(space) instanceof COSName)
            space = spaces.getNameAsString(space);
        boolean gray = "DeviceGray".equals(space);
        if (spaces != null && (spaces.containsKey("DefaultRGB") || spaces.containsKey("DefaultGray")))
            return use.skip(source, "default color space");
        boolean plain = (gray || "DeviceRGB".equals(space)) && source.getInt("BitsPerComponent") == 8
                && identityDecode(source, gray ? 1 : 3);
        if (jpeg && targetWidth == width && targetHeight == height && source.getLength() <= 8192) return use.skip(source, "small JPEG");
        Raster raster;
        COSDictionary parameters = source.getCOSDictionary(COSName.DECODE_PARMS);
        if (jpeg && plain && (source.getDictionaryObject("DecodeParms") == null ||
                (parameters != null && parameters.size() == 0))) {
            raster = codec.decode(source, width, height, sample);
        } else if (samples && plain) {
            raster = readSamples(source, width, height, gray ? 1 : 3, sample);
        } else {
            // PDFBox Android may allocate at native resolution for complex sample/color conversions.
            if ((long)width * height > budget) return use.skip(source, "color decode memory");
            PDImageXObject image = new PDImageXObject(new PDStream(source), new PDResources(use.resources));
            Bitmap bitmap = image.getImage(null, sample);
            if (bitmap == null) return use.skip(source, "decode failed");
            try {
                raster = new Raster(bitmap.getWidth(), bitmap.getHeight());
                bitmap.getPixels(raster.pixels, 0, raster.width, 0, 0, raster.width, raster.height);
                if (bitmap.hasAlpha())
                    for (int pixel : raster.pixels) if ((pixel >>> 24) != 255) return use.skip(source, "alpha");
            } finally { bitmap.recycle(); }
        }
        if (raster == null) return use.skip(source, "JPEG decode");
        // A bilevel scan can be stored exactly at one bit per pixel. Do not
        // introduce JPEG ringing around black lettering when this is smaller.
        boolean bilevel = samples && plain && sample == 1 && writeBilevel(raster, temp);
        Raster result = raster;
        if (!bilevel) {
            result = reduce(raster, Math.min(targetWidth, raster.width), Math.min(targetHeight, raster.height));
            if (!codec.encode(result, level.quality, temp)) return use.skip(source, "JPEG encode");
        }
        if (temp.length() == 0 || temp.length() >= source.getLength()) return use.skip(source, "no size gain");
        COSStream replacement = doc.getDocument().createCOSStream();
        replacement.addAll(source);
        replacement.removeItem(COSName.DECODE_PARMS);
        replacement.removeItem(COSName.DECODE);
        replacement.removeItem(COSName.getPDFName("DL"));
        replacement.setName("ColorSpace", bilevel ? "DeviceGray" : "DeviceRGB");
        replacement.setInt("BitsPerComponent", bilevel ? 1 : 8);
        replacement.setInt("Width", result.width);
        replacement.setInt("Height", result.height);
        replacement.setItem(COSName.FILTER, bilevel ? COSName.FLATE_DECODE : COSName.DCT_DECODE);
        try (InputStream input = new FileInputStream(temp); OutputStream output = replacement.createRawOutputStream()) {
            copy(input, output, new byte[32768]);
        }
        return replacement;
    }

    // Include the dictionary in the identity so equal bytes with different masks,
    // color spaces, decode parameters or tagging retain their separate meanings.
    private static List<Object> imageKey(COSStream stream, byte[] buffer) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        try (InputStream in = stream.createRawInputStream()) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                check(null, 0, 1);
                digest.update(buffer, 0, n);
            }
        }
        Map<COSName,COSBase> dictionary = new HashMap<>();
        for (COSName key : stream.keySet())
            if (!COSName.LENGTH.equals(key)) dictionary.put(key, stream.getItem(key));
        return Arrays.asList(dictionary, Arrays.toString(digest.digest()));
    }

    // Localize a pruned page dictionary. Another page can inherit the same
    // resources and paint different names. Indirect painting contexts may also
    // resolve names through the page, so leave those dictionaries intact.
    private static void prunePage(PDPage page, COSDictionary resources, List<Draw> draws) {
        COSDictionary objects = resources.getCOSDictionary(COSName.XOBJECT);
        if (objects == null || page.getCOSObject().containsKey("Annots") || resources.containsKey("Pattern")
                || resources.containsKey("ExtGState")) return;
        COSDictionary fonts = resources.getCOSDictionary(COSName.FONT);
        if (fonts != null) for (COSName name : fonts.keySet()) {
            COSDictionary font = fonts.getCOSDictionary(name);
            if (font == null || "Type3".equals(font.getNameAsString("Subtype"))) return;
        }
        Set<COSName> used = new HashSet<>();
        for (Draw draw : draws) {
            COSDictionary object = objects.getCOSDictionary(draw.name);
            if (object == null || !"Image".equals(object.getNameAsString("Subtype"))) return;
            used.add(draw.name);
        }
        if (objects.size() == used.size()) return;
        COSDictionary kept = new COSDictionary();
        for (COSName name : used) kept.setItem(name, objects.getItem(name));
        COSDictionary local = new COSDictionary(resources);
        local.setItem(COSName.XOBJECT, kept);
        page.setResources(new PDResources(local));
    }

    private static void compressImages(PDDocument doc, Level level, JpegCodec codec, File temp,
                                       Progress progress, CompressionResult report) throws IOException {
        ImageSurvey survey = new ImageSurvey(report);
        int pageNumber = 0;
        for (PDPage page : doc.getPages()) {
            check(progress, pageNumber++, doc.getNumberOfPages());
            PDResources resources = page.getResources();
            double unit = page.getUserUnit() / 72d;
            List<Draw> placements = draws(page.getContents(), report);
            if (placements == null) {
                report.partial = true;
                break;
            }
            if (resources == null) continue;
            prunePage(page, resources.getCOSObject(), placements);
            if (!survey.visit(placements, page.getResources().getCOSObject(), new double[]{unit, 0, 0, unit})) {
                report.partial = true;
                break;
            }
        }
        if (report.partial) {
            report.skip("survey limit", survey.images.size());
            return;
        }
        // Equal streams must have equal encoded lengths. Most scans have a distinct
        // length on each page, so only read and hash bytes when lengths collide.
        Map<Long,COSStream> firstByLength = new HashMap<>();
        Set<Long> indexedLengths = new HashSet<>();
        Map<List<Object>,COSStream> unique = new HashMap<>();
        byte[] buffer = new byte[32768];
        int done = 0;
        for (Map.Entry<COSStream,Placement> entry : survey.images.entrySet()) {
            check(progress, done++, survey.images.size());
            COSStream original = entry.getKey();
            Placement use = entry.getValue();
            COSStream best;
            try {
                best = encodeImage(doc, original, use, level, codec, temp);
            } catch (InterruptedIOException cancelled) {
                throw cancelled;
            } catch (IOException | RuntimeException unsupported) {
                best = use.skip(original, "codec error");
            }
            long length = best.getLength();
            COSStream first = firstByLength.putIfAbsent(length, best);
            if (first != null) {
                if (indexedLengths.add(length)) unique.put(imageKey(first, buffer), first);
                COSStream duplicate = unique.putIfAbsent(imageKey(best, buffer), best);
                if (duplicate != null) best = duplicate;
            }
            if (best == original) {
                report.skip(use.skipReason, 1);
                continue;
            }
            report.replaced++;
            for (Map.Entry<COSDictionary,Set<COSName>> names : use.references.entrySet())
                for (COSName name : names.getValue()) names.getKey().setItem(name, best);
        }
    }

    private static void compressStreams(PDDocument doc, File temp, Progress progress) throws IOException {
        byte[] buffer = new byte[32768];
        List<COSObject> objects = doc.getDocument().getObjects();
        int done = 0;
        for (COSObject object : objects) {
            check(progress, done++, objects.size());
            if (!(object.getObject() instanceof COSStream)) continue;
            COSStream stream = (COSStream)object.getObject();
            if (stream.getFilters() != null || stream.containsKey("F") || stream.containsKey("DecodeParms")
                    || stream.getLength() < 64 || "Metadata".equals(stream.getNameAsString("Type"))) continue;
            Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
            try (InputStream in = stream.createRawInputStream();
                 OutputStream raw = new FileOutputStream(temp);
                 OutputStream zip = new DeflaterOutputStream(raw, deflater, buffer.length)) {
                copy(in, zip, buffer);
            } finally { deflater.end(); }
            if (temp.length() + 24 >= stream.getLength()) continue;
            try (InputStream in = new FileInputStream(temp); OutputStream out = stream.createRawOutputStream()) {
                copy(in, out, buffer);
            }
            stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
        }
    }

    public static void compress(File source, File out, Progress progress) throws IOException {
        compress(source, out, Level.MEDIUM, progress, ANDROID_JPEG);
    }

    public static void compress(File source, File out, Level level, Progress progress) throws IOException {
        compress(source, out, level, progress, ANDROID_JPEG);
    }

    static void compress(File source, File out, Level level, Progress progress, JpegCodec codec) throws IOException {
        writeCandidate(source, out, level, progress, codec, null);
        // File-producing callers expect a valid PDF even when the original wins.
        if (out.length() >= source.length()) {
            try (InputStream in = new FileInputStream(source); OutputStream copy = new FileOutputStream(out)) {
                copy(in, copy, new byte[32768]);
            } catch (IOException failure) {
                out.delete();
                throw failure;
            }
        }
    }

    interface PageJpeg {
        void render(File source, int first, int quality, PageImage[] images) throws IOException;
    }

    static final class PageImage {
        final float w, h;
        final int width, height;
        final File jpeg;

        PageImage(float[] box, Level level, File jpeg) throws IOException {
            float cropWidth = (box[6] - box[4]) * box[9], cropHeight = (box[7] - box[5]) * box[9];
            boolean rotated = (int)box[8] % 180 != 0;
            w = rotated ? cropHeight : cropWidth;
            h = rotated ? cropWidth : cropHeight;
            width = (int)Math.ceil(w * level.dpi / 72d);
            height = (int)Math.ceil(h * level.dpi / 72d);
            if (width <= 0 || height <= 0) throw new IOException("Invalid page dimensions.");
            this.jpeg = jpeg;
        }
    }

    static final class CompressionResult {
        final File output;
        int replaced, skipped, textPages = -1;
        boolean partial;
        String fallback = "";
        final Map<String,Integer> reasons = new TreeMap<>();
        CompressionResult(File output) { this.output = output; }
        void skip(String reason, int count) {
            if (count == 0) return;
            skipped += count;
            reasons.merge(reason, count, Integer::sum);
        }
        String diagnostics() {
            List<String> keys = new ArrayList<>(reasons.keySet());
            keys.sort((a,b) -> Integer.compare(reasons.get(b), reasons.get(a)));
            List<String> top = new ArrayList<>();
            for (String key : keys.subList(0, Math.min(2, keys.size()))) top.add(key + " " + reasons.get(key));
            return "Images found " + (replaced + skipped) + (partial ? "+ (partial survey)" : "")
                    + " · replaced " + replaced + " · skipped " + skipped
                    + (top.isEmpty() ? "" : " (" + String.join(", ", top) + ")")
                    + " · text pages " + (textPages < 0 ? "unknown" : textPages) + fallback;
        }
    }

    static CompressionResult writeCandidate(File source, File out, Level level, Progress progress, PageJpeg render)
            throws IOException {
        return writeCandidate(source, out, level, progress, ANDROID_JPEG, render);
    }

    private static CompressionResult writeCandidate(File source, File out, Level level, Progress progress,
                                                     JpegCodec codec, PageJpeg render) throws IOException {
        CompressionResult report = new CompressionResult(out);
        destination(out, source);
        File temp = File.createTempFile("compress-", ".tmp", out.getAbsoluteFile().getParentFile());
        boolean complete = false;
        try {
            List<float[]> pages = new ArrayList<>();
            try (PDDocument doc = open(source)) {
                checkEditable(doc, false);
                for (PDPage page : doc.getPages()) pages.add(geometry(page));
                if (render != null) {
                    try {
                        report.textPages = textPages(doc, progress);
                    } catch (InterruptedIOException cancelled) {
                        throw cancelled;
                    } catch (IOException | RuntimeException unreadableText) {
                        report.textPages = -1;
                    }
                }
                compressImages(doc, level, codec, temp, progress, report);
                compressStreams(doc, temp, progress);
                // A full save walks reachable objects from the trailer. This version
                // of PDFBox Android has no object-stream packing option.
                doc.save(out);
            }
            // A larger candidate is discarded. Only a deliverable needs reopening.
            if (out.length() < source.length()) try (PDDocument verified = open(out)) {
                int index = 0;
                for (PDPage page : verified.getPages()) {
                    if (index >= pages.size() || !Arrays.equals(pages.get(index++), geometry(page)))
                        throw new IOException("Compressed page geometry changed.");
                }
                if (index != pages.size()) throw new IOException("Compressed page count changed.");
            }
            if (render != null && report.textPages == 0 && out.length() * 10 > source.length() * 9)
                tryPageImages(source, out, pages, level, render, temp, progress, report);
            check(progress, 1, 1);
            complete = true;
            return report;
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("The PDF structure is damaged or too complex.", e);
        } finally {
            temp.delete();
            if (!complete) out.delete();
        }
    }

    private static int textPages(PDDocument doc, Progress progress) throws IOException {
        class Counter extends PDFTextStripper {
            int count;
            boolean text;
            Counter() throws IOException { super(); }
            @Override public void processPage(PDPage page) throws IOException {
                check(progress, getCurrentPageNo(), doc.getNumberOfPages());
                text = false;
                super.processPage(page);
                if (text) count++;
            }
            @Override protected void processTextPosition(TextPosition position) {
                String value = position.getUnicode();
                if (!text && value != null && !value.trim().isEmpty()) text = true;
            }
            @Override protected void operatorException(Operator op, List<COSBase> args, IOException error)
                    throws IOException { throw error; }
        }
        Counter counter = new Counter();
        counter.writeText(doc, new StringWriter());
        return counter.count;
    }

    private static void tryPageImages(File source, File normal, List<float[]> pages, Level level, PageJpeg render,
                                      File jpeg, Progress progress, CompressionResult report) throws IOException {
        File candidate = File.createTempFile("scan-", ".pdf", normal.getAbsoluteFile().getParentFile());
        File second = null;
        try {
            second = File.createTempFile("page-", ".jpg", candidate.getParentFile());
            try (PDDocument rebuilt = new PDDocument(scratch(candidate))) {
                for (int first = 0; first < pages.size(); first += 2) {
                    check(progress, first, pages.size());
                    PageImage[] images = new PageImage[Math.min(2, pages.size() - first)];
                    for (int i = 0; i < images.length; i++)
                        images[i] = new PageImage(pages.get(first + i), level, i == 0 ? jpeg : second);
                    render.render(source, first, level.quality, images);
                    for (PageImage image : images) {
                        PDPage page = new PDPage(new PDRectangle(image.w, image.h));
                        rebuilt.addPage(page);
                        try (InputStream in = new BufferedInputStream(new FileInputStream(image.jpeg));
                             PDPageContentStream content = new PDPageContentStream(rebuilt, page)) {
                            PDImageXObject object = new PDImageXObject(rebuilt, in, COSName.DCT_DECODE,
                                    image.width, image.height, 8, PDDeviceRGB.INSTANCE);
                            content.drawImage(object, 0, 0, image.w, image.h);
                        }
                    }
                }
                rebuilt.save(candidate);
            }
            if (candidate.length() < Math.min(source.length(), normal.length()) && count(candidate) == pages.size()) {
                java.nio.file.Files.move(candidate.toPath(), normal.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                report.fallback = " · page JPEG used";
            } else report.fallback = " · page JPEG no gain";
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException unavailable) {
            report.fallback = " · page JPEG unavailable";
        } finally {
            if (second != null) second.delete();
            candidate.delete();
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
