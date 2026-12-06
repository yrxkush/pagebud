package app.pagebud;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.PorterDuff;
import android.media.ExifInterface;
import android.os.Build;

import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray;
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.util.Matrix;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.List;
import java.util.zip.DeflaterOutputStream;

/** Builds image-only documents from staged files on a worker thread. */
public final class ImageEngine {
    private ImageEngine() {}

    public interface Progress {
        void update(int done, int total) throws IOException;
    }

    public static void create(List<File> images, File output, String pageSize,
                              String orientation, int marginPt, String quality,
                              Progress progress) throws IOException {
        create(images,output,pageSize,orientation,marginPt,quality,progress,false);
    }

    /** Input consists exclusively of JPEGs rendered into sRGB by ScannerEngine. */
    static void createScans(List<File> images,File output,String pageSize,Progress progress) throws IOException {
        create(images,output,pageSize,"auto",0,"original",progress,true);
    }

    private static void create(List<File> images, File output, String pageSize, String orientation,
                               int marginPt,String quality,Progress progress,boolean scanned) throws IOException {
        if (images.isEmpty() || images.size() > 1000) throw new IOException("Choose 1 to 1,000 images.");
        if (output.length() != 0 || images.contains(output)) throw new IOException("Choose a new output file.");
        if (marginPt < 0 || marginPt > 144) throw new IOException("Use margins from 0 to 144 points.");
        int jpegQuality;
        switch (quality.toLowerCase(java.util.Locale.ROOT)) {
            case "original": jpegQuality = 0; break;
            case "high": jpegQuality = 93; break;
            case "medium": jpegQuality = 82; break;
            case "low": jpegQuality = 64; break;
            default: throw new IOException("Unknown image quality.");
        }
        boolean complete = false;
        try {
            MemoryUsageSetting memory = MemoryUsageSetting.setupTempFileOnly(512L << 20).setTempDir(output.getAbsoluteFile().getParentFile());
            try (PDDocument doc = new PDDocument(memory)) {
                int done = 0;
                for (File file : images) {
                    checkCancelled();
                    if (progress != null) progress.update(done, images.size());
                    addPage(doc, file, pageSize, orientation, marginPt, jpegQuality, scanned);
                    done++;
                }
                checkCancelled();
                doc.save(output);
                checkCancelled();
                if (progress != null) progress.update(done, images.size());
            }
            complete = true;
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new IOException("This image could not be converted.", e);
        } catch (OutOfMemoryError e) {
            throw new IOException("There is not enough memory for this image. Choose a smaller image or lower quality.", e);
        } finally {
            if (!complete) output.delete();
        }
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Conversion cancelled.");
    }

    private static BitmapFactory.Options bounds(File file) throws IOException {
        BitmapFactory.Options info = new BitmapFactory.Options();
        info.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), info);
        if (info.outWidth <= 0 || info.outHeight <= 0 || info.outWidth > 65535 || info.outHeight > 65535
                || (long)info.outWidth * info.outHeight > 200_000_000L) {
            throw new IOException("The image is unreadable, unsupported or exceeds 200 megapixels.");
        }
        return info;
    }

    private static int orientation(File file) {
        try {
            ExifInterface exif = new ExifInterface(file.getAbsolutePath());
            int value = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
            return value >= 1 && value <= 8 ? value : 1;
        } catch (IOException ignored) {
            return 1; // Formats without EXIF have their stored orientation.
        }
    }

    /** Inspect the JPEG header only. Profiled and uncommon encodings use the colour-managed decoder. */
    private static int directJpegComponents(File file, BitmapFactory.Options info, boolean scanned) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (in.length() < 4 || in.readUnsignedShort() != 0xffd8) return 0;
            in.seek(in.length() - 2);
            if (in.readUnsignedShort() != 0xffd9) return 0;
            in.seek(2);
            int components = 0;
            for (int segments = 0; segments < 4096; segments++) {
                if (in.read() != 255) return 0;
                int tag;
                do { tag = in.read(); } while (tag == 255);
                if (tag == 0xda) return components;
                if (tag < 0 || tag == 0xd9) return 0;
                int length = in.readUnsignedShort();
                long end = in.getFilePointer() + length - 2;
                if (length < 2 || end > in.length()) return 0;
                if ((!scanned && tag == 0xe2) || tag == 0xee) return 0;
                if (tag == 0xc0 || tag == 0xc1 || tag == 0xc2) {
                    if (length < 8 || in.readUnsignedByte() != 8 || in.readUnsignedShort() != info.outHeight
                            || in.readUnsignedShort() != info.outWidth) return 0;
                    components = in.readUnsignedByte();
                    if (components != 1 && components != 3) return 0;
                }
                in.seek(end);
            }
            return 0;
        }
    }

    private static void addPage(PDDocument doc, File file, String size, String orientation,
                                int margin, int jpegQuality, boolean scanned) throws IOException {
        BitmapFactory.Options info = bounds(file);
        int exif = orientation(file);
        int width = info.outWidth;
        int height = info.outHeight;
        int components = jpegQuality == 0 && "image/jpeg".equals(info.outMimeType)
                ? directJpegComponents(file, info, scanned) : 0;
        PDImageXObject image = new PDImageXObject(doc);
        image.setBitsPerComponent(8);
        image.setColorSpace(components == 1 ? PDDeviceGray.INSTANCE : PDDeviceRGB.INSTANCE);
        if (components > 0) {
            image.setWidth(width);
            image.setHeight(height);
            image.getCOSObject().setItem(COSName.FILTER, COSName.DCT_DECODE);
            try (FileInputStream in = new FileInputStream(file);
                 OutputStream out = image.getCOSObject().createRawOutputStream()) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    checkCancelled();
                    out.write(buffer, 0, count);
                }
            }
        } else {
            int maxEdge = jpegQuality == 0 ? 65535 : jpegQuality == 93 ? 4800 : jpegQuality == 82 ? 3000 : 1600;
            int[] natural = new int[] {width, height};
            Bitmap bitmap = decode(file, info, maxEdge, jpegQuality == 0, natural);
            try {
                if (Build.VERSION.SDK_INT >= 28) {
                    // ImageDecoder already oriented the decoded pixels and header dimensions.
                    exif = 1;
                    width = natural[0];
                    height = natural[1];
                }
                writePixels(image, bitmap, jpegQuality);
            } finally {
                bitmap.recycle();
            }
        }
        boolean swap = exif >= 5;
        float naturalW = swap ? height : width;
        float naturalH = swap ? width : height;
        float[] paper = pageDimensions(size, orientation, naturalW, naturalH, margin);
        float fit = Math.min((paper[0] - margin * 2) / naturalW, (paper[1] - margin * 2) / naturalH);
        float w = naturalW * fit;
        float h = naturalH * fit;
        float x = (paper[0] - w) / 2;
        float y = (paper[1] - h) / 2;
        PDPage page = new PDPage(new PDRectangle(paper[0], paper[1]));
        doc.addPage(page);
        try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
            content.drawImage(image, placement(exif, x, y, w, h));
        }
    }

    private static float[] pageDimensions(String size, String orientation, float w, float h, int margin) throws IOException {
        float paperW;
        float paperH;
        switch (size.toLowerCase(java.util.Locale.ROOT)) {
            case "a4": paperW = PDRectangle.A4.getWidth(); paperH = PDRectangle.A4.getHeight(); break;
            case "a3": paperW = PDRectangle.A3.getWidth(); paperH = PDRectangle.A3.getHeight(); break;
            case "letter": paperW = 612; paperH = 792; break;
            case "original":
                float fit = Math.min(1f, (14400f - margin * 2) / Math.max(w, h));
                paperW = w * fit + margin * 2;
                paperH = h * fit + margin * 2;
                break;
            default: throw new IOException("Unknown paper size.");
        }
        boolean landscape;
        switch (orientation.toLowerCase(java.util.Locale.ROOT)) {
            case "auto": landscape = w > h; break;
            case "portrait": landscape = false; break;
            case "landscape": landscape = true; break;
            default: throw new IOException("Unknown page orientation.");
        }
        return landscape == (paperW > paperH) ? new float[]{paperW, paperH} : new float[]{paperH, paperW};
    }

    private static Matrix placement(int exif, float x, float y, float w, float h) {
        switch (exif) {
            case 2: return new Matrix(-w, 0, 0, h, x+w, y);
            case 3: return new Matrix(-w, 0, 0, -h, x+w, y+h);
            case 4: return new Matrix(w, 0, 0, -h, x, y+h);
            case 5: return new Matrix(0, -h, -w, 0, x+w, y+h);
            case 6: return new Matrix(0, -h, w, 0, x, y+h);
            case 7: return new Matrix(0, h, w, 0, x, y);
            case 8: return new Matrix(0, h, -w, 0, x+w, y);
            default: return new Matrix(w, 0, 0, h, x, y);
        }
    }

    private static long pixelBudget() {
        return Math.min(24_000_000L, Runtime.getRuntime().maxMemory() / 12);
    }

    private static Bitmap decode(File file, BitmapFactory.Options info, int edge,
                                 boolean original, int[] natural) throws IOException {
        long pixels = (long)info.outWidth * info.outHeight;
        if (original && pixels > pixelBudget()) throw new IOException("This image exceeds the full-resolution memory limit. Select a smaller image or a lower quality.");
        if (Build.VERSION.SDK_INT >= 28) return decodeModern(file, edge, natural);
        int sample = 1;
        while (Math.max(info.outWidth, info.outHeight) / sample > edge || pixels / ((long)sample * sample) > pixelBudget()) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = false;
        options.inSampleSize = sample;
        options.inMutable = true;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (bitmap == null) throw new IOException("Android could not decode this image format.");
        return bitmap;
    }

    @android.annotation.TargetApi(28)
    private static Bitmap decodeModern(File file, int edge, int[] natural) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
            int width = info.getSize().getWidth();
            int height = info.getSize().getHeight();
            natural[0] = width;
            natural[1] = height;
            double fit = Math.min(1, Math.min((double)edge / Math.max(width, height),
                    Math.sqrt((double)pixelBudget() / ((long)width * height))));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            decoder.setMutableRequired(true);
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
            if (fit < 1) decoder.setTargetSize(Math.max(1, (int)(width*fit)), Math.max(1, (int)(height*fit)));
        });
    }

    private static void writePixels(PDImageXObject image, Bitmap bitmap, int quality) throws IOException {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        image.setWidth(w);
        image.setHeight(h);
        if (bitmap.hasAlpha()) {
            new Canvas(bitmap).drawColor(Color.WHITE, PorterDuff.Mode.DST_OVER);
            bitmap.setHasAlpha(false);
        }
        image.getCOSObject().setItem(COSName.FILTER, quality == 0 ? COSName.FLATE_DECODE : COSName.DCT_DECODE);
        try (OutputStream raw = image.getCOSObject().createRawOutputStream()) {
            if (quality != 0) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, raw)) throw new IOException("Could not encode the image.");
                return;
            }
            try (DeflaterOutputStream compressed = new DeflaterOutputStream(raw)) {
                int[] pixels = new int[w];
                byte[] row = new byte[w * 3];
                for (int y = 0; y < h; y++) {
                    checkCancelled();
                    bitmap.getPixels(pixels, 0, w, 0, y, w, 1);
                    int i = 0;
                    for (int pixel : pixels) {
                        row[i++] = (byte)(pixel >>> 16);
                        row[i++] = (byte)(pixel >>> 8);
                        row[i++] = (byte)pixel;
                    }
                    compressed.write(row);
                }
            }
        }
    }

    public static Bitmap thumbnail(File file, int maxEdge) throws IOException {
        return orientedBitmap(file, Math.max(1, Math.min(2048, maxEdge)));
    }

    static Bitmap orientedBitmap(File file, int maxEdge) throws IOException {
        BitmapFactory.Options info = bounds(file);
        Bitmap bitmap = decode(file, info, maxEdge, false, new int[2]);
        if (Build.VERSION.SDK_INT >= 28) return bitmap;
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        switch (orientation(file)) {
            case 2: matrix.setScale(-1, 1); break;
            case 3: matrix.setRotate(180); break;
            case 4: matrix.setScale(1, -1); break;
            case 5: matrix.setRotate(90); matrix.postScale(-1, 1); break;
            case 6: matrix.setRotate(90); break;
            case 7: matrix.setRotate(-90); matrix.postScale(-1, 1); break;
            case 8: matrix.setRotate(-90); break;
            default: return bitmap;
        }
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }
}
