package app.pagebud;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** View-scoped, main-thread API. Renders only requested pages, with bounded pixel storage. */
public final class PreviewLoader implements Closeable {
    interface CountCallback { void done(int pages, String error); }
    interface PageCallback { void done(int pointsWide, int pointsHigh, String error); }
    private static final class Result {
        int count, width, height;
        Bitmap bitmap;
    }
    private final Context context;
    private volatile IBinder remote;
    private final CountDownLatch connected = new CountDownLatch(1);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<Runnable>());
    private final WeakHashMap<ImageView, Job> bindings = new WeakHashMap<>();
    private final ConcurrentHashMap<File,String> tokens = new ConcurrentHashMap<>();
    private final LruCache<String, Result> cache;
    private boolean bound;
    private volatile boolean closed;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder endpoint) {
            remote = endpoint;
            connected.countDown();
        }
        @Override public void onServiceDisconnected(ComponentName name) { remote = null; connected.countDown(); }
        @Override public void onNullBinding(ComponentName name) { connected.countDown(); }
        @Override public void onBindingDied(ComponentName name) { remote = null; connected.countDown(); }
    };

    public PreviewLoader(Activity activity) {
        context = activity.getApplicationContext();
        int bytes = (int) Math.min(16L << 20, Runtime.getRuntime().maxMemory() / 12);
        cache = new LruCache<String,Result>(Math.max(bytes, 1 << 20)) {
            @Override protected int sizeOf(String key, Result result) {
                return result.bitmap.getAllocationByteCount();
            }
        };
        try {
            bound = context.bindService(new Intent(context, RenderService.class), connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException unavailable) {
            bound = false;
        }
        if (!bound) connected.countDown();
    }

    private Result request(File file, int page, int width) throws Exception {
        try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
            return request(descriptor,token(file),page,width);
        }
    }

    void recentThumbnail(android.net.Uri uri,int width,ImageView target) {
        worker.execute(() -> {
            try (ParcelFileDescriptor descriptor=context.getContentResolver().openFileDescriptor(uri,"r")) {
                if (descriptor == null) return;
                Result page=request(descriptor,UUID.randomUUID().toString(),0,width);
                ui.post(() -> { if (!closed) target.setImageBitmap(page.bitmap); });
            } catch (Exception | OutOfMemoryError unavailable) {
                // Locked, missing and non-seekable documents keep the document icon.
            }
        });
    }

    private Result request(ParcelFileDescriptor descriptor,String token,int page,int width) throws Exception {
        if (!connected.await(8, TimeUnit.SECONDS) || remote == null || closed)
            throw new IOException("The preview service is unavailable. Reopen this document to retry.");
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(RenderService.PROTOCOL);
            request.writeString(token);
            request.writeInt(page);
            request.writeInt(width);
            descriptor.writeToParcel(request, 0);
            IBinder endpoint = remote;
            if (endpoint == null || !endpoint.transact(RenderService.REQUEST, request, reply, 0))
                throw new IOException("The preview service stopped. Reopen this document to retry.");
            int status = reply.readInt();
            if (status == 1) throw new IOException("This PDF is protected. Open an unlocked copy.");
            if (status != 0) throw new IOException("Android could not render this PDF. It may be damaged or unsupported.");
            Result result = new Result();
            if (page < 0) {
                result.count = reply.readInt();
            } else {
                result.width = reply.readInt();
                result.height = reply.readInt();
                result.bitmap = Bitmap.CREATOR.createFromParcel(reply);
            }
            return result;
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    private String token(File file) {
        return tokens.computeIfAbsent(file, ignored -> UUID.randomUUID().toString());
    }

    void renderImage(File source, int page, int width, int height, int quality, boolean png, File out)
            throws IOException {
        toolRequest(RenderService.PAGE_IMAGE, source, page, width, height, quality, png, out);
    }

    PdfToolEngine.Bounds contentBounds(File source, int page, PdfToolEngine.Geometry geometry) throws IOException {
        float[] bounds = toolRequest(RenderService.CONTENT_BOUNDS, source, page, 0, 0, 0, false, null);
        float horizontal = 6 / geometry.width(), vertical = 6 / geometry.height();
        return new PdfToolEngine.Bounds(Math.max(0, bounds[0] - horizontal), Math.max(0, bounds[1] - vertical),
                Math.min(1, bounds[2] + horizontal), Math.min(1, bounds[3] + vertical));
    }

    private float[] toolRequest(int code, File file, int page, int width, int height, int quality, boolean png, File out)
            throws IOException {
        try {
            if (!connected.await(8, TimeUnit.SECONDS)) throw new IOException("Renderer unavailable.");
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("Operation cancelled.");
        }
        IBinder endpoint = remote;
        if (closed || endpoint == null) throw new IOException("Renderer unavailable. Reopen this tool to retry.");
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try (ParcelFileDescriptor input = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
            request.writeInterfaceToken(RenderService.PROTOCOL);
            request.writeString(token(file));
            request.writeInt(page);
            request.writeInt(width);
            input.writeToParcel(request, 0);
            if (out != null) {
                request.writeInt(height);
                request.writeInt(quality);
                request.writeInt(png ? 1 : 0);
                try (ParcelFileDescriptor output = ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_CREATE |
                        ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE)) {
                    output.writeToParcel(request, 0);
                }
            }
            if (!endpoint.transact(code, request, reply, 0)) throw new IOException("The renderer stopped.");
            int status = reply.readInt();
            PdfEngine.check(null, 0, 0);
            if (status != 0)
                throw new IOException(out == null ? "Could not analyze white margins on page " + (page + 1) + "." :
                        "Could not render page " + (page + 1) + ". Try a lower DPI or check free storage.");
            return out == null ? reply.createFloatArray() : null;
        } catch (android.os.RemoteException stopped) {
            throw new IOException("The renderer stopped. Reopen this tool to retry.", stopped);
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    // Worker-thread compression path. Only file descriptors cross Binder, so a
    // print-resolution page never shares the preview cache or the app's bitmap heap.
    void renderJpeg(File source, int page, int quality, PdfEngine.PageImage[] images) throws IOException {
        try {
            if (!connected.await(8, TimeUnit.SECONDS)) throw new IOException("Renderer unavailable.");
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("Cancelled");
        }
        IBinder endpoint = remote;
        if (closed || endpoint == null) throw new IOException("Renderer unavailable.");
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try (ParcelFileDescriptor input = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)) {
            request.writeInterfaceToken(RenderService.PROTOCOL);
            request.writeString(source.getAbsolutePath());
            request.writeInt(page);
            request.writeInt(images.length);
            input.writeToParcel(request, 0);
            request.writeInt(quality);
            for (PdfEngine.PageImage image : images) {
                request.writeInt(image.width);
                request.writeInt(image.height);
                try (ParcelFileDescriptor output = ParcelFileDescriptor.open(image.jpeg,
                        ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE)) {
                    output.writeToParcel(request, 0);
                }
            }
            if (!endpoint.transact(RenderService.PAGE_JPEG, request, reply, 0) || reply.readInt() != 0)
                throw new IOException("Could not render this page at the selected DPI.");
        } catch (android.os.RemoteException stopped) {
            throw new IOException("Renderer stopped.", stopped);
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    private static String describe(Throwable e) {
        return e instanceof IOException && e.getMessage() != null
                ? e.getMessage() : "Preview unavailable. Reopen the file or try a smaller document.";
    }

    void count(File file, CountCallback callback) {
        if (closed) return;
        worker.execute(() -> {
            try {
                int count = request(file, -1, 0).count;
                ui.post(() -> { if (!closed) callback.done(count, null); });
            } catch (Exception | OutOfMemoryError failure) {
                ui.post(() -> { if (!closed) callback.done(0, describe(failure)); });
            }
        });
    }

    public void load(File file, int page, int width, ImageView image) {
        load(file, page, width, image, null);
    }

    void load(File file, int page, int width, ImageView image, PageCallback callback) {
        if (closed) return;
        Job old = bindings.remove(image);
        if (old != null) { old.cancelled = true; worker.remove(old); }
        Job job = new Job(file, page, Math.min(RenderService.MAX_WIDTH, Math.max(1, width)), image, callback);
        bindings.put(image, job);
        Result cached = cache.get(job.key);
        if (cached != null) job.display(cached, null);
        else {
            image.setImageDrawable(null);
            worker.execute(job);
        }
    }

    private final class Job implements Runnable {
        final File file;
        final int page, width;
        final String key;
        final WeakReference<ImageView> target;
        final PageCallback callback;
        volatile boolean cancelled;
        Job(File file, int page, int width, ImageView image, PageCallback callback) {
            this.file = file; this.page = page; this.width = width;
            this.key = file.getAbsolutePath() + '|' + page + '|' + width;
            this.target = new WeakReference<>(image); this.callback = callback;
        }
        @Override public void run() {
            if (cancelled || closed) return;
            try {
                Result result = cache.get(key);
                if (result == null) {
                    result = request(file, page, width);
                    if (!closed) cache.put(key, result);
                }
                Result ready = result;
                if (!cancelled && !closed) ui.post(() -> display(ready, null));
            } catch (Exception | OutOfMemoryError failure) {
                ui.post(() -> display(null, describe(failure)));
            }
        }
        void display(Result result, String error) {
            ImageView image = target.get();
            if (closed || cancelled || image == null || bindings.get(image) != this) return;
            bindings.remove(image);
            if (result != null) image.setImageBitmap(result.bitmap);
            if (callback != null) callback.done(result == null ? 0 : result.width,
                    result == null ? 0 : result.height, error);
            else if (error != null) image.setContentDescription(error);
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        worker.shutdownNow();
        bindings.clear();
        cache.evictAll();
        if (bound) context.unbindService(connection);
    }
}
