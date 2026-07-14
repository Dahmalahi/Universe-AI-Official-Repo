package com.universeai;

import javax.microedition.lcdui.*;
import java.io.OutputStream;
import java.util.Vector;

/**
 * Checks for a newer Universe AI build (AppUpdateChecker) and, if one exists,
 * downloads it straight to the same storage location the rest of the app
 * already uses (FileStore.findWritableRoot() - whatever the user picked on
 * first run, or the first writable root found) with a progress bar. No
 * separate "choose where to save it" step - one button press starts the
 * download, since there's already exactly one place this app calls home.
 *
 * Important, deliberately surfaced to the user rather than left implicit:
 * Java ME has no API for a MIDlet to install a new version of itself. Once
 * the .jar lands on storage, the user still has to open their phone's own
 * file manager and select it to trigger the OTA install prompt - this screen
 * gets the file onto the device, it can't finish the install for them.
 */
public class UpdateScreen extends Canvas implements CommandListener {

    private static final int STATE_CHECKING = 0;
    private static final int STATE_UP_TO_DATE = 1;
    private static final int STATE_UPDATE_INFO = 2;
    private static final int STATE_DOWNLOADING = 3;
    private static final int STATE_DONE = 4;
    private static final int STATE_ERROR = 5;
    /** No JSR-75 writable storage at all - can't save a downloaded .jar anywhere the phone's own file manager could find it. */
    private static final int STATE_NO_STORAGE = 6;

    /** Sanity ceiling, not a memory ceiling - the download is streamed straight to storage
     * a chunk at a time (see FileStore.openForOverwrite), so this just guards against an
     * infinite/corrupted response filling up the card. */
    private static final long MAX_DOWNLOAD_BYTES = 8L * 1024L * 1024L;

    private static final int ERROR_RED = 0xE05A4E;

    private UniverseAI midlet;
    private MainCanvas returnTo;

    private int state = STATE_CHECKING;
    private String errorMessage = "";
    private AppUpdateChecker.UpdateResult result;

    private volatile boolean cancelled = false;
    private long downloadedBytes = 0;
    private long downloadTotalBytes = -1;
    private String savedPath = "";

    private Command backCmd;

    public UpdateScreen(UniverseAI midlet, MainCanvas returnTo) {
        this.midlet = midlet;
        this.returnTo = returnTo;

        setFullScreenMode(true);

        backCmd = new Command("Back", Command.BACK, 1);
        addCommand(backCmd);
        setCommandListener(this);

        startCheck();
    }

    /**
     * Same screen, but skips its own network check when the caller already has a fresh result
     * (e.g. AIManager's "update" command already called AppUpdateChecker.check() to decide
     * whether to open this screen at all - re-checking here would just be a second, redundant
     * network round trip for the same answer).
     */
    public UpdateScreen(UniverseAI midlet, MainCanvas returnTo, AppUpdateChecker.UpdateResult preloadedResult) {
        this.midlet = midlet;
        this.returnTo = returnTo;

        setFullScreenMode(true);

        backCmd = new Command("Back", Command.BACK, 1);
        addCommand(backCmd);
        setCommandListener(this);

        result = preloadedResult;
        state = (preloadedResult.checked && preloadedResult.updateAvailable) ? STATE_UPDATE_INFO : STATE_UP_TO_DATE;
    }

    // ---- Update check ----

    private void startCheck() {
        state = STATE_CHECKING;
        Thread t = new Thread(new Runnable() {
            public void run() {
                final AppUpdateChecker.UpdateResult r = AppUpdateChecker.check(midlet);
                midlet.getDisplay().callSerially(new Runnable() {
                    public void run() {
                        result = r;
                        if (!r.checked) {
                            state = STATE_ERROR;
                            errorMessage = "Couldn't reach the update server. Check your connection and try again.";
                        } else if (!r.updateAvailable) {
                            state = STATE_UP_TO_DATE;
                        } else {
                            state = STATE_UPDATE_INFO;
                        }
                        repaint();
                    }
                });
            }
        });
        t.start();
        repaint();
    }

    // ---- Downloading straight to the app's existing storage location ----

    /** Looks up the human-readable label (e.g. "SDCard0/") for a root URL FileStore already resolved, for display only. */
    private String rootLabelFor(String rootUrl) {
        Vector roots = FileStore.listWritableRoots();
        for (int i = 0; i < roots.size(); i++) {
            FileStore.RootInfo info = (FileStore.RootInfo) roots.elementAt(i);
            if (info.url.equals(rootUrl)) {
                return info.label;
            }
        }
        return "storage/";
    }

    private void beginDownload() {
        String rootUrl = FileStore.findWritableRoot();
        if (rootUrl == null) {
            state = STATE_NO_STORAGE;
            repaint();
            return;
        }
        final String finalRootUrl = rootUrl;
        final String finalLabel = rootLabelFor(rootUrl);

        cancelled = false;
        downloadedBytes = 0;
        downloadTotalBytes = -1;
        state = STATE_DOWNLOADING;
        repaint();

        Thread t = new Thread(new Runnable() {
            public void run() {
                runDownload(finalRootUrl, finalLabel);
            }
        });
        t.start();
    }

    private void runDownload(String rootUrl, String rootLabel) {
        final String downloadUrl = AppUpdateChecker.downloadUrl(result.downloadFilename);
        final String dirUrl = rootUrl + "UniverseAI/Updates/";
        final String fileUrl = dirUrl + result.downloadFilename;

        OutputStream out = null;
        boolean ok = false;
        try {
            FileStore.ensureDir(rootUrl + "UniverseAI/");
            FileStore.ensureDir(dirUrl);
            out = FileStore.openForOverwrite(fileUrl);

            final OutputStream finalOut = out;
            long written = HttpHelper.downloadToStream(downloadUrl, finalOut, MAX_DOWNLOAD_BYTES,
                    new HttpHelper.ProgressListener() {
                        public void onProgress(long bytesSoFar, long total) {
                            if (cancelled) {
                                // Deliberately thrown, not just returned - downloadToStream's
                                // catch(Exception) around the whole read loop treats this exactly
                                // like any other failed attempt and aborts cleanly. See the class
                                // comment on why this screen doesn't build a separate cancel path.
                                throw new RuntimeException("cancelled by user");
                            }
                            downloadedBytes = bytesSoFar;
                            downloadTotalBytes = total;
                            midlet.getDisplay().callSerially(new Runnable() {
                                public void run() {
                                    if (state == STATE_DOWNLOADING) {
                                        repaint();
                                    }
                                }
                            });
                        }
                    });
            ok = written >= 0;
        } catch (Exception e) {
            ok = false;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignore) {
                }
            }
        }

        final boolean success = ok && !cancelled;
        if (!success) {
            // Partial/failed file left behind isn't useful and could confuse a later
            // file-manager install attempt - clean it up rather than leave it around.
            try {
                FileStore.deleteFile(fileUrl);
            } catch (Exception ignore) {
            }
        }
        final String finalPath = rootLabel + "UniverseAI/Updates/" + result.downloadFilename;
        final boolean wasCancelled = cancelled;

        midlet.getDisplay().callSerially(new Runnable() {
            public void run() {
                if (wasCancelled) {
                    // User backed out mid-download - just return them to the main menu
                    // quietly rather than showing a done/error screen for something they
                    // deliberately walked away from.
                    midlet.getDisplay().setCurrent(returnTo);
                    return;
                }
                if (success) {
                    savedPath = finalPath;
                    state = STATE_DONE;
                } else {
                    state = STATE_ERROR;
                    errorMessage = "Download failed or was interrupted. Try again.";
                }
                repaint();
            }
        });
    }

    // ---- Drawing ----

    protected void paint(Graphics g) {
        int w = getWidth();
        int h = getHeight();

        g.setColor(Theme.BG);
        g.fillRect(0, 0, w, h);

        Font bold = Theme.monoBold();
        Font mono = Theme.mono();

        g.setColor(Theme.HEADER_BG);
        g.fillRect(0, 0, w, 36);
        g.setFont(bold);
        g.setColor(Theme.ACCENT);
        g.drawString("universe-ai", 8, 8, Graphics.TOP | Graphics.LEFT);
        g.setFont(mono);
        g.setColor(Theme.MUTED);
        g.drawString("check for updates", 8, 22, Graphics.TOP | Graphics.LEFT);
        g.setColor(Theme.BORDER);
        g.drawLine(0, 36, w, 36);

        int y = 48;
        g.setFont(mono);

        switch (state) {
            case STATE_CHECKING:
                g.setColor(Theme.MUTED_BRIGHT);
                g.drawString("Checking for updates...", 8, y, Graphics.TOP | Graphics.LEFT);
                break;

            case STATE_UP_TO_DATE:
                g.setColor(Theme.ACCENT);
                g.drawString("You're up to date.", 8, y, Graphics.TOP | Graphics.LEFT);
                g.setColor(Theme.MUTED_BRIGHT);
                g.drawString("Running version " + result.currentVersion, 8, y + 18, Graphics.TOP | Graphics.LEFT);
                break;

            case STATE_UPDATE_INFO:
                y = drawUpdateInfo(g, w, y, mono, bold);
                break;

            case STATE_DOWNLOADING:
                drawDownloadProgress(g, w, y, mono);
                break;

            case STATE_DONE:
                y = drawWrapped(g, "Saved! You're all set.", 8, y, w - 16, bold, Theme.ACCENT);
                y += 6;
                y = drawWrapped(g, savedPath, 8, y, w - 16, mono, Theme.MUTED_BRIGHT);
                y += 10;
                y = drawWrapped(g,
                        "Last step: open your phone's own file manager, find this file, and select it to install - Universe AI can't finish that part for you.",
                        8, y, w - 16, mono, Theme.MUTED);
                break;

            case STATE_ERROR:
                y = drawWrapped(g, errorMessage, 8, y, w - 16, mono, ERROR_RED);
                y += 10;
                y = drawWrapped(g, "Press Fire to try again.", 8, y, w - 16, mono, Theme.MUTED);
                break;

            case STATE_NO_STORAGE:
                y = drawWrapped(g, "Can't save the update here.", 8, y, w - 16, bold, ERROR_RED);
                y += 6;
                y = drawWrapped(g, "This phone doesn't expose file storage this app can write a downloadable file to. Try downloading the update from a computer instead.", 8, y, w - 16, mono, Theme.MUTED);
                break;
        }

        // ---- Footer ----
        g.setColor(Theme.FOOTER_BG);
        g.fillRect(0, h - 22, w, 22);
        g.setColor(Theme.BORDER);
        g.drawLine(0, h - 22, w, h - 22);
        g.setFont(mono);
        g.setColor(Theme.MUTED);
        String footer = footerText();
        g.drawString(footer, w / 2, h - 16, Graphics.TOP | Graphics.HCENTER);
    }

    private String footerText() {
        switch (state) {
            case STATE_UPDATE_INFO:
                return "fire=download now, back=cancel";
            case STATE_DOWNLOADING:
                return "back=cancel download";
            case STATE_ERROR:
                return "fire=retry, back=menu";
            default:
                return "back=main menu";
        }
    }

    /**
     * Encouraging update-info screen: leads with the good news, lists the admin's
     * own changelog as a plain "- " bulleted feature list (ASCII only - no unicode
     * bullet glyph, since old feature-phone Canvas fonts commonly lack glyph
     * coverage past ASCII), then a warm call to action. Every line is still a
     * real fact (real version numbers, the admin's own changelog text, a real
     * size) - "encouraging" means the framing, not inventing reasons to update.
     */
    private int drawUpdateInfo(Graphics g, int w, int startY, Font mono, Font bold) {
        int y = startY;
        y = drawWrapped(g, "Update available!", 8, y, w - 16, bold, Theme.ACCENT);
        y += 4;
        y = drawWrapped(g, result.currentVersion + " -> " + result.latestVersion, 8, y, w - 16, mono, Theme.MUTED_BRIGHT);
        y += 8;

        Vector features = AppUpdateChecker.featureList(result.changelog);
        if (features.size() > 0) {
            y = drawWrapped(g, "Here's what you'll get:", 8, y, w - 16, mono, Theme.MUTED_BRIGHT);
            y += 2;
            for (int i = 0; i < features.size(); i++) {
                y = drawWrapped(g, "- " + (String) features.elementAt(i), 12, y, w - 20, mono, Theme.MUTED_BRIGHT);
            }
            y += 4;
        }

        if (result.sizeBytes >= 0) {
            y = drawWrapped(g, "Just " + (result.sizeBytes / 1024) + "KB to grab.", 8, y, w - 16, mono, Theme.MUTED);
            y += 6;
        }
        y = drawWrapped(g, "Press Fire to download it now - worth the minute it takes.", 8, y + 4, w - 16, mono, Theme.ACCENT);
        return y;
    }

    private void drawDownloadProgress(Graphics g, int w, int startY, Font mono) {
        g.setColor(Theme.MUTED_BRIGHT);
        g.drawString("Downloading " + result.latestVersion + "...", 8, startY, Graphics.TOP | Graphics.LEFT);

        int barX = 8;
        int barY = startY + 26;
        int barW = w - 16;
        int barH = 14;

        g.setColor(Theme.BORDER);
        g.drawRect(barX, barY, barW, barH);

        int percent = 0;
        if (downloadTotalBytes > 0) {
            percent = (int) ((downloadedBytes * 100) / downloadTotalBytes);
            if (percent > 100) {
                percent = 100;
            }
        }
        int fillW = downloadTotalBytes > 0 ? (barW * percent) / 100 : 0;
        if (fillW > 0) {
            g.setColor(Theme.ACCENT);
            g.fillRect(barX + 1, barY + 1, Math.max(0, fillW - 2), barH - 2);
        }

        g.setColor(Theme.MUTED);
        String status = downloadTotalBytes > 0
                ? percent + "% (" + (downloadedBytes / 1024) + "KB / " + (downloadTotalBytes / 1024) + "KB)"
                : (downloadedBytes / 1024) + "KB (size unknown)";
        g.drawString(status, barX, barY + barH + 8, Graphics.TOP | Graphics.LEFT);
    }

    /**
     * Simple word-wrap: draws `text` starting at (x,y) within maxWidth using font f/color, and
     * returns the y position just below the last line drawn - same pattern as other hand-rolled
     * LCDUI text screens in this app (there's no built-in wrapping TextBox suitable for this).
     */
    private int drawWrapped(Graphics g, String text, int x, int y, int maxWidth, Font f, int color) {
        g.setFont(f);
        g.setColor(color);
        int lineHeight = f.getHeight() + 2;
        String[] words = split(text, ' ');
        StringBuffer line = new StringBuffer();
        for (int i = 0; i < words.length; i++) {
            String candidate = line.length() == 0 ? words[i] : line + " " + words[i];
            if (f.stringWidth(candidate) > maxWidth && line.length() > 0) {
                g.drawString(line.toString(), x, y, Graphics.TOP | Graphics.LEFT);
                y += lineHeight;
                line = new StringBuffer(words[i]);
            } else {
                line = new StringBuffer(candidate);
            }
        }
        if (line.length() > 0) {
            g.drawString(line.toString(), x, y, Graphics.TOP | Graphics.LEFT);
            y += lineHeight;
        }
        return y;
    }

    private String[] split(String s, char delim) {
        Vector parts = StringUtil.split(s, delim);
        String[] out = new String[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            out[i] = (String) parts.elementAt(i);
        }
        return out;
    }

    // ---- Input ----

    protected void keyPressed(int keyCode) {
        int action = getGameAction(keyCode);
        if (action == Canvas.FIRE || keyCode == Canvas.KEY_NUM5) {
            handleFire();
        }
    }

    private void handleFire() {
        switch (state) {
            case STATE_UPDATE_INFO:
                beginDownload();
                break;
            case STATE_ERROR:
                startCheck();
                break;
            default:
                break;
        }
    }

    public void commandAction(Command c, Displayable d) {
        if (c == backCmd) {
            if (state == STATE_DOWNLOADING) {
                cancelled = true; // runDownload() notices this and returns to the main menu itself
                return;
            }
            midlet.getDisplay().setCurrent(returnTo);
        }
    }
}
