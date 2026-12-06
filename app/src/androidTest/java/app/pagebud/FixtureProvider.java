package app.pagebud;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import java.io.*;

/** Test APK only. Serves named, synthetic fixtures exclusively to the debug app and test process. */
public final class FixtureProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    private void allowed() {
        if (Binder.getCallingUid() == android.os.Process.myUid()) return;
        String[] packages = getContext().getPackageManager().getPackagesForUid(Binder.getCallingUid());
        if (packages != null) for (String p : packages) if (p.equals("app.pagebud.debug")) return;
        throw new SecurityException();
    }
    private String name(Uri uri) {
        allowed();
        String name = uri.getLastPathSegment();
        if (name == null || !name.matches("a\\.pdf|b\\.pdf|first\\.png|second\\.jpg|output[0-9]{1,16}\\.(pdf|zip|jpg|png)"))
            throw new IllegalArgumentException("Unknown test URI");
        return name;
    }
    @Override public Cursor query(Uri uri,String[] columns,String selection,String[] args,String order) {
        String n = name(uri);
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME});
        c.addRow(new String[]{n}); return c;
    }
    @Override public String getType(Uri uri) {
        String n = name(uri);
        if (n.endsWith("png")) return "image/png";
        if (n.endsWith("jpg")) return "image/jpeg";
        return n.endsWith("zip") ? "application/zip" : "application/pdf";
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String n = name(uri);
        File f = new File(getContext().getCacheDir(), n);
        if (!n.startsWith("output")) {
            if (!mode.equals("r")) throw new SecurityException();
            if (!f.exists()) try (InputStream in=getContext().getAssets().open(n); OutputStream out=new FileOutputStream(f)) {
                byte[] buffer=new byte[16384]; int count;
                while ((count=in.read(buffer))!=-1) out.write(buffer,0,count);
            } catch (IOException e) { throw new FileNotFoundException(e.toString()); }
        }
        return ParcelFileDescriptor.open(f,ParcelFileDescriptor.parseMode(mode));
    }
    @Override public Uri insert(Uri u,ContentValues v){ throw new UnsupportedOperationException(); }
    @Override public int update(Uri u,ContentValues v,String s,String[] a){ throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u,String s,String[] a){String n=name(u); return n.startsWith("output") && new File(getContext().getCacheDir(),n).delete()?1:0;}
}
