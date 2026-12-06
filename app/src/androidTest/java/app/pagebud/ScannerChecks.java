package app.pagebud;

import android.content.Context;
import android.graphics.*;
import android.media.ExifInterface;
import android.os.SystemClock;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;

import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

import java.io.*;
import java.util.*;

/** End-to-end JNI measurements with deterministic, independently specified page boundaries. */
final class ScannerChecks {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Bitmap scene(int kind, int seed, float[] q) {
        Bitmap image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(image);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Random r = new Random(seed);
        int left = 60 + r.nextInt(45), right = kind == 2 ? left + 100 : 540 + r.nextInt(30);
        float[] points = {
            left, 52 + r.nextInt(20), right, 40 + r.nextInt(48), right - 22, 413, left - 15, 426
        };
        if (kind == 4) {
            points[0] += 90;
            points[2] -= 42;
            points[3] += 39;
        }
        for (int i = 0; i < 8; i++) q[i] = points[i] / (i % 2 == 0 ? 639 : 479);
        int desk = kind == 1 ? 24 : 55, paper = kind == 1 ? 85 : 231;
        canvas.drawColor(Color.rgb(desk, desk + 2, desk));
        Path path = new Path();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < 8; i += 2) path.lineTo(points[i], points[i + 1]);
        path.close();
        p.setColor(Color.rgb(paper, paper, paper));
        canvas.drawPath(path, p);
        canvas.clipPath(path);
        if (kind == 3) {
            p.setShader(
                    new LinearGradient(
                            left, 0, right, 120, 0xff737979, 0xffebebeb, Shader.TileMode.CLAMP));
            canvas.drawPaint(p);
            p.setShader(null);
        }
        if (kind != 0) {
            p.setColor(kind == 1 ? 0xff303342 : 0xff293957);
            p.setStrokeWidth(2);
            for (int y = 108; y < 390; y += 19)
                for (int x = left + 10; x < right - 35; x += 12)
                    canvas.drawLine(x, y + r.nextInt(5), x + 11, y + r.nextInt(5), p);
        }
        return image;
    }

    // Optional upstream photo samples, supplied in the debug cache by the test operator.
    static String photos(Context context) throws Exception {
        ScannerEngine.initialize();
        String[] names = {"desk.jpg", "printed.jpg", "striped.jpg"};
        float[][] labels = {
            {5, 36, 87, 22, 133, 120, 45, 158},
            {5, 6, 97, 5, 96, 136, 4, 135},
            {8, 78, 95, 28, 134, 82, 42, 144}
        };
        int[] widths = {139, 105, 139};
        StringBuilder report = new StringBuilder();
        for (int n = 0; n < names.length; n++) {
            float[] actual = ScannerEngine.locate(new File(context.getCacheDir(), names[n]));
            double error = 0;
            for (int i = 0; i < 8; i += 2)
                error =
                        Math.max(
                                error,
                                Math.hypot(
                                                labels[n][i] - widths[n] * actual[i],
                                                labels[n][i + 1] - 186 * actual[i + 1])
                                        / Math.hypot(widths[n], 186));
            require(error < .035, "Photo corner error " + names[n] + ": " + error);
            report.append(
                    String.format(
                            Locale.ROOT,
                            "%s %.2f%% %s%n",
                            names[n],
                            100 * error,
                            Arrays.toString(actual)));
        }
        return report.toString();
    }

    static String run(Context context) throws Exception {
        ScannerEngine.initialize();
        PDFBoxResourceLoader.init(context);
        long[] times = new long[60];
        int hits = 0;
        double maxError = 0;
        try (ScannerEngine.Detector detector = new ScannerEngine.Detector()) {
            for (int n = 0; n < 65; n++) {
                float[] expected = new float[8];
                Bitmap image = scene(n % 5, n, expected);
                Mat rgba = new Mat(), gray = new Mat();
                try {
                    Utils.bitmapToMat(image, rgba);
                    Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY);
                    long start = SystemClock.elapsedRealtimeNanos();
                    ScannerEngine.Detection d = detector.detect(gray, 480);
                    if (n < 5) continue;
                    times[n - 5] = SystemClock.elapsedRealtimeNanos() - start;
                    double error = 1;
                    if (d != null) {
                        error = 0;
                        for (int i = 0; i < 8; i += 2)
                            error =
                                    Math.max(
                                            error,
                                            Math.hypot(
                                                            (expected[i] - d.corners[i]) * 640,
                                                            (expected[i + 1] - d.corners[i + 1])
                                                                    * 480)
                                                    / 800);
                    }
                    if (error < .025) hits++;
                    maxError = Math.max(maxError, error);
                } finally {
                    rgba.release();
                    gray.release();
                    image.recycle();
                }
            }
            Bitmap soft = scene(0, 92, new float[8]);
            Mat rgba = new Mat(), blurred = new Mat();
            try {
                Utils.bitmapToMat(soft, rgba);
                Imgproc.cvtColor(rgba, blurred, Imgproc.COLOR_RGBA2GRAY);
                Imgproc.GaussianBlur(blurred, blurred, new org.opencv.core.Size(31, 31), 9);
                ScannerEngine.Detection d = detector.detect(blurred, 480);
                require(d == null || d.sharpness < .55, "Defocused outline would trigger capture");
            } finally {
                soft.recycle();
                rgba.release();
                blurred.release();
            }
            Mat uniform = Mat.zeros(480, 640, org.opencv.core.CvType.CV_8UC1);
            try {
                require(detector.detect(uniform, 480) == null, "Detected page in empty frame");
            } finally {
                uniform.release();
            }
        }
        require(hits >= 57, "Only " + hits + "/60 detections within tolerance");
        ScanTracker tracker = new ScanTracker();
        float[] stable = {.1f, .1f, .85f, .1f, .85f, .9f, .1f, .9f};
        for (int i = 0; i <= 10; i++)
            require(tracker.update(stable, .88, .92, 100 * i) == (i >= 9), "Capture timing");
        require(!tracker.update(stable, .88, .2, 1100), "Blur triggered capture");
        require(!tracker.update(stable, .88, .92, 1200), "Lost focus did not reset timer");
        SessionFiles session = new SessionFiles(context.getCacheDir());
        try {
            File raw = session.file(".jpg"),
                    jpeg = session.file(".jpg"),
                    pdf = session.file(".pdf");
            Bitmap small = scene(3, 1, new float[8]);
            Bitmap big = Bitmap.createScaledBitmap(small, 2560, 1920, true);
            small.recycle();
            ScannerEngine.jpeg(big, raw, 95);
            // Colour, low-contrast ink and paper normalization on known sRGB patches.
            File swatches = session.file(".png");
            Bitmap patches = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(patches);
            canvas.drawColor(0xffd2d2d2);
            Paint paint = new Paint();
            paint.setColor(0xff3058c0);
            canvas.drawRect(20, 20, 40, 28, paint);
            paint.setColor(0xffc0c0c0);
            canvas.drawRect(72, 40, 88, 44, paint);
            try (FileOutputStream out = new FileOutputStream(swatches)) {
                patches.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            patches.recycle();
            Bitmap enhanced =
                    ScannerEngine.render(
                            swatches, ScannerEngine.FULL, 0, ScannerEngine.Filter.Auto, 160);
            int ink = enhanced.getPixel(30, 24),
                    white = Color.red(enhanced.getPixel(80, 36)),
                    faint = Color.red(enhanced.getPixel(80, 42));
            require(
                    Color.blue(ink) - Color.red(ink) > 90 && white - faint >= 12 && white > 220,
                    "Colour or faint writing lost");
            enhanced.recycle();
            ExifInterface exif = new ExifInterface(raw.getPath());
            exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, "1/1,2/1,3/1");
            exif.saveAttributes();
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, "6");
            exif.saveAttributes();
            Bitmap upright = ImageEngine.orientedBitmap(raw, 240);
            require(upright.getHeight() > upright.getWidth(), "EXIF quarter turn ignored");
            upright.recycle();
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, "1");
            exif.saveAttributes();
            long start = SystemClock.elapsedRealtime();
            float[] corners = ScannerEngine.locate(raw);
            long located = SystemClock.elapsedRealtime();
            ScannerEngine.jpeg(
                    ScannerEngine.render(raw, corners, 0, ScannerEngine.Filter.Auto, 3600),
                    jpeg,
                    93);
            long processed = SystemClock.elapsedRealtime();
            require(
                    new ExifInterface(jpeg.getPath()).getAttribute(ExifInterface.TAG_GPS_LATITUDE)
                            == null,
                    "GPS copied");
            for (ScannerEngine.Filter filter : ScannerEngine.Filter.values()) {
                Bitmap bitmap = ScannerEngine.render(raw, corners, 1, filter, 640);
                require(bitmap.getHeight() > bitmap.getWidth(), "Quarter turn");
                bitmap.recycle();
            }
            ArrayList<File> batch = new ArrayList<>();
            batch.add(jpeg);
            long batchStart = SystemClock.elapsedRealtime();
            for (int n = 1; n < 100; n++) {
                File next = session.file(".jpg");
                ScannerEngine.jpeg(
                        ScannerEngine.render(
                                raw, corners, n % 4, ScannerEngine.Filter.values()[n % 5], 1100),
                        next,
                        84);
                batch.add(next);
            }
            ImageEngine.createScans(batch, pdf, "Letter", null);
            long batchMillis = SystemClock.elapsedRealtime() - batchStart;
            try (PDDocument doc =
                    PDDocument.load(
                            pdf, com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly())) {
                require(doc.getNumberOfPages() == 100, "Missing pages");
                require(doc.getPage(0).getMediaBox().getHeight() == 612, "Letter page sizing");
                COSName key = doc.getPage(0).getResources().getXObjectNames().iterator().next();
                PDImageXObject embedded =
                        (PDImageXObject) doc.getPage(0).getResources().getXObject(key);
                try (InputStream a = new BufferedInputStream(new FileInputStream(jpeg));
                        InputStream b =
                                new BufferedInputStream(
                                        embedded.getCOSObject().createRawInputStream())) {
                    int next;
                    do {
                        next = a.read();
                        require(next == b.read(), "PDF image differs from encoded scan");
                    } while (next != -1);
                }
            }
            Arrays.sort(times);
            String peak = "unknown";
            try (BufferedReader in = new BufferedReader(new FileReader("/proc/self/status"))) {
                String line;
                while ((line = in.readLine()) != null)
                    if (line.startsWith("VmHWM:")) peak = line.trim();
            }
            return String.format(
                    Locale.ROOT,
                    "%d/60 within 2.5%% diagonal; worst %.3f%%; latency p50/p95 %.2f/%.2f ms;"
                        + " 2560x1920 locate %d ms, enhance+JPEG %d ms; 100 pages %d bytes in %d"
                        + " ms; JPEG %d bytes identical in PDF; %s",
                    hits,
                    100 * maxError,
                    times[29] / 1e6,
                    times[56] / 1e6,
                    located - start,
                    processed - located,
                    pdf.length(),
                    batchMillis,
                    jpeg.length(),
                    peak);
        } finally {
            session.close();
        }
    }
}
