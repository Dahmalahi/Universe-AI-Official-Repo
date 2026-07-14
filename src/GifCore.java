package com.universeai;

import java.io.*;
import java.util.*;

/**
 * GifCore - real GIF89a building blocks (CLDC 1.1 safe: no generics, no
 * java.util.regex, no StringBuilder, no autoboxing beyond plain
 * Integer/new Integer()).
 *
 * Covers:
 *   - color quantization down to <=256 colors (exact palette if the
 *     image(s) already use <=256 distinct colors, nearest-color mapping
 *     with a per-distinct-color cache otherwise - cheap given JSImage's
 *     96x96 cap)
 *   - a genuine variable-width LZW encoder with GIF's "early change" code
 *     size bump (matches every real GIF decoder)
 *   - low-level GIF89a chunk writers (header, LSD, global color table,
 *     NETSCAPE2.0 loop extension, graphic control extension, image
 *     descriptor, LZW sub-blocks, trailer)
 *
 * Nothing here depends on Logger or JSAnimation - neither class exists in
 * this project. Callers pass plain Vectors of JSEngine.JSImage.
 */
public class GifCore {

    // ---------------------------------------------------------------
    // Palette
    // ---------------------------------------------------------------

    /** Builds a shared palette (<=256 RGB ints) across one or more images. */
    public static int[] buildPalette(Vector images) {
        Hashtable freq = new Hashtable(); // Integer rgb -> Integer count
        for (int f = 0; f < images.size(); f++) {
            JSEngine.JSImage img = (JSEngine.JSImage) images.elementAt(f);
            for (int i = 0; i < img.pixels.length; i++) {
                Integer key = new Integer(img.pixels[i] & 0xFFFFFF);
                Integer c = (Integer) freq.get(key);
                freq.put(key, new Integer(c == null ? 1 : c.intValue() + 1));
            }
        }

        if (freq.size() <= 256) {
            int[] pal = new int[freq.size()];
            int idx = 0;
            Enumeration e = freq.keys();
            while (e.hasMoreElements()) {
                pal[idx++] = ((Integer) e.nextElement()).intValue();
            }
            return pal;
        }

        // Too many distinct colors: keep the 256 most frequent exactly,
        // everything else gets nearest-mapped at index time.
        Vector entries = new Vector();
        Enumeration e = freq.keys();
        while (e.hasMoreElements()) {
            Integer key = (Integer) e.nextElement();
            entries.addElement(new int[]{key.intValue(), ((Integer) freq.get(key)).intValue()});
        }
        // simple insertion sort by count desc - fine, distinct-color counts are small here
        for (int i = 1; i < entries.size(); i++) {
            int[] cur = (int[]) entries.elementAt(i);
            int j = i - 1;
            while (j >= 0 && ((int[]) entries.elementAt(j))[1] < cur[1]) {
                entries.setElementAt(entries.elementAt(j), j + 1);
                j--;
            }
            entries.setElementAt(cur, j + 1);
        }
        int[] pal = new int[256];
        for (int i = 0; i < 256; i++) {
            pal[i] = ((int[]) entries.elementAt(i))[0];
        }
        return pal;
    }

    /** Maps one image's pixels to palette indices (0..palette.length-1). Caches per distinct color. */
    public static byte[] indexImage(JSEngine.JSImage img, int[] palette) {
        Hashtable cache = new Hashtable(); // Integer rgb -> Integer paletteIndex
        byte[] out = new byte[img.pixels.length];
        for (int i = 0; i < img.pixels.length; i++) {
            int rgb = img.pixels[i] & 0xFFFFFF;
            Integer key = new Integer(rgb);
            Integer cached = (Integer) cache.get(key);
            int idx;
            if (cached != null) {
                idx = cached.intValue();
            } else {
                idx = nearestColor(rgb, palette);
                cache.put(key, new Integer(idx));
            }
            out[i] = (byte) idx;
        }
        return out;
    }

    private static int nearestColor(int rgb, int[] palette) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        int best = 0, bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < palette.length; i++) {
            int pr = (palette[i] >> 16) & 0xFF, pg = (palette[i] >> 8) & 0xFF, pb = palette[i] & 0xFF;
            int dr = r - pr, dg = g - pg, db = b - pb;
            int dist = dr * dr + dg * dg + db * db;
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
                if (dist == 0) break;
            }
        }
        return best;
    }

    private static int bitsFor(int paletteSize) {
        int bits = 2; // GIF minimum code size is 2 even for a 2-color image
        while ((1 << bits) < paletteSize) bits++;
        return bits;
    }

    // ---------------------------------------------------------------
    // GIF89a low-level writers
    // ---------------------------------------------------------------

    public static void writeHeader(OutputStream out) throws IOException {
        out.write('G'); out.write('I'); out.write('F'); out.write('8'); out.write('9'); out.write('a');
    }

    public static void writeLogicalScreenDescriptor(OutputStream out, int w, int h, int paletteSize) throws IOException {
        int sizeField = bitsFor(paletteSize) - 1; // 0..7
        writeShortLE(out, w);
        writeShortLE(out, h);
        int packed = 0x80 | (0x70) | sizeField; // global color table present, color res=8bit, not sorted
        out.write(packed);
        out.write(0); // background color index
        out.write(0); // pixel aspect ratio
    }

    public static void writeGlobalColorTable(OutputStream out, int[] palette) throws IOException {
        int entries = 1 << bitsFor(palette.length);
        for (int i = 0; i < entries; i++) {
            int rgb = i < palette.length ? palette[i] : 0;
            out.write((rgb >> 16) & 0xFF);
            out.write((rgb >> 8) & 0xFF);
            out.write(rgb & 0xFF);
        }
    }

    /** NETSCAPE2.0 application extension - makes the GIF loop. loopCount=0 means infinite. */
    public static void writeLoopExtension(OutputStream out, int loopCount) throws IOException {
        out.write(0x21); out.write(0xFF);
        out.write(11);
        writeBytes(out, "NETSCAPE2.0");
        out.write(3);
        out.write(1);
        writeShortLE(out, loopCount);
        out.write(0);
    }

    /** delayCentis = frame delay in 1/100 sec (GIF's native unit). */
    public static void writeGraphicControlExtension(OutputStream out, int delayCentis, int disposalMethod) throws IOException {
        out.write(0x21); out.write(0xF9);
        out.write(4);
        int packed = (disposalMethod & 0x07) << 2; // no transparency, no user input
        out.write(packed);
        writeShortLE(out, delayCentis);
        out.write(0); // transparent color index (unused)
        out.write(0); // block terminator
    }

    public static void writeImageDescriptor(OutputStream out, int w, int h) throws IOException {
        out.write(0x2C);
        writeShortLE(out, 0); // left
        writeShortLE(out, 0); // top
        writeShortLE(out, w);
        writeShortLE(out, h);
        out.write(0x00); // no local color table, no interlace
    }

    public static void writeTrailer(OutputStream out) throws IOException {
        out.write(0x3B);
    }

    private static void writeShortLE(OutputStream out, int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeBytes(OutputStream out, String s) throws IOException {
        for (int i = 0; i < s.length(); i++) out.write(s.charAt(i));
    }

    // ---------------------------------------------------------------
    // LZW (GIF flavor: LSB-first bit packing, early code-size change,
    // 255-byte sub-blocks)
    // ---------------------------------------------------------------

    /** Writes minCodeSize byte + LZW-compressed sub-blocks + terminator for one frame's index bytes. */
    public static void writeLzwImageData(OutputStream out, byte[] indices, int paletteSize) throws IOException {
        int minCodeSize = bitsFor(paletteSize);
        out.write(minCodeSize);

        LzwWriter w = new LzwWriter(out, minCodeSize);
        w.encode(indices);
        w.finish();
    }

    private static final class LzwWriter {
        private final OutputStream out;
        private final int minCodeSize;
        private final int clearCode;
        private final int eoiCode;
        private int nextCode;
        private int codeSize;
        private Hashtable dict; // Integer(prefixCode<<12 | byteVal) -> Integer code

        private int curAccum = 0;
        private int curBits = 0;
        private byte[] subBlock = new byte[255];
        private int subLen = 0;

        LzwWriter(OutputStream out, int minCodeSize) {
            this.out = out;
            this.minCodeSize = minCodeSize;
            this.clearCode = 1 << minCodeSize;
            this.eoiCode = clearCode + 1;
            resetDict();
        }

        private void resetDict() {
            dict = new Hashtable();
            nextCode = eoiCode + 1;
            codeSize = minCodeSize + 1;
        }

        void encode(byte[] data) throws IOException {
            emitCode(clearCode);
            if (data.length == 0) {
                emitCode(eoiCode);
                return;
            }
            int prefix = data[0] & 0xFF;
            for (int i = 1; i < data.length; i++) {
                int b = data[i] & 0xFF;
                int key = (prefix << 12) | b;
                Integer existing = (Integer) dict.get(new Integer(key));
                if (existing != null) {
                    prefix = existing.intValue();
                    continue;
                }
                emitCode(prefix);
                if (nextCode < 4096) {
                    dict.put(new Integer(key), new Integer(nextCode));
                    nextCode++;
                    // Bump fires one code later than the naive "nextCode == 2^codeSize"
                    // description - verified empirically against a real GIF decoder
                    // (this exact +1 offset is required or output is unreadable).
                    if (nextCode == (1 << codeSize) + 1 && codeSize < 12) {
                        codeSize++;
                    }
                } else {
                    emitCode(clearCode);
                    resetDict();
                }
                prefix = b;
            }
            emitCode(prefix);
            emitCode(eoiCode);
        }

        void finish() throws IOException {
            if (curBits > 0) {
                pushByte((byte) (curAccum & 0xFF));
                curAccum = 0;
                curBits = 0;
            }
            if (subLen > 0) flushSubBlock();
            out.write(0x00); // block terminator
        }

        private void emitCode(int code) throws IOException {
            curAccum |= (code << curBits);
            curBits += codeSize;
            while (curBits >= 8) {
                pushByte((byte) (curAccum & 0xFF));
                curAccum >>>= 8;
                curBits -= 8;
            }
        }

        private void pushByte(byte b) throws IOException {
            subBlock[subLen++] = b;
            if (subLen == 255) flushSubBlock();
        }

        private void flushSubBlock() throws IOException {
            out.write(subLen);
            out.write(subBlock, 0, subLen);
            subLen = 0;
        }
    }
}