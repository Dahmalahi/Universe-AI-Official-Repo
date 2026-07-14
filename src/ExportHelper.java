package com.universeai;

import java.util.*;

/**
 * ExportHelper - bridges PluginManager's "media" plugin frame protocol
 * (execute(command, "<frame> <totalFrames>") -> AIResult.imageData) to
 * ImageExporter / AnimatedGifExporter. No JSAnimation class exists or is
 * needed: a Vector<JSImage> is the only "animation" object this project has.
 */
public class ExportHelper {

    public interface ExportCallback {
        void onResult(AnimatedGifExporter.ExportResult result);
    }

    private final AIManager aiManager;
    private final ImageExporter imageExporter;
    private final AnimatedGifExporter gifExporter;

    public ExportHelper(AIManager aiManager) {
        this.aiManager = aiManager;
        this.imageExporter = new ImageExporter();
        this.gifExporter = new AnimatedGifExporter();
    }

    // ---------------------------------------------------------------
    // Single image export - just delegates, kept here for one call-site
    // ---------------------------------------------------------------

    public ImageExporter.ExportResult exportImage(JSEngine.JSImage img, String name, String format) {
        if ("png".equals(format)) return imageExporter.savePNG(img, name);
        if ("gif".equals(format)) return imageExporter.saveGIF(img, name);
        if ("txt".equals(format)) return imageExporter.saveTXT(img, name);
        return imageExporter.saveBMP(img, name);
    }

    /** Saves raw JS source as its own .txt file - the "save code" option, separate from the image itself. */
    public ImageExporter.ExportResult exportCode(String code, String name) {
        return imageExporter.saveCodeTXT(code, name);
    }

    // ---------------------------------------------------------------
    // "Video" = capture N frames from a media plugin, encode as animated GIF
    // ---------------------------------------------------------------

    /**
     * Runs command with "<i> <totalFrames>" for i in [0, totalFrames), collects
     * each returned JSImage, then writes one animated GIF. Synchronous - each
     * frame both re-runs plugin JS and gets nearest-color mapped for GIF, so
     * prefer exportPluginAnimationAsync from a UI thread for anything past a
     * couple dozen frames.
     */
    public AnimatedGifExporter.ExportResult exportPluginAnimation(
            String command, int totalFrames, int delayMs, boolean loop, String name) {

        totalFrames = Math.min(totalFrames, AnimatedGifExporter.MAX_FRAMES);
        Vector frames = new Vector();

        for (int i = 0; i < totalFrames; i++) {
            AIResult r = aiManager.getPluginManager().execute(command, i + " " + totalFrames);
            if (r == null || r.imageData == null) {
                // Plugin stopped producing frames early - export what we got.
                break;
            }
            // AIResult only carries the ImageCodec-encoded hex string + an
            // lcdui Image, not a JSImage - decode back into pixels ourselves.
            ImageCodec.Decoded d = ImageCodec.decode(r.imageData);
            if (d == null) break;
            JSEngine.JSImage frame = new JSEngine.JSImage(d.width, d.height);
            for (int y = 0; y < d.height; y++) {
                for (int x = 0; x < d.width; x++) {
                    frame.setPixel(x, y, d.argb[y * d.width + x] & 0xFFFFFF);
                }
            }
            frames.addElement(frame);
        }

        if (frames.size() == 0) {
            return new AnimatedGifExporter.ExportResult(false,
                "Plugin '" + command + "' returned no frames", null, 0, 0);
        }

        return gifExporter.export(frames, name, delayMs, loop);
    }

    /**
     * Same as exportPluginAnimation but runs on a background Thread and fires
     * callback from that thread - same shape as AIManager.processAsync, so
     * callers (e.g. ExportScreen) follow the pattern already used everywhere
     * else in this codebase. The callback runs off the UI thread; callers
     * that touch a Canvas from it should stick to repaint()/Alert, which is
     * how ChatScreen's own async callback already behaves.
     */
    public void exportPluginAnimationAsync(final String command, final int totalFrames,
            final int delayMs, final boolean loop, final String name, final ExportCallback callback) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                AnimatedGifExporter.ExportResult result =
                    exportPluginAnimation(command, totalFrames, delayMs, loop, name);
                callback.onResult(result);
            }
        });
        t.start();
    }
}
