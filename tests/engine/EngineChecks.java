package app.pagebud;

import java.io.*;
import java.util.*;

public class EngineChecks {
    private final File dir;
    private EngineChecks(File dir) { this.dir = dir; }
    private File file(String name) { return new File(dir, name + ".pdf"); }
    private PdfEngine.Page page(String file, int index, int rotation) {
        return new PdfEngine.Page(file(file), index, rotation);
    }
    interface Checked { void run() throws IOException; }
    private static void reject(Checked operation) throws IOException {
        try { operation.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError("Expected a rejected operation.");
    }

    private void run() throws IOException {
        if (PdfEngine.count(file("a")) != 2) throw new AssertionError("Wrong page count");
        for (String bad : Arrays.asList("bad","owner","locked")) {
            reject(() -> PdfEngine.count(file(bad)));
            reject(() -> PdfEngine.compress(file(bad),file("failed"),null));
            if (file("failed").exists()) throw new AssertionError("Failed output was retained");
        }
        // Some providers deliver a complete page tree but no final startxref/EOF.
        byte[] original = java.nio.file.Files.readAllBytes(file("a").toPath());
        int trailer = new String(original, java.nio.charset.StandardCharsets.ISO_8859_1).lastIndexOf("startxref");
        File missingEnd = file("missing-end");
        java.nio.file.Files.write(missingEnd.toPath(), Arrays.copyOf(original, trailer));
        reject(() -> PdfEngine.count(missingEnd));
        if (PdfEngine.count(missingEnd, "Scan.pdf") != 2) throw new AssertionError("Merge import recovery failed");
        PdfEngine.assemble(Arrays.asList(new PdfEngine.Page(missingEnd, 1, 0, "Scan.pdf"), page("b",0,0)),
                file("recovered-merge"), null);
        if (PdfEngine.count(file("recovered-merge")) != 2) throw new AssertionError("Merge recovery failed");
        try {
            PdfEngine.count(file("bad"), "Broken scan.pdf");
            throw new AssertionError("Expected a damaged-file error");
        } catch (IOException error) {
            if (!error.getMessage().contains("Broken scan.pdf") || !error.getMessage().contains("damaged"))
                throw new AssertionError("Missing filename or recovery explanation", error);
        }
        List<PdfEngine.Page> pages = Arrays.asList(page("a",1,90),page("b",0,0),page("a",0,0),page("a",1,270));
        PdfEngine.assemble(pages,file("assembled"),null);
        reject(() -> PdfEngine.assemble(pages,file("a"),null));
        PdfEngine.assemble(Collections.singletonList(page("a",0,0)),file("extracted"),null);
        try (PdfEngine.SplitSession session = new PdfEngine.SplitSession(file("a"))) {
            for (int i=0; i<2; i++) session.extract(Collections.singletonList(page("a",i,0)),file("split"+i),null);
        }
        PdfEngine.assemble(Collections.singletonList(page("heavy",0,0)),file("disk-backed"),null);
        PdfEngine.compress(file("uncompressed"),file("compressed"),null);
        reject(() -> PdfEngine.assemble(pages, file("cancelled"), (done,total) -> {
            if (done == 1) throw new InterruptedIOException("Cancelled");
        }));
        if (file("cancelled").exists()) throw new AssertionError("Cancelled output was retained");
        reject(() -> PdfEngine.assemble(Collections.singletonList(page("a",2,0)),file("invalid"),null));
        List<PdfEngine.Page> large = new ArrayList<>();
        for (int i = 599; i >= 0; i--) large.add(page("large",i,0));
        PdfEngine.assemble(large,file("reverse"),null);
        System.out.println("Engine processing, rejection, cancellation, and large document checks passed.");
    }

    public static void main(String[] args) throws IOException { new EngineChecks(new File(args[0])).run(); }
}
