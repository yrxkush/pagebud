package app.pagebud;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

/** Device checks use the installed provider and the target's real cache filesystem. */
public final class ShareChecks {
    private ShareChecks() {}
    private interface Operation { void run() throws Exception; }
    private static void rejected(Operation action) throws Exception {
        try { action.run(); }
        catch (FileNotFoundException | SecurityException expected) { return; }
        throw new AssertionError("An unauthorized access succeeded.");
    }
    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    static void run(Context c) throws Exception {
        SessionFiles session = new SessionFiles(c.getCacheDir());
        File shared = null;
        File expired = null;
        byte[] expected = "%PDF-1.4\nprovider fixture".getBytes("UTF-8");
        try {
            File input = session.file(".pdf");
            Files.write(input.toPath(), expected);
            Uri uri = SharePdf.prepare(c, input, "../Draft\u202e/2026.pdf", null);
            String token = uri.getPathSegments().get(0);
            File outgoing = new File(c.getCacheDir(), "outgoing");
            shared = new File(outgoing, token);
            ContentResolver resolver = c.getContentResolver();
            session.clear();
            require(!input.exists(), "Source session cleanup failed.");
            try (Cursor rows = resolver.query(uri, null, null, null, null)) {
                require(rows != null && rows.moveToFirst(), "Missing shared metadata.");
                require("Draft  2026.pdf".equals(rows.getString(rows.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))),
                    "Filename sanitization failed.");
                require(rows.getLong(rows.getColumnIndexOrThrow(OpenableColumns.SIZE)) == expected.length, "Incorrect shared size.");
            }
            require("application/pdf".equals(resolver.getType(uri)), "Incorrect shared media type.");
            try (InputStream in = resolver.openInputStream(uri); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] b = new byte[64]; int n;
                while ((n = in.read(b)) != -1) bytes.write(b,0,n);
                require(Arrays.equals(expected,bytes.toByteArray()), "Shared PDF changed after source cleanup.");
            }
            for (String mode : Arrays.asList("w", "rw", "rwt", "wa")) {
                rejected(() -> { try (ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,mode)) {} });
            }
            Uri.Builder root = new Uri.Builder().scheme("content").authority(uri.getAuthority());
            Uri traversal = root.appendPath("..").appendPath("secret.pdf").build();
            rejected(() -> { try (InputStream ignored = resolver.openInputStream(traversal)) {} });
            Uri maliciousName = new Uri.Builder().scheme("content").authority(uri.getAuthority())
                .appendPath(token).appendPath("../secret.pdf").build();
            rejected(() -> { try (InputStream ignored=resolver.openInputStream(maliciousName)) {} });
            String staleToken = (System.currentTimeMillis() - 25L*60*60*1000) + token.substring(token.indexOf('-'));
            expired = new File(outgoing, staleToken);
            require(shared.renameTo(expired), "Could not prepare expiry test.");
            Uri stale = new Uri.Builder().scheme("content").authority(uri.getAuthority())
                .appendPath(staleToken).appendPath("old.pdf").build();
            rejected(() -> { try (InputStream ignored = resolver.openInputStream(stale)) {} });
            SharePdf.sweep(c);
            require(!expired.exists(), "Expired share was not cleaned up.");
        } finally {
            session.close();
            if (shared != null) shared.delete();
            if (expired != null) expired.delete();
        }
    }
}
