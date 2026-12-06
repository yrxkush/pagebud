package app.pagebud;

import android.graphics.Bitmap;

import org.opencv.android.OpenCVLoader;
import org.opencv.android.Utils;
import org.opencv.core.*;
import org.opencv.imgproc.Imgproc;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;

/** Coordinates are clockwise fractions of the EXIF-oriented image, starting at top left. */
final class ScannerEngine {
    enum Filter {
        Original,
        Auto,
        Color,
        Grayscale,
        BW
    }

    static final String[] FILTER_NAMES = {
        "Original", "Auto", "Color", "Grayscale", "Black & White"
    };
    static final float[] FULL = {0, 0, 1, 0, 1, 1, 0, 1};

    private static boolean loaded;

    static synchronized void initialize() throws IOException {
        if (loaded) return;
        try {
            if (!OpenCVLoader.initLocal())
                throw new IOException("Image processing could not start.");
            Core.setNumThreads(2);
            loaded = true;
        } catch (LinkageError ex) {
            throw new IOException("Image processing is unavailable on this device.", ex);
        }
    }

    static final class Detection {
        final float[] corners;
        final double score, sharpness;

        Detection(float[] corners, double score, double sharpness) {
            this.corners = corners;
            this.score = score;
            this.sharpness = sharpness;
        }
    }

    /** One scratch workspace per analyzing thread. Input is an 8-bit luminance plane. */
    static final class Detector implements AutoCloseable {
        private final Mat small = new Mat(),
                smooth = new Mat(),
                mask = new Mat(),
                hierarchy = new Mat();
        private final Mat kernel =
                Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(3, 3));
        private final MatOfPoint2f curve = new MatOfPoint2f(), polygon = new MatOfPoint2f();
        private int width, height;
        private byte[] pixels = new byte[0];

        Detection detect(Mat gray, int edge) {
            double scale = Math.min(1, (double) edge / Math.max(gray.cols(), gray.rows()));
            Imgproc.resize(
                    gray,
                    small,
                    new Size(
                            Math.max(1, Math.round(gray.cols() * scale)),
                            Math.max(1, Math.round(gray.rows() * scale))),
                    0,
                    0,
                    Imgproc.INTER_AREA);
            if (small.cols() < 12 || small.rows() < 12) return null;
            if (pixels.length != small.total()) pixels = new byte[(int) small.total()];
            width = small.cols();
            height = small.rows();
            small.get(0, 0, pixels);
            Imgproc.GaussianBlur(small, smooth, new Size(5, 5), 0);
            double threshold = Imgproc.threshold(smooth, mask, 0, 255, Imgproc.THRESH_OTSU);
            Detection best = candidates(null);
            double high = Math.max(24, Math.min(140, threshold * .8));
            Imgproc.Canny(smooth, mask, high * .35, high);
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel);
            return candidates(best);
        }

        // After capture, a page on a patterned desk can form an island of similar paper colour
        // even when its luminance outline is broken. Keep the colour pass off the camera path.
        Detection paperColor(Mat rgba) {
            double scale = Math.min(1, 480. / Math.max(rgba.cols(), rgba.rows()));
            Mat color = new Mat(), lab = new Mat();
            Mat close = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, new Size(7, 7));
            Mat open = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, new Size(13, 13));
            try {
                Imgproc.resize(
                        rgba,
                        color,
                        new Size(
                                Math.max(1, Math.round(rgba.cols() * scale)),
                                Math.max(1, Math.round(rgba.rows() * scale))),
                        0,
                        0,
                        Imgproc.INTER_AREA);
                width = color.cols();
                height = color.rows();
                Imgproc.cvtColor(color, small, Imgproc.COLOR_RGBA2GRAY);
                pixels = new byte[width * height];
                small.get(0, 0, pixels);
                Imgproc.cvtColor(color, lab, Imgproc.COLOR_RGB2Lab);
                byte[] samples = new byte[pixels.length * 3];
                lab.get(0, 0, samples);
                int[][] hist = new int[3][256];
                int count = 0;
                for (int y = height * 45 / 100; y <= height * 55 / 100; y++)
                    for (int x = width * 45 / 100; x <= width * 55 / 100; x++) {
                        int pos = (y * width + x) * 3;
                        for (int c = 0; c < 3; c++) hist[c][samples[pos + c] & 255]++;
                        count++;
                    }
                int[] median = new int[3];
                for (int c = 0; c < 3; c++) {
                    int sum = 0;
                    while (median[c] < 255 && (sum += hist[c][median[c]]) * 2 < count) median[c]++;
                }
                byte[] binary = new byte[pixels.length];
                for (int i = 0; i < binary.length; i++) {
                    double l = ((samples[3 * i] & 255) - median[0]) * .25;
                    int a = (samples[3 * i + 1] & 255) - median[1],
                            b = (samples[3 * i + 2] & 255) - median[2];
                    binary[i] = (byte) (l * l + a * a + b * b <= 100 ? 255 : 0);
                }
                mask.create(height, width, CvType.CV_8UC1);
                mask.put(0, 0, binary);
                Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, close);
                Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, open);
                return candidates(null, .037);
            } finally {
                color.release();
                lab.release();
                close.release();
                open.release();
            }
        }

        private Detection candidates(Detection best) {
            return candidates(best, .022);
        }

        private Detection candidates(Detection best, double epsilon) {
            int w = small.cols(), h = small.rows();
            List<MatOfPoint> contours = new ArrayList<>();
            try {
                Imgproc.findContours(
                        mask, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE);
                for (MatOfPoint contour : contours) {
                    double area = Imgproc.contourArea(contour) / (w * h);
                    if (area < .045 || area > .97) continue;
                    contour.convertTo(curve, CvType.CV_32F);
                    Imgproc.approxPolyDP(
                            curve, polygon, epsilon * Imgproc.arcLength(curve, true), true);
                    if (polygon.total() != 4) continue;
                    Point[] p = polygon.toArray();
                    int first = 0;
                    for (int i = 1; i < 4; i++)
                        if (p[i].x + p[i].y < p[first].x + p[first].y) first = i;
                    int step = Imgproc.contourArea(polygon, true) > 0 ? 1 : 3;
                    float[] q = new float[8];
                    double weakestAngle = 1, contrast = 0, focused = 0;
                    boolean valid = true;
                    for (int i = 0; i < 4; i++) {
                        Point a = p[(first + i * step) % 4],
                                b = p[(first + (i + 1) * step) % 4],
                                c = p[(first + (i + 2) * step) % 4];
                        double dx = b.x - a.x, dy = b.y - a.y, len = Math.hypot(dx, dy);
                        double sine =
                                (dx * (c.y - b.y) - dy * (c.x - b.x))
                                        / (len * Math.hypot(c.x - b.x, c.y - b.y));
                        if (!(sine > .27)
                                || len < 12
                                || a.x < 1
                                || a.y < 1
                                || a.x >= w - 2
                                || a.y >= h - 2) {
                            valid = false;
                            break;
                        }
                        weakestAngle = Math.min(weakestAngle, sine);
                        q[2 * i] = (float) (a.x / (w - 1));
                        q[2 * i + 1] = (float) (a.y / (h - 1));
                        double nx = -dy / len, ny = dx / len;
                        for (int j = 1; j <= 12; j++) {
                            double t = j / 13., x = a.x + t * dx, y = a.y + t * dy;
                            double wide =
                                    Math.abs(
                                            at(x + 4 * nx, y + 4 * ny)
                                                    - at(x - 4 * nx, y - 4 * ny));
                            contrast += Math.min(1, wide / 32);
                            double peak = 0;
                            for (int k = -2; k <= 2; k++)
                                peak =
                                        Math.max(
                                                peak,
                                                Math.abs(
                                                        at(x + (k + 1) * nx, y + (k + 1) * ny)
                                                                - at(
                                                                        x + (k - 1) * nx,
                                                                        y + (k - 1) * ny)));
                            focused += Math.min(1, peak / Math.max(18, wide));
                        }
                    }
                    if (!valid) continue;
                    double agreement =
                            Math.min(1, area * w * h / Math.max(1, Imgproc.contourArea(polygon)));
                    double score =
                            .44 * contrast / 48
                                    + .24 * Math.sqrt(area)
                                    + .19 * weakestAngle
                                    + .13 * agreement;
                    if (score >= .53 && (best == null || score > best.score))
                        best = new Detection(q, score, focused / 48);
                }
                return best;
            } finally {
                for (Mat contour : contours) contour.release();
            }
        }

        private int at(double x, double y) {
            int w = width;
            return pixels[
                            Math.max(0, Math.min(height - 1, (int) Math.round(y))) * w
                                    + Math.max(0, Math.min(w - 1, (int) Math.round(x)))]
                    & 255;
        }

        public void close() {
            small.release();
            smooth.release();
            mask.release();
            hierarchy.release();
            kernel.release();
            curve.release();
            polygon.release();
        }
    }

    static float[] locate(File file) throws IOException {
        Bitmap bitmap = ImageEngine.orientedBitmap(file, 1600);
        Mat rgba = new Mat(), gray = new Mat();
        try (Detector detector = new Detector()) {
            Utils.bitmapToMat(bitmap, rgba);
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY);
            Detection d = detector.detect(gray, 1440);
            if (d == null) d = detector.paperColor(rgba);
            return d == null ? FULL.clone() : d.corners;
        } finally {
            rgba.release();
            gray.release();
            bitmap.recycle();
        }
    }

    static Bitmap render(File file, float[] q, int turns, Filter filter, int edge)
            throws IOException {
        Bitmap source = ImageEngine.orientedBitmap(file, edge);
        Bitmap result = null;
        try {
            Point[] p = new Point[4];
            for (int i = 0; i < 4; i++) {
                int j = (4 + i - turns) % 4;
                p[i] =
                        new Point(
                                q[2 * j] * (source.getWidth() - 1),
                                q[2 * j + 1] * (source.getHeight() - 1));
            }
            int w =
                    Math.max(
                            2,
                            (int) Math.round(Math.max(distance(p[0], p[1]), distance(p[3], p[2])))
                                    + 1);
            int h =
                    Math.max(
                            2,
                            (int) Math.round(Math.max(distance(p[0], p[3]), distance(p[1], p[2])))
                                    + 1);
            // Skewed quads can have two long diagonally aligned sides. Bound the output
            // independently.
            double scale =
                    Math.min(
                            1,
                            Math.min(
                                    (double) edge / Math.max(w, h),
                                    Math.sqrt(
                                            (double) source.getWidth()
                                                    * source.getHeight()
                                                    / ((long) w * h))));
            w = Math.max(2, (int) (w * scale));
            h = Math.max(2, (int) (h * scale));
            float[] from = new float[8];
            for (int i = 0; i < 4; i++) {
                from[2 * i] = (float) p[i].x + .5f;
                from[2 * i + 1] = (float) p[i].y + .5f;
            }
            float[] to = {.5f, .5f, w - .5f, .5f, w - .5f, h - .5f, .5f, h - .5f};
            android.graphics.Matrix transform = new android.graphics.Matrix();
            if (!transform.setPolyToPoly(from, 0, to, 0, 4))
                throw new IOException("Move the corners farther apart.");
            result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(result);
            canvas.drawColor(android.graphics.Color.WHITE);
            canvas.drawBitmap(
                    source,
                    transform,
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            source.recycle();
            if (filter != Filter.Original) enhance(result, filter);
            Bitmap finished = result;
            result = null;
            return finished;
        } finally {
            if (result != null) result.recycle();
            source.recycle();
        }
    }

    private static double distance(Point a, Point b) {
        return Math.hypot(a.x - b.x, a.y - b.y);
    }

    /**
     * Estimate the paper illumination on a small grid, then correct luminance with bounded gain.
     */
    private static void enhance(Bitmap bitmap, Filter filter) throws IOException {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        double scale = Math.min(1, 160. / Math.max(w, h));
        Bitmap grid =
                Bitmap.createScaledBitmap(
                        bitmap,
                        Math.max(1, (int) (w * scale)),
                        Math.max(1, (int) (h * scale)),
                        true);
        Mat rgba = new Mat(), light = new Mat();
        Mat kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, new Size(9, 9));
        int gw = grid.getWidth(), gh = grid.getHeight();
        byte[] background = new byte[gw * gh];
        try {
            Utils.bitmapToMat(grid, rgba);
            Imgproc.cvtColor(rgba, light, Imgproc.COLOR_RGBA2GRAY);
            Imgproc.morphologyEx(light, light, Imgproc.MORPH_CLOSE, kernel);
            Imgproc.GaussianBlur(light, light, new Size(9, 9), 0);
            light.get(0, 0, background);
        } finally {
            if (grid != bitmap) grid.recycle();
            rgba.release();
            light.release();
            kernel.release();
        }
        int[] row = new int[w], out = new int[w];
        for (int y = 0; y < h; y++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            bitmap.getPixels(row, 0, w, 0, y, w, 1);
            double gy = (double) y * (gh - 1) / Math.max(1, h - 1);
            int top = (int) gy * gw, bottom = Math.min(top + gw, (gh - 1) * gw);
            for (int x = 0; x < w; x++) {
                double gx = (double) x * (gw - 1) / Math.max(1, w - 1);
                int left = (int) gx, right = Math.min(gw - 1, left + 1);
                double a =
                        blend(
                                background[top + left] & 255,
                                background[top + right] & 255,
                                gx - left);
                double b =
                        blend(
                                background[bottom + left] & 255,
                                background[bottom + right] & 255,
                                gx - left);
                double paper = Math.max(32, blend(a, b, gy - (int) gy));
                int rgb = row[x], lum = luma(rgb);
                double sharp =
                        .16
                                * (lum
                                        - (luma(row[Math.max(0, x - 1)])
                                                        + luma(row[Math.min(w - 1, x + 1)]))
                                                * .5);
                double gain =
                        1
                                + Math.min(1.35, Math.max(0, 248 / paper - 1))
                                        * (filter == Filter.Color ? .45 : .88);
                int r, g, blue;
                if (filter == Filter.BW) r = g = blue = lum + sharp < paper * .89 ? 0 : 255;
                else if (filter == Filter.Grayscale) r = g = blue = channel(lum, gain, sharp);
                else {
                    r = channel((rgb >> 16) & 255, gain, sharp);
                    g = channel((rgb >> 8) & 255, gain, sharp);
                    blue = channel(rgb & 255, gain, sharp);
                }
                out[x] = 0xff000000 | (r << 16) | (g << 8) | blue;
            }
            bitmap.setPixels(out, 0, w, 0, y, w, 1);
        }
    }

    private static int channel(int v, double gain, double sharp) {
        return Math.max(0, Math.min(255, (int) ((v * gain - 128) * 1.025 + 128 + sharp + .5)));
    }

    private static double blend(double a, double b, double t) {
        return a + (b - a) * t;
    }

    private static int luma(int rgb) {
        return (77 * ((rgb >> 16) & 255) + 150 * ((rgb >> 8) & 255) + 29 * (rgb & 255)) >> 8;
    }

    static void jpeg(Bitmap image, File target, int quality) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(target)) {
            if (!image.compress(Bitmap.CompressFormat.JPEG, quality, stream))
                throw new IOException("Could not encode the scan.");
        } finally {
            image.recycle();
        }
    }
}
