package com.universeai;

import javax.microedition.lcdui.*;
import java.util.*;

/**
 * ExportScreen - real export UI, built against this project's actual
 * Theme/UniverseAI/PluginManager/ExportHelper, not the fake Theme constants
 * and nonexistent JSAnimation from the earlier pasted MP4 code.
 *
 * Two modes, chosen by which constructor is used:
 *   - Image mode:  export one JSImage (e.g. the last chat reply's image) as
 *     BMP / PNG / GIF via ExportHelper.exportImage.
 *   - Video mode:  pick one installed "media" plugin (PluginManager.isAnimatable)
 *     and export N of its frames as one animated GIF via
 *     ExportHelper.exportPluginAnimationAsync - the real "video export" for
 *     this project, since no JSAnimation object or MP4 encoder exists or is
 *     feasible on CLDC 1.1.
 */
public class ExportScreen extends Canvas implements CommandListener {

    private static final String[] FOOTER_IMAGE_OPTIONS = {
        "fire=export up/dn=format *=view #=code back=cancel",
        "fire=export ^v=format *=view #=code",
        "fire=export"
    };
    private static final String[] FOOTER_VIDEO_OPTIONS = {
        "fire=export up/dn=plugin l/r=frames back=cancel",
        "fire=export ^v=plugin l/r=frames",
        "fire=export ^v=plugin"
    };

    private static final int DEFAULT_FRAMES = 30;
    private static final int MIN_FRAMES = 2;
    private static final int FRAME_STEP = 5;
    private static final int DEFAULT_DELAY_MS = 80;

    private final UniverseAI midlet;
    private final MainCanvas mainMenu;
    private final ExportHelper exportHelper;

    // ---- image mode state ----
    private final boolean videoMode;
    private JSEngine.JSImage image;
    private String name;
    private String sourceCode; // raw JS that generated `image`, if known - for the separate "save code as txt" option
    private final String[] imageFormats = { "png", "bmp", "gif", "txt" };
    private int formatIndex = 0;

    // ---- video mode state ----
    private Vector animatablePlugins; // Vector<Plugin>
    private int pluginIndex = 0;
    private int frameCount = DEFAULT_FRAMES;
    private boolean exporting = false;

    private final Command exportCmd, backCmd;

    /** Image export mode. */
    public ExportScreen(UniverseAI midlet, MainCanvas mainMenu, JSEngine.JSImage image, String name) {
        this(midlet, mainMenu, image, name, null);
    }

    /** Image export mode, also carrying the raw JS source that produced the image (may be null). */
    public ExportScreen(UniverseAI midlet, MainCanvas mainMenu, JSEngine.JSImage image, String name, String sourceCode) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;
        this.exportHelper = new ExportHelper(midlet.getAIManager());
        this.videoMode = false;
        this.image = image;
        this.name = (name != null && name.length() > 0) ? name : "image";
        this.sourceCode = sourceCode;

        exportCmd = new Command("Export", Command.OK, 1);
        backCmd = new Command("Back", Command.BACK, 2);
        init();
    }

    /** Video (animated GIF) export mode - lists installed "media" plugins to capture frames from. */
    public ExportScreen(UniverseAI midlet, MainCanvas mainMenu) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;
        this.exportHelper = new ExportHelper(midlet.getAIManager());
        this.videoMode = true;

        exportCmd = new Command("Export", Command.OK, 1);
        backCmd = new Command("Back", Command.BACK, 2);
        init();

        animatablePlugins = new Vector();
        Vector installed = midlet.getAIManager().getPluginManager().getInstalledPlugins();
        for (int i = 0; i < installed.size(); i++) {
            Plugin p = (Plugin) installed.elementAt(i);
            if (midlet.getAIManager().getPluginManager().isAnimatable(p.command)) {
                animatablePlugins.addElement(p);
            }
        }
    }

    private void init() {
        setFullScreenMode(true);
        addCommand(exportCmd);
        addCommand(backCmd);
        setCommandListener(this);
    }

    // ---------------------------------------------------------------
    // Paint
    // ---------------------------------------------------------------

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        // Header
        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, 32);
        g.setColor(Theme.ACCENT);
        g.setFont(Theme.monoBold());
        g.drawString(videoMode ? "Export Video (GIF)" : "Export Image", 8, 8, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 32, w, 32);

        int y = 44;
        g.setFont(Theme.mono());

        if (!videoMode) {
            y = paintImageMode(g, w, y);
        } else {
            y = paintVideoMode(g, w, y);
        }

        // Footer
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - 20, w, 20);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - 20, w, h - 20);
        g.setColor(Theme.MUTED);
        g.setFont(Theme.mono());
        String[] options = videoMode ? FOOTER_VIDEO_OPTIONS : FOOTER_IMAGE_OPTIONS;
        String footer = exporting ? "exporting..." : Theme.fitText(Theme.mono(), options, w - 8);
        g.drawString(footer, w / 2, h - 15, Graphics.TOP | Graphics.HCENTER);
    }

    private int paintImageMode(Graphics g, int w, int y) {
        // Preview
        if (image != null) {
            Image preview = ImageCodec.toImage(image);
            int px = (w - preview.getWidth()) / 2;
            g.drawImage(preview, px, y, Graphics.TOP | Graphics.LEFT);
            y += preview.getHeight() + 10;
        }

        g.setColor(Theme.MUTED);
        g.drawString(name, 8, y, Graphics.TOP | Graphics.LEFT);
        y += 18;

        for (int i = 0; i < imageFormats.length; i++) {
            boolean selected = (i == formatIndex);
            g.setColor(selected ? Theme.SELECTED_BG : Theme.BG);
            if (selected) g.fillRect(8, y - 2, w - 16, 18);
            g.setColor(selected ? Theme.ACCENT : Theme.MUTED_BRIGHT);
            g.setFont(selected ? Theme.monoBold() : Theme.mono());
            g.drawString((selected ? "> " : "  ") + imageFormats[i].toUpperCase(), 16, y, Graphics.TOP | Graphics.LEFT);
            y += 20;
        }
        return y;
    }

    private int paintVideoMode(Graphics g, int w, int y) {
        if (animatablePlugins == null || animatablePlugins.size() == 0) {
            g.setColor(Theme.MUTED);
            g.drawString("No animatable plugins installed.", 8, y, Graphics.TOP | Graphics.LEFT);
            return y + 20;
        }

        g.setColor(Theme.MUTED);
        g.drawString("Plugin:", 8, y, Graphics.TOP | Graphics.LEFT);
        y += 16;

        Plugin p = (Plugin) animatablePlugins.elementAt(pluginIndex);
        g.setColor(Theme.ACCENT);
        g.setFont(Theme.monoBold());
        g.drawString(p.name + " (" + p.command + ")", 16, y, Graphics.TOP | Graphics.LEFT);
        y += 24;

        g.setColor(Theme.MUTED);
        g.setFont(Theme.mono());
        g.drawString("Frames: " + frameCount, 8, y, Graphics.TOP | Graphics.LEFT);
        y += 16;
        g.drawString("Delay: " + DEFAULT_DELAY_MS + "ms/frame", 8, y, Graphics.TOP | Graphics.LEFT);
        y += 20;

        return y;
    }

    // ---------------------------------------------------------------
    // Input
    // ---------------------------------------------------------------

    protected void keyPressed(int keyCode) {
        if (exporting) return; // ignore input mid-export

        int action = getGameAction(keyCode);

        if (!videoMode) {
            if (action == Canvas.UP) {
                formatIndex = (formatIndex - 1 + imageFormats.length) % imageFormats.length;
                repaint();
            } else if (action == Canvas.DOWN) {
                formatIndex = (formatIndex + 1) % imageFormats.length;
                repaint();
            } else if (action == Canvas.FIRE) {
                doImageExport();
            } else if (keyCode == Canvas.KEY_STAR) {
                viewFullscreen();
            } else if (keyCode == Canvas.KEY_POUND) {
                doCodeExport();
            }
            return;
        }

        // video mode
        if (animatablePlugins == null || animatablePlugins.size() == 0) return;

        if (action == Canvas.UP) {
            pluginIndex = (pluginIndex - 1 + animatablePlugins.size()) % animatablePlugins.size();
            repaint();
        } else if (action == Canvas.DOWN) {
            pluginIndex = (pluginIndex + 1) % animatablePlugins.size();
            repaint();
        } else if (action == Canvas.LEFT) {
            frameCount = Math.max(MIN_FRAMES, frameCount - FRAME_STEP);
            repaint();
        } else if (action == Canvas.RIGHT) {
            frameCount = Math.min(AnimatedGifExporter.MAX_FRAMES, frameCount + FRAME_STEP);
            repaint();
        } else if (action == Canvas.FIRE) {
            doVideoExport();
        }
    }

    // ---------------------------------------------------------------
    // Export actions
    // ---------------------------------------------------------------

    private void doImageExport() {
        if (image == null) {
            showAlert("Export Failed", "No image to export.", false);
            return;
        }
        String format = imageFormats[formatIndex];
        ImageExporter.ExportResult r = exportHelper.exportImage(image, name, format);
        showAlert(r.success ? "Exported" : "Export Failed", r.message, r.success);
    }

    /** Opens the current image in the fullscreen viewer - available on demand from the export screen too. */
    private void viewFullscreen() {
        if (image == null) {
            showAlert("View", "No image to view.", false);
            return;
        }
        midlet.getDisplay().setCurrent(new FullScreenViewer(midlet, mainMenu, this, image, name, sourceCode));
    }

    /**
     * "Save as txt" separate option #2: the raw JS source, not the rendered
     * picture. Only available when the caller actually knows what generated
     * this image (e.g. a chat reply from a plugin) - manually captured/decoded
     * images have no source to save.
     */
    private void doCodeExport() {
        if (sourceCode == null || sourceCode.length() == 0) {
            showAlert("Save Code", "No source code known for this image.", false);
            return;
        }
        ImageExporter.ExportResult r = exportHelper.exportCode(sourceCode, name);
        showAlert(r.success ? "Code Saved" : "Save Failed", r.message, r.success);
    }

    private void doVideoExport() {
        if (animatablePlugins == null || animatablePlugins.size() == 0) return;

        final Plugin p = (Plugin) animatablePlugins.elementAt(pluginIndex);
        exporting = true;
        repaint();

        exportHelper.exportPluginAnimationAsync(p.command, frameCount, DEFAULT_DELAY_MS, true,
            p.command + "_video", new ExportHelper.ExportCallback() {
                public void onResult(final AnimatedGifExporter.ExportResult result) {
                    exporting = false;
                    showAlert(result.success ? "Exported" : "Export Failed", result.message, result.success);
                }
            });
    }

    private void showAlert(String title, String message, boolean success) {
        Alert a = new Alert(title, message, null, success ? AlertType.CONFIRMATION : AlertType.ERROR);
        a.setTimeout(3000);
        midlet.getDisplay().setCurrent(a, this);
    }

    // ---------------------------------------------------------------
    // CommandListener
    // ---------------------------------------------------------------

    public void commandAction(Command c, Displayable d) {
        if (c == exportCmd) {
            if (videoMode) doVideoExport();
            else doImageExport();
        } else if (c == backCmd) {
            midlet.getDisplay().setCurrent(mainMenu);
        }
    }
}
