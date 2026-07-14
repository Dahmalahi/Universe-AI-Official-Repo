package com.universeai;

import javax.microedition.lcdui.*;

public class MainCanvas extends Canvas implements CommandListener {

    private UniverseAI midlet;
    private String[] menuItems = {"chat", "history", "plugins", "storage", "export", "sound", "settings", "about", "update", "new chat", "exit"};
    private static final int SOUND_INDEX = 5;
    private static final int SETTINGS_INDEX = 6;
    private int selected = 0;
    private Command exitCmd;

    /** Longest/most-descriptive first - Theme.fitText() picks the widest one that still fits the screen. */
    private static final String[] FOOTER_TEXT_OPTIONS = {
        "up/down move - fire select",
        "up/dn move, fire=select",
        "move + select"
    };

    public MainCanvas(UniverseAI midlet) {
        this.midlet = midlet;

        // Without this the device's own reserved soft-key label strip overlaps our
        // hand-drawn footer - see the footer clipping this fixes.
        setFullScreenMode(true);

        exitCmd = new Command("Exit", Command.EXIT, 1);
        addCommand(exitCmd);
        setCommandListener(this);
    }

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        Font bold = Theme.monoBold();
        Font mono = Theme.mono();

        // ---- Header: terminal-prompt style branding ----
        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, 36);

        g.setFont(bold);
        g.setColor(Theme.ACCENT);
        g.drawString("universe-ai", 8, 8, Graphics.TOP | Graphics.LEFT);

        g.setFont(mono);
        g.setColor(Theme.MUTED);
        g.drawString("offline assistant - menu", 8, 22, Graphics.TOP | Graphics.LEFT);

        g.setColor(Theme.BORDER);
        g.drawLine(0, 36, w, 36);

        // ---- Menu: "$ command" rows, selected one lit up in accent ----
        int startY = 48;
        int lineHeight = 22;
        for (int i = 0; i < menuItems.length; i++) {
            int y = startY + i * lineHeight;
            boolean isSelected = (i == selected);

            if (isSelected) {
                g.setColor(Theme.SELECTED_BG);
                g.fillRoundRect(6, y - 3, w - 12, lineHeight - 4, 6, 6);
            }

            g.setFont(isSelected ? bold : mono);
            g.setColor(isSelected ? Theme.ACCENT : Theme.MUTED_BRIGHT);
            String prompt = isSelected ? "> " : "  ";
            String label = menuItems[i];
            if (i == SOUND_INDEX) {
                label = label + ": " + (SoundUtil.isEnabled() ? "on" : "off");
            }
            g.drawString(prompt + label, 14, y, Graphics.TOP | Graphics.LEFT);
        }

        // ---- Footer ----
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - 22, w, 22);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - 22, w, h - 22);
        g.setFont(mono);
        g.setColor(Theme.MUTED);
        String footerText = Theme.fitText(mono, FOOTER_TEXT_OPTIONS, w - 12);
        g.drawString(footerText, w / 2, h - 16, Graphics.TOP | Graphics.HCENTER);
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        if (action == Canvas.UP) {
            selected = (selected - 1 + menuItems.length) % menuItems.length;
            repaint();
        } else if (action == Canvas.DOWN) {
            selected = (selected + 1) % menuItems.length;
            repaint();
        } else if (action == Canvas.FIRE || keyCode == Canvas.KEY_NUM5) {
            selectItem();
        }
    }

    private void selectItem() {
        switch (selected) {
            case 0:
                if (requireAIManagerReady()) {
                    openChat(false);
                }
                break;
            case 1:
                openHistory();
                break;
            case 2:
                if (requireAIManagerReady()) {
                    openPlugins();
                }
                break;
            case 3:
                openStoragePicker();
                break;
            case 4:
                if (requireAIManagerReady()) {
                    openExport();
                }
                break;
            case SOUND_INDEX:
                SoundUtil.toggle();
                repaint();
                break;
            case SETTINGS_INDEX:
                openSettings();
                break;
            case 7:
                openAbout();
                break;
            case 8:
                openUpdateCheck();
                break;
            case 9:
                if (requireAIManagerReady()) {
                    openChat(true);
                }
                break;
            case 10:
                midlet.exit();
                break;
        }
    }

    /**
     * Chat, Plugins, and Export all dereference midlet.getAIManager() the
     * moment they're constructed. That's normally already finished by the
     * time anyone reaches the main menu - AIManager's background load starts
     * the instant the splash hands off here (see SplashScreen) and is
     * usually done well before a person finishes reading the menu - but on a
     * slow phone, or if someone mashes a key immediately, it can still be a
     * beat behind. This is just that one beat's safety net, not the fix
     * for the splash freeze itself.
     */
    private boolean requireAIManagerReady() {
        if (midlet.isAIManagerReady()) {
            return true;
        }
        Alert a = new Alert("One moment", "Still preparing the offline AI - try again in a second.",
                null, AlertType.INFO);
        a.setTimeout(2000);
        midlet.getDisplay().setCurrent(a, this);
        return false;
    }

    private void openChat(boolean newChat) {
        midlet.getDisplay().setCurrent(new ChatScreen(midlet, this, newChat));
    }

    private void openHistory() {
        midlet.getDisplay().setCurrent(new HistoryScreen(midlet, this));
    }

    private void openPlugins() {
        midlet.getDisplay().setCurrent(new PluginScreen(midlet, this));
    }

    private void openStoragePicker() {
        midlet.getDisplay().setCurrent(new StoragePickerScreen(midlet, false, this));
    }

    private void openExport() {
        midlet.getDisplay().setCurrent(new ExportScreen(midlet, this));
    }

    private void openAbout() {
        midlet.getDisplay().setCurrent(new AboutScreen(midlet, this));
    }

    private void openUpdateCheck() {
        midlet.getDisplay().setCurrent(new UpdateScreen(midlet, this));
    }

    private void openSettings() {
        midlet.getDisplay().setCurrent(new SettingsScreen(midlet, this));
    }

    public void commandAction(Command c, Displayable d) {
        if (c == exitCmd) {
            midlet.exit();
        }
    }

    /**
     * Called when splash screen completes or is skipped.
     * This method ensures the main canvas is properly displayed
     * after the splash screen transitions.
     */
    public void showMainMenu() {
        midlet.getDisplay().setCurrent(this);
    }
}