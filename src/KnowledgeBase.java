package com.universeai;

import java.util.*;
import java.io.*;

/**
 * Offline fuzzy-retrieval knowledge engine.
 *
 * AIManager's original "knowledge" Hashtable only ever answered exact
 * "what is X" / "who is X" phrasing. This adds a second, broader tier:
 * keyword-overlap matching against a corpus of "keywords|response" lines,
 * so a paraphrased question can still land on the right answer offline
 * instead of immediately needing the network.
 *
 * Storage tiers, in priority order:
 *  1. Bundled resource /res/corpus.txt - always present (shipped in the
 *     JAR), read-only seed data. This is the baseline every device has,
 *     regardless of JSR-75 support.
 *  2. JSR-75 FileConnection ("fast road", see FileStore) - if a writable
 *     filesystem root is found, an extended corpus file lives there,
 *     seeded once from the bundled resource and then grown over time via
 *     learn(). Reads are streamed line-by-line so this can grow far past
 *     anything that would be practical as RMS records.
 *  3. RMS ("slow road", see Storage) - only used when JSR-75 isn't
 *     available. Deliberately capped (MAX_RMS_LEARNED) since RMS is both
 *     slower per-record and much more limited in total capacity on most
 *     CLDC devices; this tier exists so offline learning still works
 *     everywhere, just modestly where there's no memory card to use.
 *
 * Lazy background indexing: query() used to stream+score every corpus line
 * on every call, bundled resource and extended tier alike. A low-priority
 * background thread now builds an in-memory keyword->lines index once at
 * startup (same source lines query() would have scanned anyway), so once
 * it's ready a query only has to score the handful of lines that actually
 * share a keyword with the input instead of the whole corpus. Until the
 * index is ready (a query can land in the first second or two of a cold
 * start) or if indexing fails, query() falls back to the original full
 * linear scan - correctness never depends on the index, it's purely a
 * speed-up once warm.
 */
public class KnowledgeBase {

    private static final String RESOURCE_CORPUS = "/res/corpus.txt";
    private static final String EXTENDED_DIR = "UniverseAI";
    private static final String EXTENDED_FILE = "corpus.txt";
    private static final String RMS_LEARNED = "learned_corpus_db";
    private static final int MAX_RMS_LEARNED = 150; // RMS is the slow/small road - keep it bounded
    private static final double DEFAULT_MIN_CONFIDENCE = 0.55; // below this, treat it as "no confident offline match"
    private static final double MIN_CONFIDENCE_FLOOR = 0.40;   // matches the wishlist's slider bounds
    private static final double MIN_CONFIDENCE_CEIL = 0.80;
    private static final String STORE_SETTINGS = "kb_settings_db";
    private static final String KEY_MIN_CONFIDENCE = "min_confidence";
    private static final int MAX_INDEXED_LINES = 3000; // background index size guard - beyond this, still correct, just via fallback scan

    private double minConfidence = DEFAULT_MIN_CONFIDENCE;

    public static class KBResult {
        public final String response;
        public final double confidence;

        public KBResult(String response, double confidence) {
            this.response = response;
            this.confidence = confidence;
        }
    }

    private String extendedFileUrl;   // null if JSR-75 unavailable/unusable on this device
    private Vector rmsLearnedCache;   // only populated when extendedFileUrl is null - RMS tier is small enough to hold in RAM

    private Hashtable index;               // keyword(lowercase) -> Vector<String> of "keywords|response" lines sharing it
    private volatile boolean indexReady = false;
    private Thread indexThread;

    public KnowledgeBase() {
        loadMinConfidence();
        setupExtendedStorage();
        startBackgroundIndexing();
    }

    /** Current "confident enough to answer offline" cutoff, 0.0-1.0. */
    public double getMinConfidence() {
        return minConfidence;
    }

    /** Adjusts and persists the threshold, clamped to the same 0.40-0.80 range a
     * settings slider would enforce (stricter than 0.40 rejects almost everything
     * useful the corpus has; looser than 0.80 rarely finds a match confident
     * enough, since scores this high are uncommon for keyword-overlap scoring). */
    public void setMinConfidence(double value) {
        if (value < MIN_CONFIDENCE_FLOOR) {
            value = MIN_CONFIDENCE_FLOOR;
        }
        if (value > MIN_CONFIDENCE_CEIL) {
            value = MIN_CONFIDENCE_CEIL;
        }
        minConfidence = value;
        Storage.saveString(STORE_SETTINGS, KEY_MIN_CONFIDENCE, String.valueOf(minConfidence));
    }

    private void loadMinConfidence() {
        String stored = Storage.loadString(STORE_SETTINGS, KEY_MIN_CONFIDENCE);
        if (stored != null) {
            try {
                double v = Double.parseDouble(stored);
                if (v >= MIN_CONFIDENCE_FLOOR && v <= MIN_CONFIDENCE_CEIL) {
                    minConfidence = v;
                }
            } catch (NumberFormatException e) {
                // corrupted setting - fall back to the default rather than throwing
            }
        }
    }

    /** Human-readable diagnostic, exposed via the "status" built-in command. */
    public String describeBackend() {
        String indexState = indexReady ? "ready" : "building in background (falling back to full scan)";
        if (extendedFileUrl != null) {
            return "Offline knowledge: bundled corpus + extended corpus on memory card (JSR-75, fast road) at "
                    + extendedFileUrl + ". Confidence threshold: " + minConfidence + ". Index: " + indexState + ".";
        }
        int learned = rmsLearnedCache != null ? rmsLearnedCache.size() : 0;
        return "Offline knowledge: bundled corpus + " + learned + " learned fact(s) in RMS (slow road, capped at "
                + MAX_RMS_LEARNED + " - no memory card / JSR-75 filesystem found). Confidence threshold: "
                + minConfidence + ". Index: " + indexState + ".";
    }

    // ---- Background indexing: build once at startup, low priority, never blocks a query ----

    private void startBackgroundIndexing() {
        indexThread = new Thread(new Runnable() {
            public void run() {
                try {
                    buildIndexNow();
                } catch (Exception e) {
                    // indexing failed for any reason (OOM on a huge corpus, IO error, ...) -
                    // indexReady simply never flips true and query() keeps using the linear scan
                }
            }
        });
        try {
            indexThread.setPriority(Thread.MIN_PRIORITY);
        } catch (Exception ignore) {
            // some CLDC implementations restrict priority changes - non-fatal
        }
        indexThread.start();
    }

    private void buildIndexNow() {
        final Hashtable temp = new Hashtable();
        final int[] count = {0};
        FileStore.LineHandler handler = new FileStore.LineHandler() {
            public boolean onLine(String line) {
                if (count[0] < MAX_INDEXED_LINES) {
                    indexLineInto(temp, line);
                    count[0]++;
                }
                return true; // unlike query()'s early-stop, indexing must see every line once
            }
        };

        streamResource(RESOURCE_CORPUS, handler);
        if (extendedFileUrl != null) {
            try {
                FileStore.streamLines(extendedFileUrl, handler);
            } catch (Exception e) {
                // extended tier unreadable this run - index still holds whatever the resource scan found
            }
        } else if (rmsLearnedCache != null) {
            for (int i = 0; i < rmsLearnedCache.size() && count[0] < MAX_INDEXED_LINES; i++) {
                indexLineInto(temp, (String) rmsLearnedCache.elementAt(i));
                count[0]++;
            }
        }

        index = temp;
        indexReady = true;
    }

    /** Buckets one "keywords|response" line under every keyword it carries, de-duped per bucket. */
    private void indexLineInto(Hashtable target, String line) {
        int sep = line.indexOf('|');
        if (sep < 0) {
            return; // malformed/blank line - skip, same as scoreLine() does for the linear path
        }
        String keywordPart = line.substring(0, sep);
        if (keywordPart.trim().length() == 0) {
            return;
        }
        Vector keywords = StringUtil.split(keywordPart.toLowerCase(), ',');
        for (int i = 0; i < keywords.size(); i++) {
            String kw = ((String) keywords.elementAt(i)).trim();
            if (kw.length() == 0) {
                continue;
            }
            Vector bucket = (Vector) target.get(kw);
            if (bucket == null) {
                bucket = new Vector();
                target.put(kw, bucket);
            }
            if (!bucket.contains(line)) {
                bucket.addElement(line);
            }
        }
    }

    private void setupExtendedStorage() {
        String root = FileStore.findWritableRoot();
        if (root == null) {
            // No usable JSR-75 filesystem - fall back fully to the RMS ("slow road") tier
            extendedFileUrl = null;
            loadRmsLearnedCache();
            return;
        }
        try {
            String dirUrl = root + EXTENDED_DIR + "/";
            FileStore.ensureDir(dirUrl);
            String fileUrl = dirUrl + EXTENDED_FILE;
            if (!FileStore.exists(fileUrl)) {
                // Seed the new on-card corpus from the bundled resource once, so the
                // fast/writable road starts out at least as capable as the read-only
                // one, then grows independently from there via learn().
                String seed = readResourceFully(RESOURCE_CORPUS);
                if (seed != null) {
                    FileStore.writeAll(fileUrl, seed);
                } else {
                    FileStore.ensureFile(fileUrl);
                }
            }
            extendedFileUrl = fileUrl;
        } catch (Exception e) {
            // JSR-75 looked available but failed in practice (e.g. no card inserted) -
            // degrade to RMS rather than losing offline learning altogether
            extendedFileUrl = null;
            loadRmsLearnedCache();
        }
    }

    // ---- Query: best match across the bundled resource + whichever extended tier is active ----

    public KBResult query(String inputText) {
        final Vector tokens = TextAnalysis.tokenize(inputText);
        if (tokens.size() == 0) {
            return null;
        }
        if (indexReady) {
            return queryIndexed(tokens);
        }
        return queryLinear(tokens);
    }

    /** Fast path: only score lines that share at least one keyword with the input. */
    private KBResult queryIndexed(Vector tokens) {
        Vector candidates = new Vector();
        for (int i = 0; i < tokens.size(); i++) {
            Vector bucket = (Vector) index.get((String) tokens.elementAt(i));
            if (bucket == null) {
                continue;
            }
            for (int j = 0; j < bucket.size(); j++) {
                String line = (String) bucket.elementAt(j);
                if (!candidates.contains(line)) {
                    candidates.addElement(line);
                }
            }
        }
        if (candidates.size() == 0) {
            return null; // no corpus line shares a keyword with the input - nothing a full scan would find either
        }

        double bestScore = 0.0;
        String bestResponse = null;
        for (int i = 0; i < candidates.size(); i++) {
            double[] score = {0.0};
            String[] response = {null};
            scoreLine((String) candidates.elementAt(i), tokens, score, response);
            if (score[0] > bestScore) {
                bestScore = score[0];
                bestResponse = response[0];
            }
        }
        if (bestResponse != null && bestScore >= minConfidence) {
            return new KBResult(bestResponse, bestScore);
        }
        return null;
    }

    /** Original full-corpus scan - used before the background index is ready, or if it failed to build. */
    private KBResult queryLinear(final Vector tokens) {
        final double[] bestScore = {0.0};
        final String[] bestResponse = {null};

        FileStore.LineHandler handler = new FileStore.LineHandler() {
            public boolean onLine(String line) {
                scoreLine(line, tokens, bestScore, bestResponse);
                return bestScore[0] < 1.0; // stop early only once a perfect match is found
            }
        };

        // 1. Bundled seed corpus - always present, streamed straight from the resource
        streamResource(RESOURCE_CORPUS, handler);

        // 2. Extended tier - only worth scanning further if we haven't already
        // found a perfect match in the seed corpus above
        if (bestScore[0] < 1.0) {
            if (extendedFileUrl != null) {
                try {
                    FileStore.streamLines(extendedFileUrl, handler);
                } catch (Exception e) {
                    // fall through - whatever the resource scan already found still stands
                }
            } else if (rmsLearnedCache != null) {
                for (int i = 0; i < rmsLearnedCache.size() && bestScore[0] < 1.0; i++) {
                    scoreLine((String) rmsLearnedCache.elementAt(i), tokens, bestScore, bestResponse);
                }
            }
        }

        if (bestResponse[0] != null && bestScore[0] >= minConfidence) {
            return new KBResult(bestResponse[0], bestScore[0]);
        }
        return null;
    }

    /** Suffix marker separating a corpus line's response text from its source tag:
     * "keywords|response text\u0001source". \u0001 (SOH) can't appear in normal
     * typed/scraped text, and every existing place that parses these lines only
     * ever does indexOf('|') for the FIRST pipe - so this rides along inside what
     * they already treat as "the response" without changing that format at all;
     * only scoreLine() (query matching) and describeSources() actually look past
     * it, everyone else just sees a slightly longer response string, and stripSource
     * removes it before that string is ever shown to the user. */
    private static final char SOURCE_SEP = '\u0001';

    private static String stripSource(String responseWithMaybeSource) {
        int i = responseWithMaybeSource.indexOf(SOURCE_SEP);
        return i < 0 ? responseWithMaybeSource : responseWithMaybeSource.substring(0, i);
    }

    private static String sourceOf(String responseWithMaybeSource) {
        int i = responseWithMaybeSource.indexOf(SOURCE_SEP);
        return i < 0 ? "untagged" : responseWithMaybeSource.substring(i + 1);
    }

    private void scoreLine(String line, Vector tokens, double[] bestScore, String[] bestResponse) {
        int sep = line.indexOf('|');
        if (sep < 0) {
            return; // malformed/blank line - skip
        }
        String keywordPart = line.substring(0, sep);
        String response = line.substring(sep + 1);
        if (keywordPart.trim().length() == 0 || response.trim().length() == 0) {
            return;
        }
        Vector keywords = StringUtil.split(keywordPart.toLowerCase(), ',');
        double score = TextAnalysis.overlapScore(tokens, keywords);
        if (score > bestScore[0]) {
            bestScore[0] = score;
            bestResponse[0] = stripSource(response.trim());
        }
    }

    /** Counts learned-tier lines by source tag ("user", "dspark", "search", "batch
     * file", "corpus import", or "untagged" for anything learned before this
     * existed / imported from elsewhere) - surfaced via the "status" command so
     * it's visible which technique is actually filling the corpus over time. */
    public String describeSources() {
        final Hashtable counts = new Hashtable();
        final int[] total = { 0 };
        FileStore.LineHandler handler = new FileStore.LineHandler() {
            public boolean onLine(String line) {
                int sep = line.indexOf('|');
                if (sep < 0) {
                    return true;
                }
                String src = sourceOf(line.substring(sep + 1));
                Integer cur = (Integer) counts.get(src);
                counts.put(src, new Integer(cur == null ? 1 : cur.intValue() + 1));
                total[0]++;
                return true;
            }
        };
        if (extendedFileUrl != null) {
            try {
                FileStore.streamLines(extendedFileUrl, handler);
            } catch (IOException e) {
                return "Could not read source breakdown: " + e.getMessage();
            }
        } else {
            if (rmsLearnedCache == null) {
                loadRmsLearnedCache();
            }
            for (int i = 0; i < rmsLearnedCache.size(); i++) {
                handler.onLine((String) rmsLearnedCache.elementAt(i));
            }
        }
        if (total[0] == 0) {
            return "No learned facts yet.";
        }
        StringBuffer sb = new StringBuffer(total[0] + " learned fact(s) by source: ");
        Enumeration keys = counts.keys();
        boolean first = true;
        while (keys.hasMoreElements()) {
            String k = (String) keys.nextElement();
            if (!first) {
                sb.append(", ");
            }
            sb.append(k).append('=').append(counts.get(k));
            first = false;
        }
        return sb.toString();
    }

    // ---- Learning: persist a new question/answer pair, typically after a successful online round trip ----

    public void learn(String questionText, String answerText) {
        learn(questionText, answerText, "untagged");
    }

    /** Same as learn(q, a) but tags the line with where it came from (see
     * describeSources()) - "user", "dspark", "search", "batch file", etc. */
    public void learn(String questionText, String answerText, String source) {
        Vector tokens = TextAnalysis.tokenize(questionText);
        if (tokens.size() == 0 || answerText == null || answerText.trim().length() == 0) {
            return;
        }
        // cap how many keyword tags one learned line carries - keeps future scoring cheap
        int max = tokens.size() < 8 ? tokens.size() : 8;
        StringBuffer kw = new StringBuffer();
        for (int i = 0; i < max; i++) {
            if (i > 0) {
                kw.append(',');
            }
            kw.append((String) tokens.elementAt(i));
        }
        String tag = (source == null || source.trim().length() == 0) ? "untagged" : source.trim();
        String line = kw.toString() + "|" + oneLine(answerText) + SOURCE_SEP + tag;

        if (extendedFileUrl != null) {
            try {
                FileStore.appendLine(extendedFileUrl, line);
            } catch (Exception e) {
                // best-effort - losing one learned fact isn't worth surfacing to the user
            }
        } else {
            Storage.appendRecord(RMS_LEARNED, line);
            if (rmsLearnedCache != null) {
                rmsLearnedCache.addElement(line);
                trimRmsCacheIfNeeded();
            }
        }

        // Keep the background index warm - a fact learned just now (e.g. folded
        // back from a DSpark reply) should be findable by the very next query
        // without waiting for a full rebuild. If the index hasn't finished its
        // first build yet, this is harmless: buildIndexNow() will pick the same
        // line up itself when it streams the file/RMS cache moments later, and
        // indexLineInto()'s de-dupe check means it won't be double-counted.
        if (indexReady && index != null) {
            indexLineInto(index, line);
        }
    }

    /**
     * Batch-learning: reads UniverseAI/learn.txt (one "topic|response" pair per
     * line, the same shape a user could hand-write or export from elsewhere) and
     * calls learn() on each, tagged source="batch file". Lines with no '|' or an
     * empty side of it are counted as skipped rather than aborting the whole
     * batch - one bad line in a hand-edited file shouldn't cost every good one.
     */
    public String batchLearnFromFile() {
        String root = FileStore.findWritableRoot();
        if (root == null) {
            return "Batch learning needs writable storage (memory card) - none found on this device.";
        }
        String fileUrl = root + EXTENDED_DIR + "/" + "learn.txt";
        if (!FileStore.exists(fileUrl)) {
            return "No learn.txt found in " + EXTENDED_DIR + "/ - create one there (\"topic|response\" per line), then run \"learn from file\" again.";
        }
        final int[] learned = { 0 };
        final int[] skipped = { 0 };
        FileStore.LineHandler handler = new FileStore.LineHandler() {
            public boolean onLine(String line) {
                String t = line.trim();
                int sep = t.indexOf('|');
                if (t.length() == 0 || sep < 0) {
                    if (t.length() > 0) {
                        skipped[0]++;
                    }
                    return true;
                }
                String topic = t.substring(0, sep).trim();
                String response = t.substring(sep + 1).trim();
                if (topic.length() == 0 || response.length() == 0) {
                    skipped[0]++;
                    return true;
                }
                learn(topic, response, "batch file");
                learned[0]++;
                return true;
            }
        };
        try {
            FileStore.streamLines(fileUrl, handler);
        } catch (IOException e) {
            return "Batch learning failed: " + e.getMessage();
        }
        return "Learned " + learned[0] + " fact(s) from learn.txt (" + skipped[0] + " skipped as malformed).";
    }

    private void trimRmsCacheIfNeeded() {
        if (rmsLearnedCache.size() <= MAX_RMS_LEARNED) {
            return;
        }
        // Drop the oldest entries first - RMS is the small/slow tier on purpose.
        // Rebuilding the whole store is O(n), but this only runs right after
        // crossing the cap (rare), never on the common query path.
        int drop = rmsLearnedCache.size() - MAX_RMS_LEARNED;
        for (int i = 0; i < drop; i++) {
            rmsLearnedCache.removeElementAt(0);
        }
        Storage.deleteAll(RMS_LEARNED);
        for (int i = 0; i < rmsLearnedCache.size(); i++) {
            Storage.appendRecord(RMS_LEARNED, (String) rmsLearnedCache.elementAt(i));
        }
    }

    private void loadRmsLearnedCache() {
        rmsLearnedCache = Storage.loadAllValues(RMS_LEARNED);
    }

    private String oneLine(String s) {
        // corpus format is one entry per line - collapse any newlines a DSpark reply might contain
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(c == '\n' || c == '\r' ? ' ' : c);
        }
        return sb.toString().trim();
    }

    // ---- Reading the bundled resource, streamed the same way as a JSR-75 file ----

    private void streamResource(String path, FileStore.LineHandler handler) {
        InputStream is = getClass().getResourceAsStream(path);
        if (is == null) {
            return; // no bundled corpus shipped - not fatal, the extended tier may still have content
        }
        try {
            FileStore.streamLines(is, handler);
        } catch (IOException e) {
            // ignore - partial results already folded into bestScore/bestResponse
        } finally {
            try {
                is.close();
            } catch (Exception ignore) {
            }
        }
    }

    // ---- Export / import: back up or share the corpus as one plain-text file ----

    private static final String EXPORT_FILE = "corpus_export.txt";
    private static final String IMPORT_FILE = "corpus_import.txt";

    /**
     * Writes every corpus line - the bundled read-only seed plus whatever's been
     * learned since (extended-tier file, or the RMS tier on devices with no
     * writable card) - into a single "keywords|response" text file the user can
     * copy off the device (or onto another one to seed it instantly instead of
     * re-learning from scratch). Uses the exact same writable-root convention as
     * ImageExporter/AnimatedGifExporter/ResponseLog, so it lands in the same
     * UniverseAI/ folder the user already knows to look in.
     */
    public String exportCorpus() {
        String root = FileStore.findWritableRoot();
        if (root == null) {
            return "Export needs writable storage (memory card) - none found on this device.";
        }
        final StringBuffer sb = new StringBuffer();
        final int[] count = { 0 };
        FileStore.LineHandler collector = new FileStore.LineHandler() {
            public boolean onLine(String line) {
                if (line.trim().length() == 0) {
                    return true;
                }
                sb.append(line).append('\n');
                count[0]++;
                return true;
            }
        };

        streamResource(RESOURCE_CORPUS, collector);
        if (extendedFileUrl != null) {
            try {
                FileStore.streamLines(extendedFileUrl, collector);
            } catch (IOException e) {
                // bundled portion still exported below - partial export beats none
            }
        } else {
            if (rmsLearnedCache == null) {
                loadRmsLearnedCache();
            }
            for (int i = 0; i < rmsLearnedCache.size(); i++) {
                collector.onLine((String) rmsLearnedCache.elementAt(i));
            }
        }

        String dirUrl = root + EXTENDED_DIR + "/";
        String outUrl = dirUrl + EXPORT_FILE;
        try {
            FileStore.ensureDir(dirUrl);
            FileStore.writeAll(outUrl, sb.toString());
        } catch (IOException e) {
            return "Export failed: " + e.getMessage();
        }
        return "Exported " + count[0] + " corpus entries to " + outUrl;
    }

    /**
     * Alias for exportCorpus() under the name the "savecorpus" built-in command
     * uses - identical file, format, and UniverseAI/ location. Kept as its own
     * method (rather than wiring "savecorpus" straight to exportCorpus() in
     * AIManager) so the command-facing name can evolve independently of the
     * underlying export implementation.
     */
    public String saveCorpus() {
        return exportCorpus();
    }

    /**
     * Reads UniverseAI/corpus_import.txt (dropped there by the user via a PC/card
     * reader, or copied from another device's export) and folds every valid
     * "keywords|response" line into the extended/RMS tier - same storage path
     * learn() uses, just skipping re-tokenization since an exported line is
     * already in that exact format. Malformed lines (no '|', or an empty side of
     * it) are counted and skipped rather than corrupting the corpus.
     */
    public String importCorpus() {
        return importCorpus(null);
    }

    /**
     * Same as importCorpus(), but reads a caller-specified file name out of
     * UniverseAI/ instead of always using corpus_import.txt (null or blank
     * falls back to that same default). Backs the "loadcorpus &lt;filename&gt;"
     * built-in command, which lets a user keep several named corpus files on
     * their card - e.g. from different community sources - and load whichever
     * one they want without renaming it to corpus_import.txt first.
     */
    public String importCorpus(String filename) {
        String root = FileStore.findWritableRoot();
        if (root == null) {
            return "Import needs writable storage (memory card) - none found on this device.";
        }
        final String fname = (filename == null || filename.trim().length() == 0) ? IMPORT_FILE : filename.trim();
        String inUrl = root + EXTENDED_DIR + "/" + fname;
        if (!FileStore.exists(inUrl)) {
            return "No " + fname + " found in " + EXTENDED_DIR + "/ - copy a corpus file there with that name, then try again.";
        }

        final int[] added = { 0 };
        final int[] skipped = { 0 };
        FileStore.LineHandler handler = new FileStore.LineHandler() {
            public boolean onLine(String line) {
                String t = line.trim();
                int sep = t.indexOf('|');
                if (t.length() == 0 || sep < 0) {
                    if (t.length() > 0) {
                        skipped[0]++;
                    }
                    return true;
                }
                String kwPart = t.substring(0, sep).trim();
                String respPart = t.substring(sep + 1).trim();
                if (kwPart.length() == 0 || respPart.length() == 0) {
                    skipped[0]++;
                    return true;
                }
                importRawLine(t);
                added[0]++;
                return true;
            }
        };

        try {
            FileStore.streamLines(inUrl, handler);
        } catch (IOException e) {
            return "Import failed: " + e.getMessage();
        }
        return "Imported " + added[0] + " corpus entries from " + fname + " (" + skipped[0] + " skipped as malformed).";
    }

    /** Same storage-tier logic as learn(), minus the tokenization - the line is
     * already "keywords|response" from an earlier export. */
    private void importRawLine(String line) {
        if (extendedFileUrl != null) {
            try {
                FileStore.appendLine(extendedFileUrl, line);
            } catch (Exception e) {
                // best-effort, same as learn()
            }
        } else {
            Storage.appendRecord(RMS_LEARNED, line);
            if (rmsLearnedCache != null) {
                rmsLearnedCache.addElement(line);
                trimRmsCacheIfNeeded();
            }
        }
        if (indexReady && index != null) {
            indexLineInto(index, line);
        }
    }

    private String readResourceFully(String path) {
        InputStream is = getClass().getResourceAsStream(path);
        if (is == null) {
            return null;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int len;
            while ((len = is.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            return new String(bos.toByteArray());
        } catch (IOException e) {
            return null;
        } finally {
            try {
                is.close();
            } catch (Exception ignore) {
            }
        }
    }
}

