package app.pagebud;

import com.tom_roush.pdfbox.cos.COSStream;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

/** Host adapter for platform JPEG I/O. All PDF, sampling and acceptance decisions run in PdfEngine. */
public final class CompressionChecks {
    private static final PdfEngine.JpegCodec JPEG = new PdfEngine.JpegCodec() {
        public PdfEngine.Raster decode(COSStream stream, int w, int h, int sample) throws IOException {
            ImageReader reader = ImageIO.getImageReadersByFormatName("JPEG").next();
            try (InputStream raw = stream.createRawInputStream(); ImageInputStream in = ImageIO.createImageInputStream(raw)) {
                reader.setInput(in);
                if (reader.getWidth(0) != w || reader.getHeight(0) != h) return null;
                ImageReadParam options = reader.getDefaultReadParam();
                options.setSourceSubsampling(sample,sample,0,0);
                BufferedImage image = reader.read(0,options);
                PdfEngine.Raster raster = new PdfEngine.Raster(image.getWidth(),image.getHeight());
                image.getRGB(0,0,raster.width,raster.height,raster.pixels,0,raster.width);
                return raster;
            } finally { reader.dispose(); }
        }
        public boolean encode(PdfEngine.Raster raster, int quality, File file) throws IOException {
            BufferedImage image = new BufferedImage(raster.width,raster.height,BufferedImage.TYPE_INT_RGB);
            image.setRGB(0,0,raster.width,raster.height,raster.pixels,0,raster.width);
            ImageWriter writer = ImageIO.getImageWritersByFormatName("JPEG").next();
            try (OutputStream raw = new FileOutputStream(file); ImageOutputStream out = ImageIO.createImageOutputStream(raw)) {
                writer.setOutput(out);
                ImageWriteParam options = writer.getDefaultWriteParam();
                options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                options.setCompressionQuality(quality/100f);
                writer.write(null,new IIOImage(image,null,null),options);
                return true;
            } finally { writer.dispose(); }
        }
    };

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        for (String name : new String[]{"notes","photo","text","mixed","compact","mono","duplicate"}) {
            File source = new File(dir,name+".pdf");
            byte[] original = Files.readAllBytes(source.toPath());
            for (PdfEngine.Level level : PdfEngine.Level.values()) {
                File out = new File(dir,name+"-"+level+".pdf");
                long start = System.nanoTime();
                PdfEngine.compress(source,out,level,null,JPEG);
                System.out.printf("%s %s %d %d %dms%n",name,level,source.length(),out.length(),(System.nanoTime()-start)/1000000);
                if (out.length() > source.length()) throw new AssertionError("Larger output");
                if ((name.equals("notes") || name.equals("photo")) && level == PdfEngine.Level.MEDIUM &&
                        out.length() > source.length()*.8) throw new AssertionError("No meaningful image reduction");
            }
            if (!Arrays.equals(original,Files.readAllBytes(source.toPath()))) throw new AssertionError("Changed input");
        }
    }
}
