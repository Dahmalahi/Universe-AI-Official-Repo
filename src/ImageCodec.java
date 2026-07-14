package com.universeai;

import javax.microedition.lcdui.Image;

/**
 * Encodes/decodes pixel images to/from a compact hex text format so they can be
 * persisted through Storage (which is String-only, RMS-backed) and turned into
 * real on-screen javax.microedition.lcdui.Image objects.
 *
 * Text format: "<width>x<height>:<hex>" where hex is width*height*6 hex chars -
 * 6 hex chars (RRGGBB) per pixel, row-major, no separators. Fixed-width fields
 * keep parsing trivial on CLDC (no CSV/JSON parser needed).
 */
public class ImageCodec {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    /** JSImage (from a plugin's pixel drawing) -> persistable text. */
    public static String encode(JSEngine.JSImage img) {
        StringBuffer sb = new StringBuffer();
        sb.append(img.width).append('x').append(img.height).append(':');
        for (int i = 0; i < img.pixels.length; i++) {
            int c = img.pixels[i] & 0xFFFFFF;
            sb.append(HEX[(c >> 20) & 0xF]).append(HEX[(c >> 16) & 0xF]);
            sb.append(HEX[(c >> 12) & 0xF]).append(HEX[(c >> 8) & 0xF]);
            sb.append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
        }
        return sb.toString();
    }

    /** Raw decode result: dimensions + opaque ARGB buffer ready for Image.createRGBImage. */
    public static class Decoded {
        public int width, height;
        public int[] argb;
    }

    /** Persisted text -> raw pixel data. Returns null on any malformed input. */
    public static Decoded decode(String s) {
        try {
            int xIdx = s.indexOf('x');
            int colonIdx = s.indexOf(':');
            if (xIdx < 0 || colonIdx < 0 || colonIdx < xIdx) {
                return null;
            }
            int w = Integer.parseInt(s.substring(0, xIdx));
            int h = Integer.parseInt(s.substring(xIdx + 1, colonIdx));
            String hex = s.substring(colonIdx + 1);
            int count = w * h;
            if (w <= 0 || h <= 0 || hex.length() < count * 6) {
                return null;
            }
            int[] argb = new int[count];
            for (int i = 0; i < count; i++) {
                int base = i * 6;
                argb[i] = 0xFF000000 | hexToInt(hex, base, 6);
            }
            Decoded d = new Decoded();
            d.width = w;
            d.height = h;
            d.argb = argb;
            return d;
        } catch (Exception e) {
            return null;
        }
    }

    private static int hexToInt(String hex, int start, int len) {
        int v = 0;
        for (int i = 0; i < len; i++) {
            v = (v << 4) | hexDigit(hex.charAt(start + i));
        }
        return v;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        return 0;
    }

    /** Builds a real, on-screen MIDP Image straight from a freshly-drawn JSImage. */
    public static Image toImage(JSEngine.JSImage img) {
        int[] argb = new int[img.pixels.length];
        for (int i = 0; i < img.pixels.length; i++) {
            argb[i] = 0xFF000000 | (img.pixels[i] & 0xFFFFFF);
        }
        return Image.createRGBImage(argb, img.width, img.height, false);
    }

    /** Rebuilds a real MIDP Image from a previously-decoded persisted record. */
    public static Image toImage(Decoded d) {
        if (d == null) {
            return null;
        }
        return Image.createRGBImage(d.argb, d.width, d.height, false);
    }

    /**
     * Persisted text -> a real JSEngine.JSImage with pixel-level access, for
     * callers (FullScreenViewer, ExportScreen/ExportHelper) that need
     * getPixel/setPixel rather than just an on-screen Image. Returns null on
     * malformed input, same as decode().
     */
    public static JSEngine.JSImage decodeToJSImage(String s) {
        Decoded d = decode(s);
        if (d == null) {
            return null;
        }
        JSEngine.JSImage img = new JSEngine.JSImage(d.width, d.height);
        for (int y = 0; y < d.height; y++) {
            for (int x = 0; x < d.width; x++) {
                img.setPixel(x, y, d.argb[y * d.width + x] & 0xFFFFFF);
            }
        }
        return img;
    }
}
