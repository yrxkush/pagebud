package app.pagebud;

import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Read-only, exact-URI sharing of completed PDF files from private editing sessions. */
public final class SharePdf extends ContentProvider {
    private static final long LIFETIME = 24 * 60 * 60 * 1000L;
    private static final String MIME = "application/pdf";
    private static final Pattern TOKEN = Pattern.compile("[0-9]{10,15}-[0-9a-f]{32}");
    private static final String[] COLUMNS = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};

    private static File root(Context c) { return new File(c.getCacheDir(), "outgoing"); }

    private static boolean expired(String token, long now) {
        if (!TOKEN.matcher(token).matches()) return true;
        long issued = Long.parseLong(token.substring(0, token.indexOf('-')));
        return now < issued || now - issued >= LIFETIME;
    }

    static void sweep(Context c) {
        File[] files = root(c).listFiles();
        long now = System.currentTimeMillis();
        if (files != null) for (File file : files) if (expired(file.getName(), now)) file.delete();
    }

    @Override public boolean onCreate() {
        Context c = getContext();
        if (c != null) new Thread(() -> sweep(c), "pagebud-share-cleanup").start();
        return true;
    }

    static String filename(String requested) {
        String name = requested == null ? "" : requested.trim();
        name = name.replaceAll("[\\p{Cc}\\p{Cf}/\\\\:*?\"<>|]", " ").trim();
        if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) name = name.substring(0, name.length() - 4);
        name = name.replaceAll("^[. ]+|[. ]+$", "");
        if (name.codePointCount(0, name.length()) > 100) name = name.substring(0, name.offsetByCodePoints(0, 100));
        name = name.replaceAll("[. ]+$", "");
        return (name.isEmpty() ? "Document" : name) + ".pdf";
    }

    static Uri prepare(Context c, File source, String name, PdfEngine.Progress progress) throws IOException {
        File work = new File(c.getCacheDir(), "work").getCanonicalFile();
        File input = source.getCanonicalFile();
        File parent = input.getParentFile();
        if (parent == null || !work.equals(parent.getParentFile()) ||
            !input.getName().endsWith(".pdf") || !input.isFile() || input.length() == 0)
            throw new IOException("The PDF is no longer available to share.");
        sweep(c);
        File dir = root(c);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IOException("Could not prepare a private sharing location.");
        String token = System.currentTimeMillis() + "-" + UUID.randomUUID().toString().replace("-", "");
        File target = new File(dir, token);
        boolean ready = false;
        try {
            if (progress != null) progress.update(0, 100);
            // Session PDFs are immutable once handed to the viewer. A hard link survives
            // editor cleanup without duplicating a large PDF or exposing its original path.
            try {
                Files.createLink(target.toPath(), input.toPath());
            } catch (IOException | UnsupportedOperationException unavailable) {
                if (!target.createNewFile()) throw new IOException("Could not allocate a shared PDF.");
                try (InputStream in = new FileInputStream(input); OutputStream out = new FileOutputStream(target)) {
                    byte[] buffer = new byte[65536];
                    long size = input.length(), done = 0;
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                        done += n;
                        if (progress != null) progress.update((int)(100L * done / size), 100);
                    }
                    if (done != size) throw new IOException("Could not finish preparing the shared PDF.");
                }
            }
            if (progress != null) progress.update(100, 100);
            Uri uri = new Uri.Builder().scheme("content").authority(c.getPackageName() + ".share")
                .appendPath(token).appendPath(filename(name)).build();
            ready = true;
            return uri;
        } finally {
            if (!ready) target.delete();
        }
    }

    public static void share(MainActivity activity, File file, String name) {
        activity.work("Preparing PDF", () -> prepare(activity, file, name, activity::progress), uri -> {
            Intent send = new Intent(Intent.ACTION_SEND).setType(MIME)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(filename(name), uri));
            try {
                activity.startActivity(Intent.createChooser(send, null));
            } catch (android.content.ActivityNotFoundException | SecurityException e) {
                new File(root(activity), uri.getPathSegments().get(0)).delete();
                activity.error("The Android share sheet could not be opened.");
            }
        });
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        List<String> parts = uri.getPathSegments();
        Context c = getContext();
        if (c == null || !"content".equals(uri.getScheme()) || !(c.getPackageName()+".share").equals(uri.getAuthority())
            || parts.size() != 2 || uri.getQuery() != null || uri.getFragment() != null ||
            expired(parts.get(0), System.currentTimeMillis()) || !filename(parts.get(1)).equals(parts.get(1)))
            throw new FileNotFoundException("Invalid or expired PDF share.");
        File target = new File(root(c), parts.get(0));
        if (!Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new FileNotFoundException("Shared PDF unavailable.");
        return target;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("PDF shares are read-only.");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File file;
        try { file = resolve(uri); }
        catch (FileNotFoundException e) { throw new IllegalArgumentException(e.getMessage()); }
        List<String> names = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (String column : projection == null ? COLUMNS : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) {
                names.add(column); values.add(uri.getLastPathSegment());
            } else if (OpenableColumns.SIZE.equals(column)) {
                names.add(column); values.add(file.length());
            }
        }
        MatrixCursor result = new MatrixCursor(names.toArray(new String[0]), 1);
        result.addRow(values);
        return result;
    }

    @Override public String getType(Uri uri) { return MIME; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
