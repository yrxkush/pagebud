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

import java.io.*;
import java.util.*;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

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

    public static void compress(File source, File out, Progress progress) throws IOException {
        destination(out, source);
        boolean success = false;
        File temp = File.createTempFile("deflate-", ".tmp", out.getAbsoluteFile().getParentFile());
        try {
            int pageCount;
            try (PDDocument doc = open(source)) {
                checkEditable(doc, false);
                pageCount = doc.getNumberOfPages();
                List<COSObject> objects = doc.getDocument().getObjects();
                byte[] buf = new byte[32768];
                for (int i = 0; i < objects.size(); i++) {
                    check(progress, i, objects.size());
                    COSBase object = objects.get(i).getObject();
                    if (!(object instanceof COSStream)) continue;
                    COSStream stream = (COSStream)object;
                    if (stream.containsKey("Filter") || stream.containsKey("F") || stream.containsKey("DecodeParms") ||
                        stream.getLength() < 128 || "Metadata".equals(stream.getNameAsString("Type"))) continue;
                    Deflater codec = new Deflater(Deflater.BEST_COMPRESSION);
                    try (InputStream in = stream.createRawInputStream();
                         OutputStream raw = new FileOutputStream(temp);
                         OutputStream zip = new DeflaterOutputStream(raw, codec, buf.length)) {
                        copy(in, zip, buf);
                    } finally { codec.end(); }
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
            if (count(out) != pageCount) throw new IOException("Could not verify the compressed copy.");
            check(progress, 1, 1);
            success = true;
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("The PDF structure is damaged or too complex.", e);
        } finally {
            temp.delete();
            if (!success) out.delete();
        }
    }

    private static void copy(InputStream in, OutputStream out, byte[] buf) throws IOException {
        int n;
        while ((n = in.read(buf)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Cancelled");
            out.write(buf, 0, n);
        }
    }
}
