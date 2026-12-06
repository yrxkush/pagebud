package app.pagebud;

import android.graphics.BitmapFactory;
import java.io.*;
import java.util.BitSet;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Renders and verifies one image at a time. ZIP members are already compressed. */
final class PdfImageExport {
    private static final int PHYS = 0x70485973, IDAT = 0x49444154, IEND = 0x49454e44;

    private PdfImageExport() {}

    static String pageName(int index, boolean png) {
        return String.format(Locale.ROOT, "Page-%04d.%s", index + 1, png ? "png" : "jpg");
    }

    static void write(File source, File out, PdfToolEngine.Geometry[] geometry, BitSet pages, int dpi,
                      boolean png, int quality, boolean archive, PreviewLoader renderer,
                      PdfEngine.Progress progress) throws IOException {
        if (pages.isEmpty() || pages.length() > geometry.length || (!archive && pages.cardinality() != 1))
            throw new IOException("Choose pages within this document.");
        if ((dpi != 150 && dpi != 200 && dpi != 300) || quality < 1 || quality > 100)
            throw new IllegalArgumentException("Invalid image settings.");
        PdfEngine.destination(out, source);
        PdfToolEngine.requireSpace(out);
        File raw = File.createTempFile("raster-", png ? ".png" : ".jpg", out.getAbsoluteFile().getParentFile());
        boolean complete = false;
        int total = pages.cardinality();
        long[] sizes = archive ? new long[total] : null;
        long[] checksums = archive ? new long[total] : null;
        try {
            try (OutputStream file = PdfToolEngine.checkedOutput(out, () -> PdfEngine.check(null, 0, 0));
                 ZipOutputStream zip = archive ? new ZipOutputStream(file) : null) {
                if (zip != null) zip.setLevel(0);
                byte[] buffer = new byte[65536];
                int done = 0;
                for (int page = pages.nextSetBit(0); page >= 0; page = pages.nextSetBit(page + 1)) {
                    PdfEngine.check(progress, done, total);
                    PdfToolEngine.requireSpace(raw);
                    PdfToolEngine.Geometry g = geometry[page];
                    int width = g.pixels(g.width(), dpi), height = g.pixels(g.height(), dpi);
                    renderer.renderImage(source, page, width, height, quality, png, raw);
                    verifyImage(raw, width, height, png);
                    ZipEntry entry = zip == null ? null : new ZipEntry(pageName(page, png));
                    if (zip != null) zip.putNextEntry(entry);
                    try (DataInputStream input = new DataInputStream(new BufferedInputStream(new FileInputStream(raw)))) {
                        DataOutputStream image = new DataOutputStream(zip == null ? file : zip);
                        if (png) pngDensity(input, image, dpi, buffer);
                        else jpegDensity(input, image, dpi, buffer);
                    }
                    if (zip != null) {
                        zip.closeEntry();
                        sizes[done] = entry.getSize();
                        checksums[done] = entry.getCrc();
                    } else {
                        file.flush();
                        verifyImage(out, width, height, png);
                    }
                    done++;
                }
            }
            if (archive) {
                try (ZipFile zip = new ZipFile(out)) {
                    if (zip.size() != total) throw new IOException("Could not verify the image archive.");
                    int index = 0;
                    for (int page = pages.nextSetBit(0); page >= 0; page = pages.nextSetBit(page + 1)) {
                        PdfEngine.check(null, 0, 0);
                        ZipEntry entry = zip.getEntry(pageName(page, png));
                        if (entry == null || entry.getSize() != sizes[index] || entry.getCrc() != checksums[index])
                            throw new IOException("Could not verify the image archive.");
                        index++;
                    }
                }
            }
            PdfEngine.check(progress, total, total);
            complete = true;
        } finally {
            raw.delete();
            if (!complete) out.delete();
        }
    }

    private static void verifyImage(File file, int width, int height, boolean png) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        if (options.outWidth != width || options.outHeight != height ||
                !(png ? "image/png" : "image/jpeg").equals(options.outMimeType))
            throw new IOException("Could not verify the rendered image.");
    }

    private static void jpegDensity(DataInputStream in, DataOutputStream out, int dpi, byte[] buffer) throws IOException {
        if (in.readUnsignedShort() != 0xffd8) throw new IOException("Invalid JPEG output.");
        byte[] first = new byte[16];
        in.readFully(first);
        boolean jfif = first[0] == (byte) 0xff && first[1] == (byte) 0xe0 &&
                first[4] == 'J' && first[5] == 'F' && first[6] == 'I' && first[7] == 'F' && first[8] == 0;
        out.writeShort(0xffd8);
        if (jfif) {
            first[11] = 1;
            first[12] = (byte) (dpi >> 8);
            first[13] = (byte) dpi;
            first[14] = first[12];
            first[15] = first[13];
        } else {
            out.writeShort(0xffe0);
            out.writeShort(16);
            out.write(new byte[]{'J', 'F', 'I', 'F', 0, 1, 1, 1});
            out.writeShort(dpi);
            out.writeShort(dpi);
            out.writeShort(0);
        }
        out.write(first);
        int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
    }

    private static void pngDensity(DataInputStream in, DataOutputStream out, int dpi, byte[] buffer) throws IOException {
        long signature = in.readLong();
        if (signature != 0x89504e470d0a1a0aL) throw new IOException("Invalid PNG output.");
        out.writeLong(signature);
        boolean density = false;
        while (true) {
            int length = in.readInt(), type = in.readInt();
            if (length < 0) throw new IOException("Invalid PNG chunk.");
            if (type == PHYS) {
                in.skipBytes(length);
                in.readInt();
                continue;
            }
            if (type == IDAT && !density) {
                int perMeter = Math.round(dpi / .0254f);
                ByteArrayOutputStream chunk = new ByteArrayOutputStream(13);
                DataOutputStream fields = new DataOutputStream(chunk);
                fields.writeInt(PHYS);
                fields.writeInt(perMeter);
                fields.writeInt(perMeter);
                fields.writeByte(1);
                byte[] data = chunk.toByteArray();
                CRC32 crc = new CRC32();
                crc.update(data);
                out.writeInt(9);
                out.write(data);
                out.writeInt((int) crc.getValue());
                density = true;
            }
            out.writeInt(length);
            out.writeInt(type);
            for (int remaining = length; remaining > 0;) {
                int n = Math.min(buffer.length, remaining);
                in.readFully(buffer, 0, n);
                out.write(buffer, 0, n);
                remaining -= n;
            }
            out.writeInt(in.readInt());
            if (type == IEND) return;
        }
    }
}
