package app.pagebud;

import android.app.ActivityManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** PDFium runs in a permissionless isolated process; the caller grants a read-only descriptor. */
public final class RenderService extends Service {
    static final String PROTOCOL = "app.pagebud.preview.v1";
    static final int REQUEST = IBinder.FIRST_CALL_TRANSACTION;
    static final int PAGE_JPEG = REQUEST + 1;
    static final int PAGE_IMAGE = REQUEST + 2, CONTENT_BOUNDS = REQUEST + 3;
    static final int MAX_WIDTH = 2304;
    private final ExecutorService encoder = Executors.newSingleThreadExecutor();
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
            if (code != REQUEST && code != PAGE_JPEG && code != PAGE_IMAGE && code != CONTENT_BOUNDS)
                return super.onTransact(code, request, reply, flags);
            request.enforceInterface(PROTOCOL);
            synchronized (RenderService.this) {
                // An unresponsive native parser cannot be interrupted safely in place.
                String token = request.readString();
                int index = request.readInt();
                int widthOrCount = request.readInt();
                boolean pair = code == PAGE_JPEG && widthOrCount == 2;
                ScheduledFuture<?> deadline = watchdog.schedule(
                    () -> android.os.Process.killProcess(android.os.Process.myPid()), pair ? 90 : 45, TimeUnit.SECONDS);
                try {
                    ParcelFileDescriptor input = ParcelFileDescriptor.CREATOR.createFromParcel(request);
                    load(token, input);
                    if (code == PAGE_JPEG) {
                        if (widthOrCount != 1 && !pair) throw new IOException("Invalid page batch.");
                        int quality = request.readInt();
                        try (JpegTarget first = new JpegTarget(request);
                             JpegTarget second = pair ? new JpegTarget(request) : null) {
                            renderJpegs(index, quality, first, second);
                        }
                        reply.writeInt(0);
                    } else if (code == PAGE_IMAGE) {
                        exportImage(index, widthOrCount, request);
                        reply.writeInt(0);
                    } else if (code == CONTENT_BOUNDS) {
                        float[] bounds = contentBounds(index);
                        reply.writeInt(0);
                        reply.writeFloatArray(bounds);
                    } else if (index == -1) {
                        reply.writeInt(0);
                        reply.writeInt(document.getPageCount());
                    } else {
                        render(index, widthOrCount, reply);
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

    private void exportImage(int index, int width, Parcel request) throws IOException {
        int height = request.readInt();
        int quality = request.readInt();
        boolean png = request.readInt() != 0;
        try (BufferedOutputStream out = new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(
                ParcelFileDescriptor.CREATOR.createFromParcel(request)), 65536)) {
            // A 300-DPI Letter page needs 32.1 MiB, including on 48 MiB API 26 devices.
            // Keep headroom for the renderer and encoder. This process holds one export bitmap.
            long limit = Math.min(32_000_000L, Runtime.getRuntime().maxMemory() / 5);
            if (width < 1 || height < 1 || (long) width * height > limit)
                throw new IOException("Page exceeds the render memory budget.");
            try (PdfRenderer.Page page = document.openPage(index)) {
                Bitmap bitmap = raster(page, width, height);
                try {
                    if (!bitmap.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, quality, out))
                        throw new IOException("Could not encode page.");
                } finally {
                    bitmap.recycle();
                }
            }
        }
    }

    private float[] contentBounds(int index) throws IOException {
        try (PdfRenderer.Page page = document.openPage(index)) {
            int w = page.getWidth(), h = page.getHeight();
            double scale = 1200d / Math.max(w, h);
            Bitmap bitmap = raster(page, Math.max(1, (int) Math.round(w * scale)),
                    Math.max(1, (int) Math.round(h * scale)));
            try {
                int width = bitmap.getWidth(), height = bitmap.getHeight();
                int left = width, top = height, right = 0, bottom = 0;
                int[] row = new int[width];
                for (int y = 0; y < height; y++) {
                    bitmap.getPixels(row, 0, width, 0, y, width, 1);
                    for (int x = 0; x < width; x++) {
                        int color = row[x];
                        if (Color.red(color) >= 250 && Color.green(color) >= 250 && Color.blue(color) >= 250)
                            continue;
                        left = Math.min(left, x);
                        right = Math.max(right, x + 1);
                        top = Math.min(top, y);
                        bottom = y + 1;
                    }
                }
                if (left >= right || top >= bottom) return new float[]{0, 0, 1, 1};
                return new float[]{left / (float) width, top / (float) height,
                        right / (float) width, bottom / (float) height};
            } finally {
                bitmap.recycle();
            }
        }
    }

    private static Bitmap raster(PdfRenderer.Page page, int width, int height) throws IOException {
        if (page.getWidth() < 1 || page.getHeight() < 1) throw new IOException("Invalid page size.");
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(Color.WHITE);
            Matrix scale = new Matrix();
            scale.setScale(width / (float) page.getWidth(), height / (float) page.getHeight());
            page.render(bitmap, null, scale, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bitmap;
        } catch (RuntimeException | Error failure) {
            bitmap.recycle();
            throw failure;
        }
    }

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

    private static final class JpegTarget implements Closeable {
        final int width, height;
        final BufferedOutputStream out;

        JpegTarget(Parcel request) {
            width = request.readInt();
            height = request.readInt();
            out = new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(
                    ParcelFileDescriptor.CREATOR.createFromParcel(request)));
        }

        long pixels() { return (long) width * height; }

        void encode(Bitmap bitmap, int quality) throws IOException {
            try {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out))
                    throw new IOException("Could not encode page.");
            } finally {
                bitmap.recycle();
            }
        }

        @Override public void close() throws IOException { out.close(); }
    }

    private Bitmap printPage(int index, JpegTarget target) throws IOException {
        long limit = Math.min(12_000_000L, Runtime.getRuntime().maxMemory() / 16);
        if (target.width < 1 || target.height < 1 || target.pixels() > limit)
            throw new IOException("Page exceeds the render memory budget.");
        try (PdfRenderer.Page page = document.openPage(index)) {
            Bitmap bitmap = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888);
            try {
                bitmap.eraseColor(Color.WHITE);
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                return bitmap;
            } catch (RuntimeException | Error failure) {
                bitmap.recycle();
                throw failure;
            }
        }
    }

    private void renderJpegs(int index, int quality, JpegTarget first, JpegTarget second) throws IOException {
        Bitmap bitmap = printPage(index, first);
        long limit = Math.min(12_000_000L, Runtime.getRuntime().maxMemory() / 16);
        ActivityManager memory = getSystemService(ActivityManager.class);
        if (second == null || first.pixels() + second.pixels() > limit ||
                Runtime.getRuntime().availableProcessors() < 2 || memory == null || memory.isLowRamDevice()) {
            first.encode(bitmap, quality);
            if (second != null) second.encode(printPage(index + 1, second), quality);
            return;
        }

        // PdfRenderer is accessed by one thread. Only JPEG encoding overlaps the next render.
        Future<Void> encoding = encoder.submit(() -> {
            first.encode(bitmap, quality);
            return null;
        });
        Bitmap next = null;
        try {
            try {
                next = printPage(index + 1, second);
            } catch (OutOfMemoryError pressure) {
                // Retry once the encoder releases the first bitmap.
            } finally {
                try {
                    encoding.get();
                } catch (ExecutionException failure) {
                    throw new IOException("Could not encode page.", failure.getCause());
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Renderer interrupted.", stopped);
                }
            }
            if (next == null) next = printPage(index + 1, second);
            second.encode(next, quality);
        } finally {
            if (next != null && !next.isRecycled()) next.recycle();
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
        encoder.shutdown();
        watchdog.shutdownNow();
        super.onDestroy();
    }
}
