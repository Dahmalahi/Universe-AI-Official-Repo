package com.universeai;

import javax.microedition.io.*;
import javax.microedition.io.file.*;
import java.io.*;
import java.util.*;

/**
 * AnimatedGifExporter - real animated GIF89a from a sequence of
 * JSEngine.JSImage frames. This is the honest "video export" for this
 * project: CLDC 1.1 has no realistic path to actual MP4/H.264 (no usable
 * float/DCT/entropy-coding budget on a feature phone, no codec library),
 * but animated GIF is a real, universally-playable format that a pure
 * Java LZW encoder can produce correctly.
 *
 * Builds ONE shared global color table across all frames (simpler and
 * smaller than per-frame local tables, and plenty for JSImage's 96x96
 * pixel-art scale) then writes each frame with its own Graphic Control
 * Extension (per-frame delay) and Image Descriptor.
 *
 * If you later add a real JSAnimation class to JSEngine.java with
 * getAllFrames()/getDelay(i), just adapt exportAnimatedGif's call site -
 * this method only needs a Vector of JSImage and a matching Vector of
 * per-frame delays (or a single fixed delay).
 */
public class AnimatedGifExporter {

    /** Keep this modest: nearest-color mapping cost and file size both scale with frame count. */
    public static final int MAX_FRAMES = 120;

    public static final class ExportResult {
        public final boolean success;
        public final String message;
        public final String path;
        public final int bytes;
        public final int frameCount;

        ExportResult(boolean success, String message, String path, int bytes, int frameCount) {
            this.success = success;
            this.message = message;
            this.path = path;
            this.bytes = bytes;
            this.frameCount = frameCount;
        }
    }

    private String exportDir;

    public AnimatedGifExporter() {
        String root = FileStore.findWritableRoot();
        if (root != null) {
            exportDir = root + "UniverseAI/Exports/";
        }
    }

    /** Every frame shown for the same duration. */
    public ExportResult export(Vector frames, String name, int delayMs, boolean loop) {
        return export(frames, null, name, delayMs, loop);
    }

    /**
     * @param frames    Vector of JSEngine.JSImage, all frames should share the same width/height
     * @param delaysMs  optional Vector of Integer, one per frame (overrides delayMs if provided)
     * @param name      output filename, without extension
     * @param delayMs   fallback per-frame delay in milliseconds if delaysMs is null
     * @param loop      true = loop forever (NETSCAPE2.0, loop count 0)
     */
    public ExportResult export(Vector frames, Vector delaysMs, String name, int delayMs, boolean loop) {
        if (frames == null || frames.size() == 0) {
            return new ExportResult(false, "No frames to export", null, 0, 0);
        }
        if (exportDir == null) {
            return new ExportResult(false, "No writable storage found (JSR-75 unavailable or no card)", null, 0, 0);
        }

        int frameCount = Math.min(frames.size(), MAX_FRAMES);

        // Validate frames up front so a bad frame (null from a failed capture,
        // wrong type, zero/negative size, or a size mismatch against the first
        // frame) produces one clear message naming the offending index instead
        // of a deep NullPointerException from inside GifCore that gets
        // swallowed into "Animated GIF export failed: null".
        Object firstObj = frames.elementAt(0);
        if (!(firstObj instanceof JSEngine.JSImage)) {
            return new ExportResult(false, "Frame 0 is not an image", null, 0, 0);
        }
        JSEngine.JSImage first = (JSEngine.JSImage) firstObj;
        int w = first.width, h = first.height;
        if (w <= 0 || h <= 0) {
            return new ExportResult(false, "Frame 0 has invalid size (" + w + "x" + h + ")", null, 0, 0);
        }
        for (int i = 1; i < frameCount; i++) {
            Object o = frames.elementAt(i);
            if (o == null) {
                return new ExportResult(false, "Frame " + i + " is missing (null) - capture may have failed mid-sequence", null, 0, 0);
            }
            if (!(o instanceof JSEngine.JSImage)) {
                return new ExportResult(false, "Frame " + i + " is not an image", null, 0, 0);
            }
            JSEngine.JSImage f = (JSEngine.JSImage) o;
            if (f.width != w || f.height != h) {
                return new ExportResult(false, "Frame " + i + " size " + f.width + "x" + f.height
                        + " does not match frame 0 size " + w + "x" + h, null, 0, 0);
            }
        }

        try {
            Vector used = frames;
            if (frames.size() > MAX_FRAMES) {
                used = new Vector();
                for (int i = 0; i < MAX_FRAMES; i++) used.addElement(frames.elementAt(i));
            }

            int[] palette = GifCore.buildPalette(used);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            GifCore.writeHeader(out);
            GifCore.writeLogicalScreenDescriptor(out, w, h, palette.length);
            GifCore.writeGlobalColorTable(out, palette);
            if (loop) {
                GifCore.writeLoopExtension(out, 0); // 0 = infinite
            }

            for (int i = 0; i < frameCount; i++) {
                JSEngine.JSImage frame = (JSEngine.JSImage) used.elementAt(i);
                int centis;
                if (delaysMs != null && i < delaysMs.size()) {
                    centis = ((Integer) delaysMs.elementAt(i)).intValue() / 10;
                } else {
                    centis = delayMs / 10;
                }
                if (centis < 2) centis = 2; // most viewers treat <20ms as ~unthrottled; keep it sane

                GifCore.writeGraphicControlExtension(out, centis, 1); // disposal=1 (do not dispose)
                GifCore.writeImageDescriptor(out, frame.width, frame.height);
                byte[] indices = GifCore.indexImage(frame, palette);
                GifCore.writeLzwImageData(out, indices, palette.length);
            }

            GifCore.writeTrailer(out);
            byte[] data = out.toByteArray();

            FileStore.ensureDir(exportDir);
            String fileName = safeName(name) + ".gif";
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

            String note = frames.size() > MAX_FRAMES
                ? " (" + frameCount + " of " + frames.size() + " frames - capped for size/CPU)"
                : " (" + frameCount + " frames)";
            return new ExportResult(true, fileName + " saved (" + data.length + " bytes)" + note, fullPath, data.length, frameCount);

        } catch (Exception e) {
            return new ExportResult(false, "Animated GIF export failed: " + e.getMessage(), null, 0, 0);
        }
    }

    private String safeName(String name) {
        if (name == null || name.length() == 0) return "anim_" + System.currentTimeMillis();
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-') sb.append(c);
            else sb.append('_');
        }
        return sb.toString();
    }
}