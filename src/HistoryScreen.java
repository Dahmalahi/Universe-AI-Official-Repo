package com.universeai;

import javax.microedition.lcdui.*;

/**
 * Read-only, full-screen view of the persisted chat history - same
 * BubbleList rendering ChatScreen uses, so history looks exactly like the
 * conversation did live. Canvas-based (not a Form) so it matches the rest
 * of the app's hand-drawn terminal styling instead of falling back to the
 * phone's native list widget.
 */
public class HistoryScreen extends Canvas implements CommandListener {

    private static final String STORE_HISTORY = "chat_history";
    private static final int PAGE_JUMP = 5;

    private static final String[] FOOTER_TEXT_OPTIONS = {
        "up/dn scroll  *:clear  back",
        "up/dn scroll  *=clear",
        "scroll  *=clear"
    };

    private UniverseAI midlet;
    private MainCanvas mainMenu;
    private BubbleList bubbles = new BubbleList();

    private Command backCmd, clearCmd;

    public HistoryScreen(UniverseAI midlet, MainCanvas mainMenu) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;

        // Same soft-key-bar fix as MainCanvas/ChatScreen - see their constructors.
        setFullScreenMode(true);

        backCmd = new Command("Back", Command.BACK, 1);
        clearCmd = new Command("Clear", Command.SCREEN, 2);
        addCommand(backCmd);
        addCommand(clearCmd);
        setCommandListener(this);

        loadHistory();
    }

    private void loadHistory() {
        bubbles.setMessages(Storage.loadAllValues(STORE_HISTORY));
    }

    private int visibleAreaHeight() {
        return Math.max(1, getHeight() - 42 - 22); // must match paint()'s top=42 / bottom=h-22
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
        g.drawString("chat history", 8, 22, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 36, w, 36);

        int top = 42;
        int bottom = h - 22;

        if (bubbles.messageCount() == 0) {
            g.setColor(Theme.MUTED_BRIGHT);
            g.setFont(mono);
            g.drawString("No history yet.", 8, top + 4, Graphics.TOP | Graphics.LEFT);
        } else {
            bubbles.draw(g, top, bottom, w);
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

    protected void sizeChanged(int w, int h) {
        bubbles.invalidate();
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        int visibleHeight = visibleAreaHeight();
        int w = getWidth();

        if (action == Canvas.UP) {
            bubbles.scrollUp(1);
            repaint();
        } else if (action == Canvas.DOWN) {
            bubbles.scrollDown(1, w, visibleHeight);
            repaint();
        } else if (action == Canvas.LEFT) {
            bubbles.scrollUp(PAGE_JUMP);
            repaint();
        } else if (action == Canvas.RIGHT) {
            bubbles.scrollDown(PAGE_JUMP, w, visibleHeight);
            repaint();
        } else if (keyCode == Canvas.KEY_STAR) {
            clearHistory();
        }
    }

    private void clearHistory() {
        Storage.deleteAll(STORE_HISTORY);
        loadHistory();
        repaint();
    }

    public void commandAction(Command c, Displayable d) {
        if (c == backCmd) {
            midlet.getDisplay().setCurrent(mainMenu);
        } else if (c == clearCmd) {
            clearHistory();
        }
    }
}
