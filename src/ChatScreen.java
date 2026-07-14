package com.universeai;

import javax.microedition.lcdui.*;
import java.util.*;

public class ChatScreen extends Canvas implements CommandListener {

    private static final String STORE_HISTORY = "chat_history";
    private static final int PAGE_JUMP = 5;    // blocks scrolled per LEFT/RIGHT page jump

    // How many history messages are ever resident in memory at once. The on-device
    // log itself (RecordStore) can hold as much history as the phone's storage allows -
    // this constant only bounds the working set kept in RAM for display, which is what
    // actually needs to stay small on CLDC 1.1's tiny heap. Older messages are paged in
    // from Storage on demand as the user scrolls up, so total history size is effectively
    // unbounded even though nowhere close to all of it is ever loaded at the same time.
    private static final int HISTORY_PAGE_SIZE = 40;

    /** Longest/most-descriptive first - Theme.fitText() picks the widest one that still fits the screen. */
    private static final String[] FOOTER_TEXT_OPTIONS = {
        "fire:type #:hist *:view up/dn:scroll 1:+ 3:-",
        "fire=type #=hist *=view ^v=scroll",
        "fire=type #=hist *=view"
    };

    // Animation tuning for "Type: media" plugins (see PluginManager.isAnimatable).
    // totalFrames/fps both come from what the user typed when they generated it
    // (e.g. "video 60 20" = 60 frames at 20fps) - these are just the fallback
    // defaults and safety clamps, not a fixed size.
    private static final int ANIM_DEFAULT_FRAMES = 30;
    private static final int ANIM_DEFAULT_FPS = 12;
    private static final int ANIM_MIN_FPS = 1, ANIM_MAX_FPS = 24;
    private static final int ANIM_MIN_FRAMES = 2, ANIM_MAX_FRAMES = 300;

    private UniverseAI midlet;
    private MainCanvas mainMenu;
    private AIManager aiManager;
    private BubbleList bubbles = new BubbleList(); // layout/scroll/draw for the message bubbles - shared with HistoryScreen
    private boolean waitingForReply = false;       // true while a DSpark/offline reply is in flight
    private AIResult lastAIResult;                 // last AI reply received, for thumbs up/down feedback

    private String pendingCommand;   // first word of the message currently in flight, lowercased
    private String pendingArgs;      // rest of that message, for animation frame/fps parsing
    private String lastImageCommand; // command that produced lastAIResult's image, for Export/View's "save code" option

    private int[] historyRecordIds;  // every record ID in chat_history at load time, oldest first - IDs only, bodies loaded on demand
    private int oldestLoadedIndex;   // index into historyRecordIds of the oldest record currently held in `bubbles`

    private Timer animTimer;         // drives the live "Type: media" playback, null when nothing is animating
    private int animGeneration = 0;  // bumped on every stop/start so a straggler tick from a cancelled
                                      // timer can never write into the wrong (now-unrelated) bubble

    private Command typeCmd, backCmd, historyCmd, exportImgCmd, exportAllImgCmd;

    public ChatScreen(UniverseAI midlet, MainCanvas mainMenu, boolean newChat) {
        this.midlet = midlet;
        this.mainMenu = mainMenu;
        this.aiManager = midlet.getAIManager();

        // Without this the device's own reserved soft-key label strip overlaps our
        // hand-drawn footer - that's the clipped "ire:type #:hist..." text bug.
        setFullScreenMode(true);

        typeCmd = new Command("Type", Command.OK, 1);
        backCmd = new Command("Back", Command.BACK, 2);
        historyCmd = new Command("History", Command.SCREEN, 3);
        exportImgCmd = new Command("Export Img", Command.SCREEN, 4);
        exportAllImgCmd = new Command("Export All Images", Command.SCREEN, 4);
        addCommand(typeCmd);
        addCommand(backCmd);
        addCommand(historyCmd);
        addCommand(exportImgCmd);
        addCommand(exportAllImgCmd);
        setCommandListener(this);

        if (newChat) {
            Storage.deleteAll(STORE_HISTORY);
            seedGreeting();
        } else {
            loadHistory();
            if (bubbles.messageCount() == 0) {
                seedGreeting();
            }
        }
    }

    private void seedGreeting() {
        bubbles.addMessage("Universe AI: Hello! I am your offline AI assistant.");
        bubbles.addMessage("Universe AI: Type 'help' to see what I can do.");
    }

    /**
     * Loads only the most recent HISTORY_PAGE_SIZE messages into memory, no
     * matter how long the on-device history actually is. Earlier messages
     * are paged in lazily by loadOlderHistoryIfAvailable() when the user
     * scrolls to the top of what's currently loaded.
     */
    private void loadHistory() {
        historyRecordIds = Storage.listRecordIds(STORE_HISTORY);
        int total = historyRecordIds.length;
        oldestLoadedIndex = Math.max(0, total - HISTORY_PAGE_SIZE);
        Vector page = Storage.loadValuesByIds(STORE_HISTORY, historyRecordIds, oldestLoadedIndex, total - oldestLoadedIndex);
        bubbles.setMessages(page);
    }

    /** Pages in one more batch of older messages, if any remain on disk before what's loaded. */
    private void loadOlderHistoryIfAvailable() {
        if (historyRecordIds == null || oldestLoadedIndex <= 0) {
            return;
        }
        int newStart = Math.max(0, oldestLoadedIndex - HISTORY_PAGE_SIZE);
        int count = oldestLoadedIndex - newStart;
        Vector older = Storage.loadValuesByIds(STORE_HISTORY, historyRecordIds, newStart, count);
        bubbles.prependMessages(older);
        oldestLoadedIndex = newStart;
    }

    // ---- Appending new messages ----

    private void appendUserText(String text) {
        appendRecord("You: " + text);
    }

    private void appendAIResult(AIResult result) {
        if (result.imageData != null) {
            appendRecord(BubbleList.IMG_MARKER + result.imageData + BubbleList.FIELD_SEP + result.text);
        } else {
            appendRecord("Universe AI: " + result.text);
        }
    }

    private void appendRecord(String record) {
        String stamped = BubbleList.timestampPrefix(currentTimeHHMM()) + record;
        bubbles.addMessage(stamped);
        Storage.appendRecord(STORE_HISTORY, stamped);
        bubbles.scrollToEnd(getWidth(), visibleAreaHeight());
        repaint();
    }

    /**
     * "HH:MM" in 24-hour time for the device's local clock. Falls back to
     * empty (no timestamp shown) rather than throwing if Calendar behaves
     * oddly on a given handset - a missing timestamp is harmless, a crash
     * on every single message would not be.
     */
    private String currentTimeHHMM() {
        try {
            Calendar cal = Calendar.getInstance();
            int h = cal.get(Calendar.HOUR_OF_DAY);
            int m = cal.get(Calendar.MINUTE);
            StringBuffer sb = new StringBuffer();
            if (h < 10) sb.append('0');
            sb.append(h).append(':');
            if (m < 10) sb.append('0');
            sb.append(m);
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private int visibleAreaHeight() {
        return Math.max(1, getHeight() - 28 - 24); // must match paint()'s top=28 / bottom=h-24
    }

    // ---- Drawing ----

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        Font bold = Theme.monoBold();
        Font mono = Theme.mono();

        // ---- Header ----
        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, 22);
        g.setFont(bold);
        g.setColor(Theme.ACCENT);
        g.drawString("universe-ai", 6, 4, Graphics.TOP | Graphics.LEFT);
        g.setFont(mono);
        g.setColor(Theme.MUTED);
        g.drawString("chat", w - 6, 4, Graphics.TOP | Graphics.RIGHT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 22, w, 22);

        int top = 28;
        int bottom = h - 24;
        bubbles.draw(g, top, bottom, w);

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
        bubbles.invalidate(); // force re-layout on next paint
    }

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        int visibleHeight = visibleAreaHeight();
        int w = getWidth();

        if (action == Canvas.UP) {
            if (bubbles.getScrollOffset() == 0) {
                loadOlderHistoryIfAvailable();
            }
            bubbles.scrollUp(1);
            repaint();
        } else if (action == Canvas.DOWN) {
            bubbles.scrollDown(1, w, visibleHeight);
            repaint();
        } else if (action == Canvas.LEFT) {
            // page jump up - several blocks at once, for long histories
            if (bubbles.getScrollOffset() == 0) {
                loadOlderHistoryIfAvailable();
            }
            bubbles.scrollUp(PAGE_JUMP);
            repaint();
        } else if (action == Canvas.RIGHT) {
            // page jump down
            bubbles.scrollDown(PAGE_JUMP, w, visibleHeight);
            repaint();
        } else if (keyCode == Canvas.KEY_NUM0 || action == Canvas.FIRE) {
            openInput();
        } else if (keyCode == Canvas.KEY_POUND) {
            openHistoryView();
        } else if (keyCode == Canvas.KEY_NUM1) {
            rateLast(true);
        } else if (keyCode == Canvas.KEY_NUM3) {
            rateLast(false);
        } else if (keyCode == Canvas.KEY_STAR) {
            viewLastImageFullscreen();
        }
    }

    private void openInput() {
        TextBox box = new TextBox("Type your message", "", 160, TextField.ANY);
        box.addCommand(new Command("Send", Command.OK, 1));
        box.addCommand(new Command("Cancel", Command.CANCEL, 2));
        final ChatScreen self = this;
        box.setCommandListener(new CommandListener() {
            public void commandAction(Command c, Displayable d) {
                if (c.getCommandType() == Command.OK) {
                    self.handleUserInput(((TextBox) d).getString());
                }
                midlet.getDisplay().setCurrent(self);
            }
        });
        midlet.getDisplay().setCurrent(box);
    }

    private void handleUserInput(String text) {
        if (text == null || text.trim().length() == 0) {
            return;
        }
        if (waitingForReply) {
            Alert a = new Alert("Universe AI", "Still waiting for the last reply...", null, AlertType.INFO);
            a.setTimeout(1000);
            midlet.getDisplay().setCurrent(a, this);
            return;
        }
        stopAnimation(); // a new message means the last bubble is no longer "live"

        String trimmed = text.trim();
        int sp = trimmed.indexOf(' ');
        pendingCommand = (sp >= 0 ? trimmed.substring(0, sp) : trimmed).toLowerCase();
        pendingArgs = sp >= 0 ? trimmed.substring(sp + 1).trim() : "";

        appendUserText(text);
        appendThinkingPlaceholder();
        waitingForReply = true;

        final ChatScreen self = this;
        aiManager.processAsync(text, new AIManager.ResultCallback() {
            public void onResult(final AIResult result) {
                // background thread - hop back to the UI thread before touching screen state
                midlet.getDisplay().callSerially(new Runnable() {
                    public void run() {
                        self.resolveThinkingPlaceholder(result);
                    }
                });
            }
        });
    }

    /** Adds a transient "..." bubble while DSpark/offline routing runs in the background. Not persisted. */
    private void appendThinkingPlaceholder() {
        bubbles.addMessage("Universe AI: ...");
        bubbles.scrollToEnd(getWidth(), visibleAreaHeight());
        repaint();
    }

    /** Swaps the placeholder for the real reply once AIManager finishes routing it. */
    private void resolveThinkingPlaceholder(AIResult result) {
        bubbles.removeLast();
        lastAIResult = result;

        // A null/empty result should never leave the user staring at a removed
        // placeholder with no explanation - always leave a visible message behind.
        if (result == null || result.text == null || result.text.length() == 0) {
            waitingForReply = false;
            appendRecord("Universe AI: Sorry, I couldn't process that. Please try again.");
            return;
        }

        // A real reply is confirmed at this point - fire the (optional) alert
        // once here, regardless of which display path below it then takes.
        SoundUtil.playReplyAlert();

        // A "Type: media" plugin was just called with the user's raw args as
        // "<frame> <totalFrames>" (its own single-shot convention) - but here
        // those args actually meant "<totalFrames> <fps>" for live playback, so
        // `result`'s image is very likely the WRONG frame. Don't show it; let
        // startAnimation() fetch the real frame 0 and take over from here.
        if (result.imageData != null && aiManager.getPluginManager().isAnimatable(pendingCommand)) {
            waitingForReply = false;
            startAnimation(pendingCommand, pendingArgs);
            return;
        }

        // Images and cached/prefetched instant answers reveal immediately -
        // typing those out would just slow down what should feel instant.
        if (result.imageData != null || "cache".equals(result.source) || "prefetch".equals(result.source)) {
            waitingForReply = false;
            appendAIResult(result);
            if (result.imageData != null) {
                lastImageCommand = pendingCommand;
                openFullscreenView(result); // auto-open, per "both" - also reachable later via '*'
            }
            return;
        }

        revealProgressively(result);
    }

    /**
     * Types the reply out like a terminal - one (or a few) characters at a
     * time with a trailing cursor block, closer to how Claude's own token
     * stream reads than the old word-at-a-time reveal. The text itself still
     * arrives complete up front (this is a single HTTP GET / offline lookup,
     * not a real token stream), but revealing it character-by-character is
     * far more responsive-feeling on a slow feature-phone screen than a long
     * pause followed by a wall of text - and it matches this app's existing
     * terminal-prompt visual theme (see Theme.java's near-black/monospace look).
     */
    private void revealProgressively(final AIResult result) {
        final String full = result.text;
        final String cursor = "_"; // ASCII on purpose - full-block glyphs are missing on some low-end feature-phone fonts
        final String tsPrefix = BubbleList.timestampPrefix(currentTimeHHMM());
        bubbles.addMessage(tsPrefix + "Universe AI: ");
        Storage.appendRecord(STORE_HISTORY, tsPrefix + "Universe AI: " + full);

        Thread t = new Thread(new Runnable() {
            public void run() {
                int len = full.length();
                StringBuffer shown = new StringBuffer();
                int i = 0;
                while (i < len) {
                    // A couple of chars per tick keeps total reveal time reasonable on
                    // long replies without losing the character-stream feel - one
                    // callSerially per single char on a 300+ char reply is wasted work.
                    int chunk = i < 40 ? 1 : 2;
                    for (int c = 0; c < chunk && i < len; c++, i++) {
                        shown.append(full.charAt(i));
                    }
                    final String snapshot = shown.toString();
                    final boolean isLast = (i >= len);
                    midlet.getDisplay().callSerially(new Runnable() {
                        public void run() {
                            bubbles.updateLast(tsPrefix + "Universe AI: " + snapshot + (isLast ? "" : cursor));
                            bubbles.scrollToEnd(getWidth(), visibleAreaHeight());
                            repaint();
                            if (isLast) {
                                waitingForReply = false;
                            }
                        }
                    });
                    // First stretch appears fast, then settles into a readable pace.
                    try {
                        Thread.sleep(i < 20 ? 12 : 28);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
                if (len == 0) {
                    // Empty reply - nothing to type, just clear waitingForReply.
                    midlet.getDisplay().callSerially(new Runnable() {
                        public void run() {
                            bubbles.updateLast(tsPrefix + "Universe AI: ");
                            waitingForReply = false;
                        }
                    });
                }
            }
        });
        t.start();
    }

    // ---- Live animation for "Type: media" plugins ----
    //
    // Deliberately does NOT store all frames anywhere: each tick regenerates the
    // next frame on demand via the same plugin call the user could type by hand
    // (PluginManager.execute(command, "<frame> <totalFrames>")) and overwrites
    // the same bubble in place with BubbleList.updateLast(), exactly like the
    // existing typewriter reveal does for text. That keeps memory use and the
    // persisted chat_history record both O(1) no matter how many frames or how
    // long playback runs - a 30-frame clip and a 300-frame clip cost the same.

    /**
     * Starts (or restarts) live playback. args is "[totalFrames] [fps] [extra...]",
     * all optional. Anything past totalFrames/fps (e.g. width/height/style for
     * the built-in videogen plugin) is opaque to ChatScreen - it's just carried
     * along unchanged and appended to every "<frame> <totalFrames>" call so the
     * plugin sees the same extra tokens on frame 0 as on every frame after it.
     */
    private void startAnimation(final String command, String args) {
        int totalFrames = ANIM_DEFAULT_FRAMES;
        int fps = ANIM_DEFAULT_FPS;
        Vector nums = StringUtil.split(args.trim(), ' ');
        if (nums.size() > 0 && ((String) nums.elementAt(0)).length() > 0) {
            try {
                totalFrames = Integer.parseInt((String) nums.elementAt(0));
            } catch (NumberFormatException e) {
                // keep default
            }
        }
        if (nums.size() > 1) {
            try {
                fps = Integer.parseInt((String) nums.elementAt(1));
            } catch (NumberFormatException e) {
                // keep default
            }
        }
        totalFrames = clamp(totalFrames, ANIM_MIN_FRAMES, ANIM_MAX_FRAMES);
        fps = clamp(fps, ANIM_MIN_FPS, ANIM_MAX_FPS);

        final StringBuffer extraBuf = new StringBuffer();
        for (int i = 2; i < nums.size(); i++) {
            extraBuf.append(' ').append((String) nums.elementAt(i));
        }
        final String extra = extraBuf.toString(); // e.g. " 32 24 wave" or "" if the user gave none

        // Real frame 0, fetched explicitly rather than trusting whatever the
        // user's raw args happened to render under the plugin's own convention.
        AIResult frame0 = aiManager.getPluginManager().execute(command, "0 " + totalFrames + extra);
        if (frame0 == null || frame0.imageData == null) {
            // Plugin errored out (bad JS, etc.) - fall back to a plain error bubble.
            appendRecord("Universe AI: " + (frame0 != null ? frame0.text : "[" + command + "] animation failed to start."));
            return;
        }
        appendAIResult(frame0);
        lastAIResult = frame0;
        lastImageCommand = command;

        stopAnimation();
        final int myGeneration = ++animGeneration;
        final int total = totalFrames;
        final long periodMs = 1000L / fps;

        animTimer = new Timer();
        animTimer.schedule(new TimerTask() {
            int frame = 1; // frame 0 is already on screen as the bubble startAnimation was called after

            public void run() {
                if (myGeneration != animGeneration) {
                    cancel(); // this session was superseded/stopped - stop scheduling further ticks
                    return;
                }
                final AIResult frameResult = aiManager.getPluginManager().execute(command, frame + " " + total + extra);
                frame = (frame + 1) % total;

                midlet.getDisplay().callSerially(new Runnable() {
                    public void run() {
                        // Re-check after hopping threads too - the UI-thread state
                        // may have moved on (new message, screen left) since this
                        // tick was computed on the timer thread.
                        if (myGeneration != animGeneration || frameResult == null || frameResult.imageData == null) {
                            return;
                        }
                        bubbles.updateLast(BubbleList.IMG_MARKER + frameResult.imageData
                                + BubbleList.FIELD_SEP + frameResult.text);
                        lastAIResult = frameResult;
                        repaint();
                    }
                });
            }
        }, periodMs, periodMs);
    }

    private void stopAnimation() {
        animGeneration++; // invalidate any in-flight tick from the old session
        if (animTimer != null) {
            animTimer.cancel();
            animTimer = null;
        }
    }

    private int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** Canvas lifecycle hook - fires when this screen stops being the visible one (back, history, etc). */
    protected void hideNotify() {
        stopAnimation();
    }

    private void rateLast(boolean up) {
        if (lastAIResult == null) {
            return;
        }
        aiManager.rate(lastAIResult, up);
        Alert a = new Alert("Feedback", up ? "Thanks - marked helpful." : "Thanks - marked not helpful.",
                null, AlertType.CONFIRMATION);
        a.setTimeout(1000);
        midlet.getDisplay().setCurrent(a, this);
    }

    private void openHistoryView() {
        midlet.getDisplay().setCurrent(new HistoryScreen(midlet, mainMenu));
    }

    /**
     * AIResult only carries an lcdui Image + an ImageCodec-encoded hex string,
     * never the JSImage itself - decode the string back into pixels so
     * ExportScreen/ExportHelper/FullScreenViewer (which need real getPixel
     * access) can use it.
     */
    private void exportLastImage() {
        if (lastAIResult == null || lastAIResult.imageData == null) {
            Alert a = new Alert("Export", "No image in the last reply to export.", null, AlertType.INFO);
            a.setTimeout(2000);
            midlet.getDisplay().setCurrent(a, this);
            return;
        }
        JSEngine.JSImage img = ImageCodec.decodeToJSImage(lastAIResult.imageData);
        if (img == null) {
            Alert a = new Alert("Export", "Could not decode last image.", null, AlertType.ERROR);
            a.setTimeout(2000);
            midlet.getDisplay().setCurrent(a, this);
            return;
        }
        midlet.getDisplay().setCurrent(new ExportScreen(midlet, mainMenu, img, "chat_image", sourceCodeFor(lastImageCommand)));
    }

    /** Manual, on-demand open of the fullscreen viewer for the last image reply (key '*'). */
    private void viewLastImageFullscreen() {
        if (lastAIResult == null || lastAIResult.imageData == null) {
            Alert a = new Alert("View", "No image in the last reply to view.", null, AlertType.INFO);
            a.setTimeout(2000);
            midlet.getDisplay().setCurrent(a, this);
            return;
        }
        openFullscreenView(lastAIResult);
    }

    /** Shared auto-open (right after a reply) / manual-open (via '*') path for the fullscreen viewer. */
    private void openFullscreenView(AIResult result) {
        JSEngine.JSImage img = ImageCodec.decodeToJSImage(result.imageData);
        if (img == null) {
            return;
        }
        String label = (lastImageCommand != null && lastImageCommand.length() > 0) ? lastImageCommand : "chat_image";
        midlet.getDisplay().setCurrent(new FullScreenViewer(midlet, mainMenu, this, img, label, sourceCodeFor(lastImageCommand)));
    }

    /** Looks up the raw JS source for a command, if it's still an installed plugin. Null is fine - callers treat it as "unknown". */
    private String sourceCodeFor(String command) {
        if (command == null || command.length() == 0) {
            return null;
        }
        Plugin p = aiManager.getPluginManager().getPlugin(command);
        return p != null ? p.jsCode : null;
    }

    /**
     * Batch export: walks the entire persisted chat_history store (not just what's
     * currently paged into `bubbles`) and saves every image reply as its own PNG
     * via the same ImageExporter/UniverseAI/Exports/ path single-image export
     * already uses. One bad/undecodable record doesn't stop the rest - each is
     * independent, so a corrupted entry is just counted as failed.
     */
    private void exportAllImages() {
        Vector records = Storage.loadAllValues(STORE_HISTORY);
        ImageExporter exporter = new ImageExporter();
        int saved = 0;
        int failed = 0;
        for (int i = 0; i < records.size(); i++) {
            String rec = BubbleList.stripTimestamp((String) records.elementAt(i));
            if (!rec.startsWith(BubbleList.IMG_MARKER)) {
                continue;
            }
            String rest = rec.substring(BubbleList.IMG_MARKER.length());
            int sep = rest.indexOf(BubbleList.FIELD_SEP);
            String imageData = sep >= 0 ? rest.substring(0, sep) : rest;
            JSEngine.JSImage img = ImageCodec.decodeToJSImage(imageData);
            if (img == null) {
                failed++;
                continue;
            }
            ImageExporter.ExportResult res = exporter.savePNG(img, "chat_image_" + (saved + failed + 1));
            if (res.success) {
                saved++;
            } else {
                failed++;
            }
        }

        String msg;
        if (saved == 0 && failed == 0) {
            msg = "No images found in chat history.";
        } else {
            msg = "Exported " + saved + " image(s) to UniverseAI/Exports/"
                    + (failed > 0 ? " (" + failed + " could not be decoded)" : "");
        }
        Alert a = new Alert("Export", msg, null, AlertType.CONFIRMATION);
        a.setTimeout(3000);
        midlet.getDisplay().setCurrent(a, this);
    }

    public void commandAction(Command c, Displayable d) {
        if (c == typeCmd) {
            openInput();
        } else if (c == backCmd) {
            midlet.getDisplay().setCurrent(mainMenu);
        } else if (c == historyCmd) {
            openHistoryView();
        } else if (c == exportImgCmd) {
            exportLastImage();
        } else if (c == exportAllImgCmd) {
            exportAllImages();
        }
    }
}