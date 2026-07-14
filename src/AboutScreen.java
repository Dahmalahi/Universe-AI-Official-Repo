package com.universeai;

import javax.microedition.lcdui.*;

/**
 * AboutScreen - vendor + app branding screen, reachable from the main menu.
 * Loads the same "/Universe X AI.png" resource SplashScreen uses for its
 * phase 2 logo, so there's exactly one place that image has to exist.
 */
public class AboutScreen extends Canvas implements CommandListener {

    private static final String VENDOR_NAME = "Dash Animation V2";
    private static final String APP_NAME = "Universe X AI";
    private static final String VERSION = "v1.2.5";
    private static final String TAGLINE = "Offline AI Assistant";

    private static final String[] FOOTER_TEXT_OPTIONS = {
        "back=return to menu",
        "back=menu"
    };

    private final UniverseAI midlet;
    private final MainCanvas mainMenu;
    private Image appLogo;
    private final Command backCmd;

    public AboutScreen(UniverseAI midlet, MainCanvas mainMenu) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;

        setFullScreenMode(true);

        backCmd = new Command("Back", Command.BACK, 1);
        addCommand(backCmd);
        setCommandListener(this);

        loadLogo();
    }

    private void loadLogo() {
        try {
            appLogo = Image.createImage("/Universe X AI.png");
        } catch (Exception e) {
            appLogo = null;
        }
    }

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        // ---- Header ----
        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, 32);
        g.setColor(Theme.ACCENT);
        g.setFont(Theme.monoBold());
        g.drawString("About", 8, 8, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 32, w, 32);

        int centerX = w / 2;
        int centerY = h / 2 - 30;

        // ---- App logo, centered ----
        int logoH;
        if (appLogo != null) {
            int logoW = appLogo.getWidth();
            logoH = appLogo.getHeight();

            if (logoW > w * 0.7 || logoH > h * 0.4) {
                float scale = Math.min((float) (w * 0.7) / logoW, (float) (h * 0.4) / logoH);
                logoW = (int) (logoW * scale);
                logoH = (int) (logoH * scale);
            }
            g.drawImage(appLogo, centerX, centerY, Graphics.HCENTER | Graphics.VCENTER);
        } else {
            // Fallback if the resource is missing - same stylized circle SplashScreen uses
            logoH = 100;
            int radius = 50;
            g.setColor(Theme.ACCENT);
            g.fillArc(centerX - radius, centerY - radius, radius * 2, radius * 2, 0, 360);
            g.setColor(Theme.BG);
            g.fillArc(centerX - radius + 4, centerY - radius + 4, (radius - 4) * 2, (radius - 4) * 2, 0, 360);
            g.setColor(Theme.ACCENT);
            g.setFont(Theme.monoBold());
            String fallback = "U";
            int fw = g.getFont().stringWidth(fallback);
            g.drawString(fallback, centerX - fw / 2, centerY - 10, Graphics.TOP | Graphics.LEFT);
        }

        int y = centerY + logoH / 2 + 20;

        // ---- App name ----
        g.setColor(Theme.ACCENT);
        g.setFont(Theme.monoBold());
        int nameWidth = g.getFont().stringWidth(APP_NAME);
        g.drawString(APP_NAME, centerX - nameWidth / 2, y, Graphics.TOP | Graphics.LEFT);
        y += g.getFont().getHeight() + 6;

        // ---- Tagline ----
        g.setColor(Theme.MUTED_BRIGHT);
        g.setFont(Theme.mono());
        int tagWidth = g.getFont().stringWidth(TAGLINE);
        g.drawString(TAGLINE, centerX - tagWidth / 2, y, Graphics.TOP | Graphics.LEFT);
        y += g.getFont().getHeight() + 12;

        // ---- Vendor ----
        g.setColor(Theme.MUTED_BRIGHT);
        String vendorLine = "by " + VENDOR_NAME;
        int vendorWidth = g.getFont().stringWidth(vendorLine);
        g.drawString(vendorLine, centerX - vendorWidth / 2, y, Graphics.TOP | Graphics.LEFT);
        y += g.getFont().getHeight() + 6;

        // ---- Version ----
        g.setColor(Theme.MUTED);
        int verWidth = g.getFont().stringWidth(VERSION);
        g.drawString(VERSION, centerX - verWidth / 2, y, Graphics.TOP | Graphics.LEFT);

        // ---- Footer ----
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - 20, w, 20);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - 20, w, h - 20);
        g.setColor(Theme.MUTED);
        g.setFont(Theme.mono());
        String footer = Theme.fitText(Theme.mono(), FOOTER_TEXT_OPTIONS, w - 8);
        g.drawString(footer, w / 2, h - 15, Graphics.TOP | Graphics.HCENTER);
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        if (action == Canvas.FIRE) {
            midlet.getDisplay().setCurrent(mainMenu);
        }
    }

    public void commandAction(Command c, Displayable d) {
        if (c == backCmd) {
            midlet.getDisplay().setCurrent(mainMenu);
        }
    }
}
