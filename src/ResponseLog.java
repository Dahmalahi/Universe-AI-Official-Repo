package com.universeai;

import java.util.*;

/**
 * Full, unfiltered transcript log: every question Universe AI is asked,
 * paired with the response actually shown, appended to a plain text file -
 * "responses.txt" - independent of KnowledgeBase's curated corpus.txt.
 *
 * corpus.txt only ever grows from a handful of deliberately-chosen paths
 * (explicit "learn", search results, DSpark folds) and is keyword-tagged
 * for fuzzy retrieval - it's a knowledge base, not a diary. This is a plain
 * running log instead: every reply, from every source (builtin, plugin,
 * knowledge, chat, llm, system - process() logs the final AIResult no
 * matter which branch produced it), one line per turn, in the order they
 * happened. It exists for reading back later - reviewing what the AI has
 * actually been saying, or pulling responses.txt off the device to skim
 * a session - not for retrieval, so it's never scored or queried at runtime.
 *
 * Same two-tier storage as KnowledgeBase, and for the same reason: a
 * running transcript can grow large over a long-lived install, so JSR-75
 * ("fast road", see FileStore) is used when a writable filesystem root
 * exists; RMS ("slow road", see Storage) is the fallback, capped, when it
 * doesn't. See KnowledgeBase's own class comment for the fuller rationale
 * behind that split - this mirrors it rather than re-explaining it.
 */
public class ResponseLog {

    private static final String LOG_DIR = "UniverseAI";
    private static final String LOG_FILE = "responses.txt";
    private static final String RMS_LOG = "response_log_db";
    private static final int MAX_RMS_LOG = 200; // RMS is the small/slow road - keep it bounded

    private String logFileUrl;     // null if JSR-75 unavailable/unusable on this device
    private Vector rmsLogCache;    // only populated when logFileUrl is null - small enough to hold in RAM

    public ResponseLog() {
        setupStorage();
    }

    private void setupStorage() {
        String root = FileStore.findWritableRoot();
        if (root == null) {
            logFileUrl = null;
            loadRmsLogCache();
            return;
        }
        try {
            String dirUrl = root + LOG_DIR + "/";
            FileStore.ensureDir(dirUrl);
            String fileUrl = dirUrl + LOG_FILE;
            FileStore.ensureFile(fileUrl);
            logFileUrl = fileUrl;
        } catch (Exception e) {
            // JSR-75 looked available but failed in practice (e.g. no card inserted) -
            // degrade to RMS rather than losing the transcript altogether
            logFileUrl = null;
            loadRmsLogCache();
        }
    }

    /** Human-readable diagnostic, exposed via the "status" built-in command. */
    public String describeLog() {
        if (logFileUrl != null) {
            return "Response log: every reply saved to " + logFileUrl + " (JSR-75, fast road).";
        }
        int logged = rmsLogCache != null ? rmsLogCache.size() : 0;
        return "Response log: " + logged + " turn(s) saved in RMS (slow road, capped at "
                + MAX_RMS_LOG + " - no memory card / JSR-75 filesystem found).";
    }

    /** Appends one "question -> response" turn. Best-effort - a logging failure never surfaces to the user. */
    public void record(String question, String response) {
        if (response == null || response.trim().length() == 0) {
            return;
        }
        String line = System.currentTimeMillis() + " | Q: " + oneLine(question) + " | A: " + oneLine(response);
        if (logFileUrl != null) {
            try {
                FileStore.appendLine(logFileUrl, line);
            } catch (Exception e) {
                // best-effort - losing one logged turn isn't worth surfacing to the user
            }
        } else {
            try {
                Storage.appendRecord(RMS_LOG, line);
                if (rmsLogCache != null) {
                    rmsLogCache.addElement(line);
                    trimRmsCacheIfNeeded();
                }
            } catch (Exception e) {
                // best-effort
            }
        }
    }

    /**
     * Last n turns, most recent last - for the in-app "log" command. Reads
     * via a small ring buffer over streamLines() rather than FileStore's
     * readAll(), the same reason KnowledgeBase never readAll()s corpus.txt:
     * this transcript is meant to grow unbounded over a long-lived install,
     * so nothing here should ever require the whole file to fit in RAM.
     */
    public Vector tail(int n) {
        if (n <= 0) {
            n = 5;
        }
        final int cap = n;
        Vector ring = new Vector();
        if (logFileUrl != null) {
            final Vector out = ring;
            try {
                FileStore.streamLines(logFileUrl, new FileStore.LineHandler() {
                    public boolean onLine(String line) {
                        out.addElement(line);
                        if (out.size() > cap) {
                            out.removeElementAt(0);
                        }
                        return true;
                    }
                });
            } catch (Exception e) {
                // best-effort - partial/empty tail is fine, never worth surfacing as an error
            }
            return ring;
        }
        if (rmsLogCache != null) {
            int start = rmsLogCache.size() - n;
            if (start < 0) {
                start = 0;
            }
            for (int i = start; i < rmsLogCache.size(); i++) {
                ring.addElement(rmsLogCache.elementAt(i));
            }
        }
        return ring;
    }

    private void trimRmsCacheIfNeeded() {
        if (rmsLogCache.size() <= MAX_RMS_LOG) {
            return;
        }
        // Drop the oldest turns first - RMS is the small/slow tier on purpose.
        // Rebuilding the whole store is O(n), but this only runs right after
        // crossing the cap (rare), never on the common logging path.
        int drop = rmsLogCache.size() - MAX_RMS_LOG;
        for (int i = 0; i < drop; i++) {
            rmsLogCache.removeElementAt(0);
        }
        Storage.deleteAll(RMS_LOG);
        for (int i = 0; i < rmsLogCache.size(); i++) {
            Storage.appendRecord(RMS_LOG, (String) rmsLogCache.elementAt(i));
        }
    }

    private void loadRmsLogCache() {
        rmsLogCache = Storage.loadAllValues(RMS_LOG);
    }

    private String oneLine(String s) {
        // one turn per line - collapse any newlines a multi-line reply might contain
        if (s == null) {
            return "";
        }
        StringBuffer sb = new StringBuffer(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(c == '\n' || c == '\r' ? ' ' : c);
        }
        return sb.toString().trim();
    }
}
