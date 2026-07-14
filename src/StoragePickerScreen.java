package com.universeai;

import javax.microedition.lcdui.*;
import java.util.*;

/**
 * First-run (and later revisitable via MainCanvas' "storage" menu item) screen
 * that lets the user pick which writable filesystem root (JSR-75 memory-card
 * path) Universe AI should use for its "fast road" storage - see FileStore's
 * class comment for the fast/slow road split. Always offers a "device storage
 * only" row that forces the RMS-only slow road even when a card is present,
 * for users who'd rather the app not touch their memory card at all.
 *
 * Two modes:
 *  - firstRun=true: shown automatically from UniverseAI.startApp(), before
 *    AIManager/PluginManager exist, so whatever gets chosen here is honored
 *    from their very first FileStore.findWritableRoot() call.
 *  - firstRun=false: opened later from MainCanvas' menu to change the choice;
 *    a fresh pick here takes effect the next time the app is launched, since
 *    managers already constructed this session keep whatever root they read
 *    at startup.
 */
public class StoragePickerScreen extends Canvas implements CommandListener {

    private static final String[] FOOTER_OPTIONS = {
        "up/down move - fire select",
        "up/dn move, fire=select",
        "move + select"
    };

    private UniverseAI midlet;
    private MainCanvas returnTo;   // null when firstRun
    private boolean firstRun;

    private Vector roots;          // Vector<FileStore.RootInfo>
    private int itemCount;         // roots.size() + 1 (the "device only" row)
    private int selected = 0;

    private Command selectCmd, backCmd;

    public StoragePickerScreen(UniverseAI midlet, boolean firstRun, MainCanvas returnTo) {
        this.midlet = midlet;
        this.firstRun = firstRun;
        this.returnTo = returnTo;

        // Same soft-key-bar fix as MainCanvas/ChatScreen - see their constructors -
        // without this the device's own reserved label strip overlaps our footer.
        setFullScreenMode(true);

        roots = FileStore.listWritableRoots();
        itemCount = roots.size() + 1;

        selectCmd = new Command("Select", Command.OK, 1);
        addCommand(selectCmd);
        if (!firstRun) {
            backCmd = new Command("Back", Command.BACK, 2);
            addCommand(backCmd);
        }
        setCommandListener(this);
    }

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        Font bold = Theme.monoBold();
        Font mono = Theme.mono();

        // ---- Header ----
        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, 36);
        g.setFont(bold);
        g.setColor(Theme.ACCENT);
        g.drawString("universe-ai", 8, 8, Graphics.TOP | Graphics.LEFT);
        g.setFont(mono);
        g.setColor(Theme.MUTED);
        g.drawString(firstRun ? "choose storage location" : "storage settings", 8, 22, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 36, w, 36);

        int startY = 48;
        if (roots.size() == 0) {
            g.setColor(Theme.MUTED_BRIGHT);
            g.drawString("No memory card / file storage found.", 8, 48, Graphics.TOP | Graphics.LEFT);
            g.drawString("Universe AI will use built-in storage.", 8, 62, Graphics.TOP | Graphics.LEFT);
            startY = 92;
        }

        // ---- List: available roots + the always-present "device only" row ----
        int lineHeight = 22;
        for (int i = 0; i < itemCount; i++) {
            int y = startY + i * lineHeight;
            boolean isSelected = (i == selected);

            if (isSelected) {
                g.setColor(Theme.SELECTED_BG);
                g.fillRoundRect(6, y - 3, w - 12, lineHeight - 4, 6, 6);
            }

            g.setFont(isSelected ? bold : mono);
            g.setColor(isSelected ? Theme.ACCENT : Theme.MUTED_BRIGHT);
            String prompt = isSelected ? "> " : "  ";
            g.drawString(prompt + itemLabel(i), 14, y, Graphics.TOP | Graphics.LEFT);
        }

        // ---- Footer ----
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - 22, w, 22);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - 22, w, h - 22);
        g.setFont(mono);
        g.setColor(Theme.MUTED);
        String footerText = Theme.fitText(mono, FOOTER_OPTIONS, w - 12);
        g.drawString(footerText, w / 2, h - 16, Graphics.TOP | Graphics.HCENTER);
    }

    private String itemLabel(int i) {
        if (i < roots.size()) {
            FileStore.RootInfo info = (FileStore.RootInfo) roots.elementAt(i);
            String size = info.availableBytes >= 0 ? " (" + formatBytes(info.availableBytes) + " free)" : "";
            return info.label + size;
        }
        return "Device storage only (no card)";
    }

    /** Rough human-readable size - no String.format in CLDC 1.1, so plain integer math. */
    private String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            long tenths = (bytes * 10) / (1024L * 1024L * 1024L);
            return (tenths / 10) + "." + (tenths % 10) + "GB";
        } else if (bytes >= 1024L * 1024L) {
            long tenths = (bytes * 10) / (1024L * 1024L);
            return (tenths / 10) + "." + (tenths % 10) + "MB";
        } else if (bytes >= 1024L) {
            return (bytes / 1024L) + "KB";
        }
        return bytes + "B";
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        if (action == Canvas.UP) {
            selected = (selected - 1 + itemCount) % itemCount;
            repaint();
        } else if (action == Canvas.DOWN) {
            selected = (selected + 1) % itemCount;
            repaint();
        } else if (action == Canvas.FIRE || keyCode == Canvas.KEY_NUM5) {
            confirmSelection();
        }
    }

    private void confirmSelection() {
        if (selected < roots.size()) {
            FileStore.RootInfo info = (FileStore.RootInfo) roots.elementAt(selected);
            DeviceStorageChooser.setChosenRoot(info.url);
        } else {
            DeviceStorageChooser.setChosenRoot(null); // "device only" row -> SKIP sentinel
        }
        if (firstRun) {
            midlet.goToMainMenu();
        } else {
            midlet.getDisplay().setCurrent(returnTo);
        }
    }

    public void commandAction(Command c, Displayable d) {
        if (c == selectCmd) {
            confirmSelection();
        } else if (c == backCmd) {
            midlet.getDisplay().setCurrent(returnTo);
        }
    }
}
