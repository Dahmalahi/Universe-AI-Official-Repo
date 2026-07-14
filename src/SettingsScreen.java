package com.universeai;

import javax.microedition.lcdui.*;

/**
 * Settings - font size and accent color preferences. Both are applied
 * immediately (Theme's own mutable statics drive every custom-painted
 * screen already) and persisted to RMS so they survive an app restart.
 * A plain Canvas rather than a native MIDP Form, to match every other
 * screen in the app and keep the same up/down + fire input model.
 */
public class SettingsScreen extends Canvas implements CommandListener {

    private static final String STORE = "app_settings_db";
    private static final String KEY_FONT_SIZE = "font_size";
    private static final String KEY_ACCENT = "accent";

    private static final String[] ROW_LABELS = { "Font size", "Accent color" };

    private static final String[] FOOTER_TEXT_OPTIONS = {
        "up/dn=row left/right=change back=menu",
        "up/dn=row left/right=change",
        "move + change"
    };

    private final UniverseAI midlet;
    private final MainCanvas mainMenu;
    private final Command backCmd;
    private int selectedRow = 0;

    public SettingsScreen(UniverseAI midlet, MainCanvas mainMenu) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;

        setFullScreenMode(true);
        backCmd = new Command("Back", Command.BACK, 1);
        addCommand(backCmd);
        setCommandListener(this);

        loadSaved();
    }

    private void loadSaved() {
        String fs = Storage.loadString(STORE, KEY_FONT_SIZE);
        if (fs != null) {
            try {
                Theme.setFontSizeIndex(Integer.parseInt(fs));
            } catch (NumberFormatException e) {
                // corrupt/stale value - keep whatever Theme already defaults to
            }
        }
        String ac = Storage.loadString(STORE, KEY_ACCENT);
        if (ac != null) {
            try {
                Theme.setAccentPreset(Integer.parseInt(ac));
            } catch (NumberFormatException e) {
                // corrupt/stale value - keep whatever Theme already defaults to
            }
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
        g.drawString("Settings", 8, 8, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 32, w, 32);

        // ---- Rows ----
        int startY = 48;
        int rowH = 30;
        for (int i = 0; i < ROW_LABELS.length; i++) {
            int y = startY + i * rowH;
            boolean isSelected = (i == selectedRow);

            if (isSelected) {
                g.setColor(Theme.SELECTED_BG);
                g.fillRoundRect(6, y - 3, w - 12, rowH - 6, 6, 6);
            }

            g.setFont(isSelected ? Theme.monoBold() : Theme.mono());
            g.setColor(isSelected ? Theme.ACCENT : Theme.MUTED_BRIGHT);
            String prompt = isSelected ? "> " : "  ";
            String value = i == 0 ? Theme.SIZE_NAMES[Theme.getFontSizeIndex()] : Theme.ACCENT_NAMES[Theme.getAccentIndex()];
            g.drawString(prompt + ROW_LABELS[i] + ": " + value, 14, y, Graphics.TOP | Graphics.LEFT);

            // Accent row also shows a small filled swatch in the actual current color,
            // since a preset's name alone doesn't tell you what it looks like.
            if (i == 1) {
                g.setColor(Theme.ACCENT);
                g.fillRect(w - 30, y, 16, 16);
                g.setColor(Theme.BORDER);
                g.drawRect(w - 30, y, 16, 16);
            }
        }

        g.setColor(Theme.MUTED);
        g.setFont(Theme.mono());
        g.drawString("Changes apply immediately.", 14, startY + ROW_LABELS.length * rowH + 8, Graphics.TOP | Graphics.LEFT);

        // ---- Footer ----
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - 20, w, 20);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - 20, w, h - 20);
        g.setColor(Theme.MUTED);
        String footer = Theme.fitText(Theme.mono(), FOOTER_TEXT_OPTIONS, w - 8);
        g.drawString(footer, w / 2, h - 15, Graphics.TOP | Graphics.HCENTER);
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        if (action == Canvas.UP) {
            selectedRow = (selectedRow - 1 + ROW_LABELS.length) % ROW_LABELS.length;
            repaint();
        } else if (action == Canvas.DOWN) {
            selectedRow = (selectedRow + 1) % ROW_LABELS.length;
            repaint();
        } else if (action == Canvas.LEFT) {
            cycle(-1);
        } else if (action == Canvas.RIGHT || action == Canvas.FIRE || keyCode == Canvas.KEY_NUM5) {
            cycle(1);
        }
    }

    private void cycle(int direction) {
        if (selectedRow == 0) {
            int n = Theme.SIZE_NAMES.length;
            int next = (Theme.getFontSizeIndex() + direction + n) % n;
            Theme.setFontSizeIndex(next);
            Storage.saveString(STORE, KEY_FONT_SIZE, String.valueOf(next));
        } else {
            int n = Theme.ACCENT_NAMES.length;
            int next = (Theme.getAccentIndex() + direction + n) % n;
            Theme.setAccentPreset(next);
            Storage.saveString(STORE, KEY_ACCENT, String.valueOf(next));
        }
        repaint();
    }

    public void commandAction(Command c, Displayable d) {
        if (c == backCmd) {
            midlet.getDisplay().setCurrent(mainMenu);
        }
    }
}
