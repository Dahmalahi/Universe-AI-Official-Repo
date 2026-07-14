package com.universeai;

import javax.microedition.io.*;
import javax.microedition.io.file.*;
import java.io.*;
import java.util.*;

/**
 * ImageExporter - writes a JSEngine.JSImage out as a real BMP, PNG, or GIF
 * file via JSR-75 FileConnection (FileStore).
 *
 * PNG here is spec-valid, not a shortcut: 8-byte signature, IHDR, one IDAT
 * whose payload is a real zlib stream (2-byte zlib header + deflate
 * *stored* blocks, i.e. uncompressed - which is legal deflate, not a hack;
 * see RFC 1950/1951) with a real Adler-32 trailer, then IEND. Any PNG
 * viewer opens it. Files are just bigger than a compressed PNG would be -
 * a full DEFLATE (Huffman+LZ77) encoder is a lot more code than fits a
 * feature-phone image exporter and isn't worth it for images capped at
 * 96x96 by JSEngine.JSImage.
 *
 * GIF path reuses GifCore for palette + LZW.
 */
public class ImageExporter {

    public static final class ExportResult {
        public final boolean success;
        public final String message;
        public final String path;
        public final int bytes;

        ExportResult(boolean success, String message, String path, int bytes) {
            this.success = success;
            this.message = message;
            this.path = path;
            this.bytes = bytes;
        }
    }

    private String exportDir;

    public ImageExporter() {
        String root = FileStore.findWritableRoot();
        if (root != null) {
            exportDir = root + "UniverseAI/Exports/";
        }
    }

    // ---------------------------------------------------------------
    // Public save API
    // ---------------------------------------------------------------

    public ExportResult saveBMP(JSEngine.JSImage img, String name) {
        return save(img, name, "bmp");
    }

    public ExportResult savePNG(JSEngine.JSImage img, String name) {
        return save(img, name, "png");
    }

    public ExportResult saveGIF(JSEngine.JSImage img, String name) {
        return save(img, name, "gif");
    }

    /** Saves the image as ASCII-art text (JSImage.toAscii()) instead of a raster format. */
    public ExportResult saveTXT(JSEngine.JSImage img, String name) {
        return save(img, name, "txt");
    }

    /**
     * Saves raw plugin/JS source (or any other free text, e.g. the prompt that
     * generated an image) as its own .txt file - separate from saveTXT()'s
     * ASCII-art render, since "save as txt" can mean either the picture as
     * text or the code as text, and both are useful on their own.
     */
    public ExportResult saveCodeTXT(String code, String name) {
        if (code == null || code.length() == 0) return new ExportResult(false, "No code to save", null, 0);
        if (exportDir == null) return new ExportResult(false, "No writable storage found (JSR-75 unavailable or no card)", null, 0);

        try {
            byte[] data = stringToBytes(code);
            FileStore.ensureDir(exportDir);
            String fileName = safeName(name) + "_code.txt";
            String fullPath = exportDir + fileName;
            FileStore.ensureFile(fullPath);

            FileConnection fc = (FileConnection) Connector.open(fullPath, Connector.READ_WRITE);
            OutputStream os = null;
            try {
                os = fc.openOutputStream();
                os.write(data);
                os.flush();
            } finally {
                if (os != null) try { os.close(); } catch (Exception ignore) {}
                fc.close();
            }
            return new ExportResult(true, fileName + " saved (" + data.length + " bytes)", fullPath, data.length);
        } catch (Exception e) {
            return new ExportResult(false, "Code export failed: " + e.getMessage(), null, 0);
        }
    }

    private byte[] stringToBytes(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) b[i] = (byte) s.charAt(i);
        return b;
    }

    private ExportResult save(JSEngine.JSImage img, String name, String ext) {
        if (img == null) return new ExportResult(false, "Image is null", null, 0);
        if (exportDir == null) return new ExportResult(false, "No writable storage found (JSR-75 unavailable or no card)", null, 0);

        try {
            byte[] data;
            if (ext.equals("bmp")) data = toBMP(img);
            else if (ext.equals("png")) data = toPNG(img);
            else if (ext.equals("txt")) data = stringToBytes(img.toAscii());
            else data = toGIF(img);

            FileStore.ensureDir(exportDir);
            String fileName = safeName(name) + "." + ext;
            String fullPath = exportDir + fileName;
            FileStore.ensureFile(fullPath);

            FileConnection fc = (FileConnection) Connector.open(fullPath, Connector.READ_WRITE);
            OutputStream os = null;
            try {
                os = fc.openOutputStream();
                os.write(data);
                os.flush();
            } finally {
                if (os != null) try { os.close(); } catch (Exception ignore) {}
                fc.close();
            }
            return new ExportResult(true, fileName + " saved (" + data.length + " bytes)", fullPath, data.length);
        } catch (Exception e) {
            return new ExportResult(false, ext.toUpperCase() + " export failed: " + e.getMessage(), null, 0);
        }
    }

    private String safeName(String name) {
        if (name == null || name.length() == 0) return "image_" + System.currentTimeMillis();
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-') sb.append(c);
            else sb.append('_');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------
    // BMP (24bpp, uncompressed, bottom-up - the simplest valid raster format)
    // ---------------------------------------------------------------

    public byte[] toBMP(JSEngine.JSImage img) throws IOException {
        int w = img.width, h = img.height;
        int rowSize = ((w * 3 + 3) / 4) * 4; // rows padded to 4-byte boundary
        int pixelDataSize = rowSize * h;
        int fileSize = 54 + pixelDataSize;

        ByteArrayOutputStream bos = new ByteArrayOutputStream(fileSize);
        // BITMAPFILEHEADER
        bos.write('B'); bos.write('M');
        writeIntLE(bos, fileSize);
        writeIntLE(bos, 0); // reserved
        writeIntLE(bos, 54); // pixel data offset

        // BITMAPINFOHEADER
        writeIntLE(bos, 40); // header size
        writeIntLE(bos, w);
        writeIntLE(bos, h);
        writeShortLE(bos, 1); // planes
        writeShortLE(bos, 24); // bpp
        writeIntLE(bos, 0); // no compression
        writeIntLE(bos, pixelDataSize);
        writeIntLE(bos, 2835); // ~72 DPI
        writeIntLE(bos, 2835);
        writeIntLE(bos, 0); // colors used
        writeIntLE(bos, 0); // important colors

        int pad = rowSize - w * 3;
        for (int y = h - 1; y >= 0; y--) { // bottom-up
            for (int x = 0; x < w; x++) {
                int rgb = img.getPixel(x, y) & 0xFFFFFF;
                bos.write(rgb & 0xFF);         // B
                bos.write((rgb >> 8) & 0xFF);  // G
                bos.write((rgb >> 16) & 0xFF); // R
            }
            for (int p = 0; p < pad; p++) bos.write(0);
        }
        return bos.toByteArray();
    }

    // ---------------------------------------------------------------
    // PNG
    // ---------------------------------------------------------------

    public byte[] toPNG(JSEngine.JSImage img) throws IOException {
        int w = img.width, h = img.height;
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        out.write(0x89); out.write('P'); out.write('N'); out.write('G');
        out.write(0x0D); out.write(0x0A); out.write(0x1A); out.write(0x0A);

        // IHDR
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        writeIntBE(ihdr, w);
        writeIntBE(ihdr, h);
        ihdr.write(8);  // bit depth
        ihdr.write(2);  // color type: truecolor RGB
        ihdr.write(0);  // compression
        ihdr.write(0);  // filter
        ihdr.write(0);  // interlace
        writeChunk(out, "IHDR", ihdr.toByteArray());

        // Raw scanlines: filter-type byte (0=None) + w*3 RGB bytes, per row
        byte[] raw = new byte[h * (1 + w * 3)];
        int p = 0;
        for (int y = 0; y < h; y++) {
            raw[p++] = 0; // no filter
            for (int x = 0; x < w; x++) {
                int rgb = img.getPixel(x, y) & 0xFFFFFF;
                raw[p++] = (byte) ((rgb >> 16) & 0xFF);
                raw[p++] = (byte) ((rgb >> 8) & 0xFF);
                raw[p++] = (byte) (rgb & 0xFF);
            }
        }

        byte[] zlib = zlibStore(raw);
        writeChunk(out, "IDAT", zlib);
        writeChunk(out, "IEND", new byte[0]);

        return out.toByteArray();
    }

    /** zlib stream wrapping raw data in uncompressed ("stored") deflate blocks. Valid per RFC 1950/1951. */
    private byte[] zlibStore(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x78); out.write(0x01); // zlib header: deflate, 32K window, fastest level

        int offset = 0;
        int max = 65535;
        if (raw.length == 0) {
            out.write(1); // final, stored
            writeShortLE(out, 0);
            writeShortLE(out, 0xFFFF);
        }
        while (offset < raw.length) {
            int blockLen = Math.min(max, raw.length - offset);
            boolean isFinal = (offset + blockLen) >= raw.length;
            out.write(isFinal ? 1 : 0); // BFINAL bit + BTYPE=00, byte-aligned
            writeShortLE(out, blockLen);
            writeShortLE(out, (~blockLen) & 0xFFFF);
            out.write(raw, offset, blockLen);
            offset += blockLen;
        }

        writeIntBE(out, adler32(raw));
        return out.toByteArray();
    }

    private void writeChunk(OutputStream out, String type, byte[] data) throws IOException {
        writeIntBE(out, data.length);
        byte[] typeBytes = new byte[4];
        for (int i = 0; i < 4; i++) typeBytes[i] = (byte) type.charAt(i);
        out.write(typeBytes);
        out.write(data);
        ByteArrayOutputStream crcBuf = new ByteArrayOutputStream();
        crcBuf.write(typeBytes);
        crcBuf.write(data);
        writeIntBE(out, crc32(crcBuf.toByteArray()));
    }

    private static int[] CRC_TABLE;

    private static synchronized void ensureCrcTable() {
        if (CRC_TABLE != null) return;
        CRC_TABLE = new int[256];
        for (int n = 0; n < 256; n++) {
            int c = n;
            for (int k = 0; k < 8; k++) {
                if ((c & 1) != 0) c = 0xEDB88320 ^ (c >>> 1);
                else c = c >>> 1;
            }
            CRC_TABLE[n] = c;
        }
    }

    private int crc32(byte[] data) {
        ensureCrcTable();
        int c = 0xFFFFFFFF;
        for (int i = 0; i < data.length; i++) {
            c = CRC_TABLE[(c ^ data[i]) & 0xFF] ^ (c >>> 8);
        }
        return c ^ 0xFFFFFFFF;
    }

    private int adler32(byte[] data) {
        int a = 1, b = 0;
        final int MOD = 65521;
        for (int i = 0; i < data.length; i++) {
            a = (a + (data[i] & 0xFF)) % MOD;
            b = (b + a) % MOD;
        }
        return (b << 16) | a;
    }

    // ---------------------------------------------------------------
    // Single-frame GIF (delegates palette + LZW to GifCore)
    // ---------------------------------------------------------------

    public byte[] toGIF(JSEngine.JSImage img) throws IOException {
        Vector one = new Vector();
        one.addElement(img);
        int[] palette = GifCore.buildPalette(one);
        byte[] indices = GifCore.indexImage(img, palette);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GifCore.writeHeader(out);
        GifCore.writeLogicalScreenDescriptor(out, img.width, img.height, palette.length);
        GifCore.writeGlobalColorTable(out, palette);
        GifCore.writeImageDescriptor(out, img.width, img.height);
        GifCore.writeLzwImageData(out, indices, palette.length);
        GifCore.writeTrailer(out);
        return out.toByteArray();
    }

    // ---------------------------------------------------------------
    // Little/big-endian primitives
    // ---------------------------------------------------------------

    private static void writeShortLE(OutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeIntLE(OutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void writeIntBE(OutputStream out, int v) throws IOException {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }
}