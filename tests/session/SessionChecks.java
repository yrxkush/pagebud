package app.pagebud;

import java.io.*;
import java.nio.file.Files;

public final class SessionChecks {
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("pagebud-session-check-").toFile();
        SessionFiles a = new SessionFiles(root);
        File input = a.file(".pdf");
        Files.write(input.toPath(), new byte[] {1,2,3});
        SessionFiles b = new SessionFiles(root);
        File stale = new File(a.dir.getParentFile(), "stale-session");
        if (!stale.mkdir()) throw new AssertionError("fixture");
        Files.write(new File(stale, "orphan.pdf").toPath(), new byte[] {1});
        b.sweepAbandoned();
        if (stale.exists() || !input.exists()) throw new AssertionError("live session isolation");
        try { b.file("../../outside"); throw new AssertionError("unsafe suffix accepted"); }
        catch (IllegalArgumentException expected) {}
        if (b.file(".pdf").equals(b.file(".pdf"))) throw new AssertionError("name collision");
        b.clear(); b.close();
        if (!input.exists() || b.dir.exists()) throw new AssertionError("independent cleanup");
        a.clear();
        if (input.exists()) throw new AssertionError("staging cleanup");
        a.close();
        if (a.dir.exists()) throw new AssertionError("session cleanup");
        System.out.println("PASS session isolation, orphan cleanup, unsafe name, unique names and disposal");
    }
}
