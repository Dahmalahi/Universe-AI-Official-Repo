package com.universeai;

import javax.microedition.lcdui.*;

/**
 * FullScreenViewer - shows a generated JSImage (image or a single video
 * frame) scaled up to fill as much of the real device screen as possible.
 *
 * JSEngine.JSImage is capped at 96x96 (see JSImage.MAX_DIM) - that ceiling
 * is a deliberate CLDC memory/ASCII-sanity limit on the *source* resolution,
 * not on how big it can be shown. This viewer is the "scale up what we
 * generated" half of that: it nearest-neighbor-scales each source pixel
 * into an NxN block sized to fill the screen, so a 24x24 image still looks
 * like a real full-screen picture on a 240x320 phone instead of a tiny
 * postage stamp in the corner.
 *
 * Opens two ways, per how the person asked for it:
 *  - automatically, right after a plugin/chat reply produces a (non-live)
 *    image (see ChatScreen.resolveThinkingPlaceholder)
 *  - on demand, via a key from ChatScreen or ExportScreen at any later time
 */
public class FullScreenViewer extends Canvas implements CommandListener {

    private static final String[] FOOTER_OPTIONS = {
        "fire=export back=close",
        "fire=export back=close",
        "back=close"
    };

    private final UniverseAI midlet;
    private final MainCanvas mainMenu;
    private final Displayable returnTo;
    private final JSEngine.JSImage image;
    private final String name;
    private final String sourceCode; // may be null - only known when this came from a chat/plugin reply

    private final Command exportCmd, backCmd;

    public FullScreenViewer(UniverseAI midlet, MainCanvas mainMenu, Displayable returnTo,
            JSEngine.JSImage image, String name, String sourceCode) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;
        this.returnTo = returnTo;
        this.image = image;
        this.name = (name != null && name.length() > 0) ? name : "image";
        this.sourceCode = sourceCode;

        setFullScreenMode(true);
        exportCmd = new Command("Export", Command.OK, 1);
        backCmd = new Command("Close", Command.BACK, 2);
        addCommand(exportCmd);
        addCommand(backCmd);
        setCommandListener(this);
    }

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        if (image == null || image.width <= 0 || image.height <= 0) {
            g.setColor(Theme.MUTED);
            g.setFont(Theme.mono());
            g.drawString("No image to show.", w / 2, h / 2, Graphics.TOP | Graphics.HCENTER);
            return;
        }

        int titleH = 20;
        int footerH = 18;
        int availW = w;
        int availH = h - titleH - footerH;

        int scale = Math.min(availW / image.width, availH / image.height);
        if (scale < 1) scale = 1;

        int drawW = image.width * scale;
        int drawH = image.height * scale;
        int ox = (w - drawW) / 2;
        int oy = titleH + (availH - drawH) / 2;

        // Nearest-neighbor upscale: one filled rect per source pixel, exactly
        // the same technique this project already uses elsewhere for sprite
        // scaling (getRGB/createRGBImage-style), just driven straight off
        // JSImage's own pixel buffer instead of a decoded PNG.
        for (int y = 0; y < image.height; y++) {
            for (int x = 0; x < image.width; x++) {
                g.setColor(image.getPixel(x, y) & 0xFFFFFF);
                g.fillRect(ox + x * scale, oy + y * scale, scale, scale);
            }
        }

        g.setColor(Theme.BORDER);
        g.drawRect(ox - 1, oy - 1, drawW + 1, drawH + 1);

        // ---- Title bar ----
        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, titleH);
        g.setFont(Theme.monoBold());
        g.setColor(Theme.ACCENT);
        g.drawString(name + " (" + image.width + "x" + image.height + ")", 6, 3, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, titleH, w, titleH);

        // ---- Footer ----
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - footerH, w, footerH);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - footerH, w, h - footerH);
        g.setFont(Theme.mono());
        g.setColor(Theme.MUTED);
        String footer = Theme.fitText(Theme.mono(), FOOTER_OPTIONS, w - 8);
        g.drawString(footer, w / 2, h - footerH + 3, Graphics.TOP | Graphics.HCENTER);
    }

    protected void keyPressed(int keyCode) {
        if (getGameAction(keyCode) == Canvas.FIRE) {
            openExport();
        }
    }

    private void openExport() {
        midlet.getDisplay().setCurrent(new ExportScreen(midlet, mainMenu, image, name, sourceCode));
    }

    public void commandAction(Command c, Displayable d) {
        if (c == exportCmd) {
            openExport();
        } else if (c == backCmd) {
            midlet.getDisplay().setCurrent(returnTo);
        }
    }
}
