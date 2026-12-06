package app.pagebud;

import android.graphics.Bitmap;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.os.ParcelFileDescriptor;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.cos.COSName;

import java.io.*;
import java.util.*;

/** Device regression checks. Run on Android using app_process with an app-writable directory argument. */
public class ImageChecks {
    static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static byte[] bytes(InputStream in) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = stream.read(b)) != -1) out.write(b, 0, n);
            return out.toByteArray();
        }
    }
    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        List<File> source = new ArrayList<>();
        Bitmap pic = Bitmap.createBitmap(180, 100, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 100; y++) for (int x = 0; x < 180; x++) {
            pic.setPixel(x, y, (x < 90 ? (y < 50 ? 0xffdd0000 : 0xff1133cc) : (y < 50 ? 0xff00aa33 : 0xffeeee22)));
        }
        for (int i = 1; i <= 8; i++) {
            File jpeg = new File(dir, "exif-" + i + ".jpg");
            try (OutputStream out = new FileOutputStream(jpeg)) {
                require(pic.compress(Bitmap.CompressFormat.JPEG, 96, out), "JPEG fixture");
            }
            ExifInterface exif = new ExifInterface(jpeg.getPath());
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(i));
            exif.saveAttributes();
            source.add(jpeg);
        }
        File png = new File(dir, "alpha.png");
        pic.setPixel(0, 0, 0);
        try (OutputStream out = new FileOutputStream(png)) {
            require(pic.compress(Bitmap.CompressFormat.PNG, 100, out), "PNG fixture");
        }
        source.add(png);
        pic.recycle();
        File pdf = new File(dir, "images.pdf");
        pdf.delete();
        int[] reported = { -1 };
        ImageEngine.create(source, pdf, "Original", "Auto", 0, "Original", (done, total) -> {
            require(done > reported[0] && total == 9, "Progress sequence");
            reported[0] = done;
        });
        try (PDDocument doc = PDDocument.load(pdf)) {
            require(doc.getNumberOfPages() == 9 && reported[0] == 9, "Nine image pages");
            for (int i = 0; i < 8; i++) {
                PDPage page = doc.getPage(i);
                require(page.getMediaBox().getWidth() == (i >= 4 ? 100 : 180), "Oriented page width " + i);
                PDImageXObject image = (PDImageXObject)page.getResources().getXObject(page.getResources().getXObjectNames().iterator().next());
                require(COSName.DCT_DECODE.equals(image.getCOSObject().getItem(COSName.FILTER)), "JPEG passthrough");
                require(Arrays.equals(bytes(new FileInputStream(source.get(i))), bytes(image.getCOSObject().createRawInputStream())), "JPEG stream " + i);
            }
        }
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(fd)) {
            for (int i = 0; i < 8; i++) {
                try (PdfRenderer.Page page = renderer.openPage(i)) {
                    Bitmap rendered = Bitmap.createBitmap(page.getWidth(), page.getHeight(), Bitmap.Config.ARGB_8888);
                    Bitmap expected = ImageEngine.thumbnail(source.get(i), 512);
                    require(rendered.getWidth() == expected.getWidth() && rendered.getHeight() == expected.getHeight(), "Oriented geometry " + i);
                    page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    for (int k = 0; k < 4; k++) {
                        int x = (k % 2 == 0 ? 1 : 3) * expected.getWidth() / 4;
                        int y = (k < 2 ? 1 : 3) * expected.getHeight() / 4;
                        for (int shift = 0; shift <= 16; shift += 8) {
                            int a = (expected.getPixel(x,y) >> shift) & 255;
                            int b = (rendered.getPixel(x,y) >> shift) & 255;
                            require(Math.abs(a-b) <= 8, "Rendered orientation/colour " + (i+1));
                        }
                    }
                    expected.recycle();
                    rendered.recycle();
                }
            }
        }
        for (String quality : Arrays.asList("High","Medium","Low")) {
            File small = new File(dir, quality + ".pdf");
            small.delete();
            ImageEngine.create(source.subList(7,9), small, "Letter", "Landscape", 36, quality, null);
            try (PDDocument doc = PDDocument.load(small)) {
                require(doc.getNumberOfPages() == 2 && doc.getPage(0).getMediaBox().getWidth() == 792, quality);
            }
        }
        File failed = new File(dir, "incomplete.pdf");
        failed.delete();
        try {
            ImageEngine.create(source, failed, "A4", "Auto", 0, "Original", (done, total) -> { if (done == 1) throw new InterruptedIOException(); });
            throw new AssertionError("Cancellation not observed");
        } catch (InterruptedIOException expected) {
            require(!failed.exists(), "Partial output after cancellation");
        }
        System.out.println("Image checks passed: JPEG identity; eight EXIF transforms and rendered corners; PNG; nine-page export; quality presets; margins and landscape paper; progress and cancellation.");
    }
}
