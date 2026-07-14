package com.universeai;

import javax.microedition.lcdui.*;
import java.util.*;

/**
 * Custom Canvas-drawn plugin browser/installer - replaces the native MIDP
 * List widget so plugins match the rest of the app's hand-drawn terminal
 * styling. Rows are list-style (not bubble-style, see BubbleList); the
 * viewport scrolls just enough to keep the highlighted row visible. FIRE
 * toggles install/uninstall on the highlighted plugin, same as before.
 */
public class PluginScreen extends Canvas implements CommandListener {

    // Gap added below each row's wrapped text block (rows can now be 1+ lines tall).
    private static final int ROW_VGAP = 8;

    private static final String[] FOOTER_TEXT_OPTIONS = {
        "fire=install/uninstall *=refresh #=category",
        "fire=toggle *=refresh #=category",
        "fire=toggle #=cat"
    };

    /** Special value for categoryFilter meaning "show everything". */
    private static final String ALL_CATEGORIES = null;

    private UniverseAI midlet;
    private MainCanvas mainMenu;
    private PluginManager pluginManager;
    private Vector allPlugins;         // Vector<Plugin> - full list before category filtering
    private Vector displayedPlugins;   // Vector<Plugin> - allPlugins filtered by categoryFilter
    private String statusMessage;      // shown instead of the list when empty/error
    private String categoryFilter = ALL_CATEGORIES;

    private int selected = 0;
    private int scrollTop = 0;         // index of first visible row

    private Command refreshCmd, toggleCmd, backCmd, checkUpdatesCmd, upgradeCmd;

    public PluginScreen(UniverseAI midlet, MainCanvas mainMenu) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;
        this.pluginManager = midlet.getAIManager().getPluginManager();
        this.displayedPlugins = new Vector();

        // Same soft-key-bar fix as MainCanvas/ChatScreen - see their constructors.
        setFullScreenMode(true);

        refreshCmd = new Command("Refresh", Command.SCREEN, 1);
        toggleCmd = new Command("Install/Uninstall", Command.SCREEN, 2);
        checkUpdatesCmd = new Command("Check Updates", Command.SCREEN, 3);
        upgradeCmd = new Command("Upgrade", Command.SCREEN, 3);
        backCmd = new Command("Back", Command.BACK, 4);
        addCommand(refreshCmd);
        addCommand(toggleCmd);
        addCommand(checkUpdatesCmd);
        addCommand(upgradeCmd);
        addCommand(backCmd);
        setCommandListener(this);

        loadInstalled();
    }

    private void loadInstalled() {
        allPlugins = pluginManager.getInstalledPlugins();
        applyCategoryFilter();
        statusMessage = allPlugins.size() == 0 ? "No plugins installed - press * to refresh" : statusMessage;
    }

    private void refreshFromServer() {
        boolean ok = pluginManager.refresh();
        if (!ok) {
            allPlugins = new Vector();
            statusMessage = "Could not reach plugin server.";
        } else {
            allPlugins = pluginManager.getAvailablePlugins();
            statusMessage = allPlugins.size() == 0 ? "No plugins available." : null;
        }
        categoryFilter = ALL_CATEGORIES; // categories can change entirely between servers/lists - don't carry a stale filter
        applyCategoryFilter();
        repaint();
    }

    /** Rebuilds displayedPlugins from allPlugins according to categoryFilter, and
     * resets the empty-list status message only when the filter is what's actually
     * producing an empty view (a genuinely empty server/installed list already set
     * its own statusMessage in the caller above). */
    private void applyCategoryFilter() {
        if (categoryFilter == ALL_CATEGORIES) {
            displayedPlugins = allPlugins;
        } else {
            displayedPlugins = new Vector();
            for (int i = 0; i < allPlugins.size(); i++) {
                Plugin p = (Plugin) allPlugins.elementAt(i);
                if (categoryFilter.equalsIgnoreCase(p.type)) {
                    displayedPlugins.addElement(p);
                }
            }
        }
        if (allPlugins.size() > 0) {
            statusMessage = displayedPlugins.size() == 0
                    ? "No plugins in category \"" + categoryFilter + "\" - press # to change category"
                    : null;
        }
        selected = 0;
        scrollTop = 0;
    }

    /** Cycles categoryFilter through every distinct Plugin.type present in allPlugins
     * (in first-seen order), then back to "all". Uncategorized plugins (type null/empty,
     * e.g. installed before Type: was tracked) are grouped under "other" rather than
     * silently vanishing from every specific-category view. */
    private void cycleCategory() {
        if (allPlugins == null || allPlugins.size() == 0) {
            return;
        }
        Vector categories = new Vector();
        for (int i = 0; i < allPlugins.size(); i++) {
            Plugin p = (Plugin) allPlugins.elementAt(i);
            String cat = (p.type == null || p.type.trim().length() == 0) ? "other" : p.type.toLowerCase();
            if (!categories.contains(cat)) {
                categories.addElement(cat);
            }
        }
        if (categories.size() <= 1) {
            return; // nothing to cycle between
        }
        if (categoryFilter == ALL_CATEGORIES) {
            categoryFilter = (String) categories.elementAt(0);
        } else {
            int idx = categories.indexOf(categoryFilter);
            if (idx < 0 || idx + 1 >= categories.size()) {
                categoryFilter = ALL_CATEGORIES; // wrapped past the last category
            } else {
                categoryFilter = (String) categories.elementAt(idx + 1);
            }
        }
        applyCategoryFilter();
        repaint();
    }

    private void checkUpdates() {
        Alert wait = new Alert("Plugin", "Checking for updates...", null, AlertType.INFO);
        wait.setTimeout(Alert.FOREVER);
        midlet.getDisplay().setCurrent(wait, this);

        int found = pluginManager.checkAllForUpdates();
        String msg = found == 0
                ? "All installed plugins are up to date."
                : found + " update" + (found == 1 ? "" : "s") + " available - see marked rows.";
        Alert a = new Alert("Plugin", msg, null, AlertType.CONFIRMATION);
        a.setTimeout(2500);
        midlet.getDisplay().setCurrent(a, this);
        repaint();
    }

    private void upgradeSelected() {
        if (selected < 0 || selected >= displayedPlugins.size()) {
            return;
        }
        Plugin p = (Plugin) displayedPlugins.elementAt(selected);
        if (!p.installed) {
            return;
        }
        if (!p.updateAvailable()) {
            Alert a = new Alert("Plugin", "No update available for " + p.name + " - try \"Check Updates\" first.", null, AlertType.INFO);
            a.setTimeout(2000);
            midlet.getDisplay().setCurrent(a, this);
            return;
        }
        String fromVersion = p.version;
        boolean ok = pluginManager.upgrade(p);
        String msg = ok
                ? p.name + " upgraded (" + fromVersion + " -> " + p.version + ")"
                : "Upgrade failed - check connection.";
        Alert a = new Alert("Plugin", msg, null, AlertType.CONFIRMATION);
        a.setTimeout(2000);
        midlet.getDisplay().setCurrent(a, this);
        repaint();
    }

    private String rowLabel(Plugin p) {
        String cat = (p.type == null || p.type.trim().length() == 0) ? "other" : p.type.toLowerCase();
        String status = p.installed ? "installed (JS)" : "available";
        if (p.installed && p.updateAvailable()) {
            status = "update available: " + p.version + " -> " + p.latestVersion;
        }
        return p.name + " [" + p.command + "] (" + cat + ") - " + status;
    }

    private void toggleSelected() {
        if (selected < 0 || selected >= displayedPlugins.size()) {
            return;
        }
        Plugin p = (Plugin) displayedPlugins.elementAt(selected);
        boolean wasInstalled = p.installed;
        String msg;
        if (wasInstalled) {
            pluginManager.uninstall(p);
            msg = p.name + " uninstalled.";
        } else {
            msg = pluginManager.installWithDependencies(p);
        }
        Alert a = new Alert("Plugin", msg, null, AlertType.CONFIRMATION);
        a.setTimeout(wasInstalled ? 2000 : 3500); // dependency messages can be longer - give a bit more read time
        midlet.getDisplay().setCurrent(a, this);
        repaint();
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
        String subtitle = categoryFilter == ALL_CATEGORIES ? "plugins" : "plugins - " + categoryFilter;
        g.drawString(subtitle, 8, 22, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 36, w, 36);

        int top = 44;
        int bottom = h - 22;

        if (statusMessage != null) {
            g.setColor(Theme.MUTED_BRIGHT);
            g.drawString(statusMessage, 8, top + 4, Graphics.TOP | Graphics.LEFT);
        } else {
            int availableHeight = bottom - top;

            // Reserve space on the right for the scrollbar plus a small margin, so
            // wrap width doesn't shift depending on whether the scrollbar ends up
            // showing (it's computed from these same wrapped rows, chicken/egg).
            int rowTextMaxWidth = w - 14 - 14;
            int lineHeight = mono.getHeight();

            int count = displayedPlugins.size();
            Vector[] wrappedLines = new Vector[count];
            int[] rowHeights = new int[count];
            int totalContentHeight = 0;
            for (int i = 0; i < count; i++) {
                Plugin p = (Plugin) displayedPlugins.elementAt(i);
                String prompt = (i == selected) ? "> " : "  ";
                Vector lines = Theme.wrapText(mono, prompt + rowLabel(p), rowTextMaxWidth);
                wrappedLines[i] = lines;
                rowHeights[i] = lines.size() * lineHeight + ROW_VGAP;
                totalContentHeight += rowHeights[i];
            }

            ensureSelectedVisible(rowHeights, availableHeight);

            int y = top;
            int i = scrollTop;
            while (i < count && y + rowHeights[i] <= bottom) {
                boolean isSelected = (i == selected);
                Vector lines = wrappedLines[i];
                int blockHeight = rowHeights[i];

                if (isSelected) {
                    g.setColor(Theme.SELECTED_BG);
                    g.fillRoundRect(6, y - 3, w - 12, blockHeight - 4, 6, 6);
                }

                g.setFont(isSelected ? bold : mono);
                g.setColor(isSelected ? Theme.ACCENT : Theme.MUTED_BRIGHT);
                for (int lineIdx = 0; lineIdx < lines.size(); lineIdx++) {
                    g.drawString((String) lines.elementAt(lineIdx), 14, y + lineIdx * lineHeight,
                            Graphics.TOP | Graphics.LEFT);
                }

                y += blockHeight;
                i++;
            }

            drawScrollbar(g, top, bottom, w, rowHeights, totalContentHeight, availableHeight);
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

    /**
     * Only drawn when the list overflows the viewport - mirrors BubbleList's scrollbar
     * look. Thumb size/position are based on pixel heights (not row count) since rows
     * can now wrap to different numbers of lines.
     */
    private void drawScrollbar(Graphics g, int top, int bottom, int canvasWidth,
            int[] rowHeights, int totalContentHeight, int availableHeight) {
        if (totalContentHeight <= availableHeight) {
            return;
        }
        int trackX = canvasWidth - 3;
        int trackH = bottom - top;
        g.setColor(Theme.BORDER);
        g.drawLine(trackX, top, trackX, bottom);

        int heightBeforeScrollTop = 0;
        for (int i = 0; i < scrollTop; i++) {
            heightBeforeScrollTop += rowHeights[i];
        }
        int maxScrollableHeight = totalContentHeight - availableHeight;
        int thumbH = Math.max(8, trackH * availableHeight / totalContentHeight);
        int thumbY = top + (int) ((long) heightBeforeScrollTop * (trackH - thumbH) / maxScrollableHeight);

        g.setColor(Theme.SCROLLBAR);
        g.fillRect(trackX - 1, thumbY, 3, thumbH);
    }

    /**
     * Nudges scrollTop just enough to keep the highlighted row fully on screen, then
     * pulls it back down (toward showing more earlier rows) as far as it can while
     * still fitting, so we don't leave dead space at the bottom of the list. Works in
     * row-height pixels rather than a fixed row count since rows now wrap to 1+ lines.
     */
    private void ensureSelectedVisible(int[] rowHeights, int availableHeight) {
        int count = rowHeights.length;
        if (count == 0) {
            scrollTop = 0;
            return;
        }
        if (selected < scrollTop) {
            scrollTop = selected;
        }
        while (scrollTop < selected) {
            int sum = 0;
            for (int i = scrollTop; i <= selected; i++) {
                sum += rowHeights[i];
            }
            if (sum <= availableHeight) {
                break;
            }
            scrollTop++;
        }
        while (scrollTop > 0) {
            int sum = 0;
            for (int i = scrollTop - 1; i < count; i++) {
                sum += rowHeights[i];
            }
            if (sum <= availableHeight) {
                scrollTop--;
            } else {
                break;
            }
        }
        if (scrollTop < 0) {
            scrollTop = 0;
        }
        if (scrollTop >= count) {
            scrollTop = count - 1;
        }
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        int count = displayedPlugins.size();

        if (count > 0 && action == Canvas.UP) {
            selected = (selected - 1 + count) % count;
            repaint();
        } else if (count > 0 && action == Canvas.DOWN) {
            selected = (selected + 1) % count;
            repaint();
        } else if (count > 0 && (action == Canvas.FIRE || keyCode == Canvas.KEY_NUM5)) {
            toggleSelected();
        } else if (keyCode == Canvas.KEY_STAR) {
            refreshFromServer();
        } else if (keyCode == Canvas.KEY_POUND) {
            cycleCategory();
        }
    }

    public void commandAction(Command c, Displayable d) {
        if (c == refreshCmd) {
            refreshFromServer();
        } else if (c == toggleCmd) {
            toggleSelected();
        } else if (c == checkUpdatesCmd) {
            checkUpdates();
        } else if (c == upgradeCmd) {
            upgradeSelected();
        } else if (c == backCmd) {
            midlet.getDisplay().setCurrent(mainMenu);
        }
    }
}
