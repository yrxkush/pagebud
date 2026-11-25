package app.folio;

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.IOException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** PDFium runs in a permissionless isolated process; the caller grants a read-only descriptor. */
public final class RenderService extends Service {
    static final String PROTOCOL = "app.folio.preview.v1";
    static final int REQUEST = IBinder.FIRST_CALL_TRANSACTION;
    static final int PAGE_JPEG = REQUEST + 1;
    static final int MAX_WIDTH = 2304;
    private PdfRenderer document;
    private String documentToken;
    private final ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1);
    @Override public void onCreate() {
        super.onCreate();
        watchdog.setRemoveOnCancelPolicy(true);
    }

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel request, Parcel reply, int flags)
                throws android.os.RemoteException {
            if (code != REQUEST && code != PAGE_JPEG) return super.onTransact(code, request, reply, flags);
            request.enforceInterface(PROTOCOL);
            synchronized (RenderService.this) {
                // An unresponsive native parser cannot be interrupted safely in place.
                ScheduledFuture<?> deadline = watchdog.schedule(
                    () -> android.os.Process.killProcess(android.os.Process.myPid()), 45, TimeUnit.SECONDS);
                try {
                    String token = request.readString();
                    int index = request.readInt();
                    int width = request.readInt();
                    ParcelFileDescriptor input = ParcelFileDescriptor.CREATOR.createFromParcel(request);
                    load(token, input);
                    if (code == PAGE_JPEG) {
                        int height = request.readInt(), quality = request.readInt();
                        try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(
                                ParcelFileDescriptor.CREATOR.createFromParcel(request))) {
                            renderJpeg(index, width, height, quality, out);
                        }
                        reply.writeInt(0);
                    } else if (index == -1) {
                        reply.writeInt(0);
                        reply.writeInt(document.getPageCount());
                    } else {
                        render(index, width, reply);
                    }
                } catch (SecurityException denied) {
                    reply.writeInt(1);
                } catch (IOException | RuntimeException | OutOfMemoryError unreadable) {
                    reply.writeInt(2);
                } finally {
                    deadline.cancel(false);
                }
            }
            return true;
        }
    };

    private void load(String token, ParcelFileDescriptor input) throws IOException {
        try {
            if (document != null && token.equals(documentToken)) return;
            closeDocument();
            document = new PdfRenderer(input);
            input = null; // The renderer owns this descriptor.
            documentToken = token;
        } finally {
            if (input != null) input.close();
        }
    }

    private void renderJpeg(int index, int width, int height, int quality, java.io.OutputStream out) throws IOException {
        long pixelLimit = Math.min(12_000_000L, Runtime.getRuntime().maxMemory() / 16);
        if (width < 1 || height < 1 || (long)width * height > pixelLimit)
            throw new IOException("Page exceeds the render memory budget.");
        try (PdfRenderer.Page page = document.openPage(index)) {
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try {
                bitmap.eraseColor(Color.WHITE);
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out))
                    throw new IOException("Could not encode page.");
            } finally {
                bitmap.recycle();
            }
        }
    }

    private void render(int index, int targetWidth, Parcel reply) {
        try (PdfRenderer.Page page = document.openPage(index)) {
            int pointsWide = page.getWidth(), pointsHigh = page.getHeight();
            if (pointsWide <= 0 || pointsHigh <= 0) throw new IllegalArgumentException();
            double scale = Math.min(Math.min(MAX_WIDTH, Math.max(1, targetWidth)) / (double) pointsWide,
                    Math.min(4096d / pointsHigh, Math.sqrt(2200000d / pointsWide / pointsHigh)));
            int w = Math.max(1, (int) (pointsWide * scale));
            int h = Math.max(1, (int) (pointsHigh * scale));
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            try {
                bitmap.eraseColor(Color.WHITE);
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                // Stage the parcel so failures never leave a successful header in the reply.
                Parcel pixels = Parcel.obtain();
                try {
                    bitmap.writeToParcel(pixels, 0);
                    reply.writeInt(0);
                    reply.writeInt(pointsWide);
                    reply.writeInt(pointsHigh);
                    reply.appendFrom(pixels, 0, pixels.dataSize());
                } finally {
                    pixels.recycle();
                }
            } finally {
                bitmap.recycle();
            }
        }
    }

    private synchronized void closeDocument() {
        if (document != null) document.close();
        document = null;
        documentToken = null;
    }
    @Override public IBinder onBind(Intent intent) { return endpoint; }
    @Override public void onDestroy() {
        closeDocument();
        watchdog.shutdownNow();
        super.onDestroy();
    }
}
