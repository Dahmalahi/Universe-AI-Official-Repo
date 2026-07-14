package com.universeai;

import java.util.*;
import javax.microedition.lcdui.Alert;
import javax.microedition.lcdui.AlertType;

/**
 * Universe AI's response orchestrator.
 *
 * Deterministic commands (installed plugins, calculator, dictionary,
 * "learn", exact knowledge lookups) always run offline - a network hiccup,
 * or an LLM "creatively" reinterpreting, should never change what
 * `calculate 2+2` returns.
 *
 * Open-ended chat is offline-first, not preference-based. Earlier versions
 * decided whether to try DSpark (online) or the rule-based fallback first
 * using RLFeedback's up/down score - essentially a coin flip biased by past
 * ratings, with no relationship to whether offline actually had an answer.
 * That's replaced here with a confidence pipeline:
 *   1. A quick canned reply (greeting, thanks, etc.) - if one matches, it's
 *      already a confident offline answer.
 *   2. KnowledgeBase - keyword-overlap retrieval across a bundled +
 *      extended offline corpus (see KnowledgeBase's own class comment for
 *      the JSR-75/RMS storage tiers). Paraphrased questions can match here
 *      even when they wouldn't hit an exact-phrase lookup.
 *   3. Only if neither of those found anything confident - i.e. offline
 *      techniques are genuinely exhausted or the corpus lacks that content
 *      - does DSpark get called. A successful online answer is folded back
 *      into KnowledgeBase via learn(), so the same question (or a close
 *      paraphrase) is answerable offline next time without the network.
 *   4. If DSpark is also unreachable, an honest offline message is
 *      returned rather than nothing at all.
 *
 * RLFeedback still records thumbs up/down per source as telemetry (see its
 * own class comment), it just no longer decides routing order.
 */
public class AIManager {

    private static final String STORE_KNOWLEDGE = "knowledge_db";
    private static final int MAX_CONTEXT_TURNS = 4;

    private PluginManager pluginManager;
    private KnowledgeBase knowledgeBase;
    private Hashtable knowledge; // topic(lowercase) -> learned fact, exact "what is X" / "who is X" lookups
    private RLFeedback feedback;
    private Vector recentTurns;  // last few turns, in-memory only - sent to DSpark as light context
    private ResponseCache responseCache;     // TTL+LRU cache for repeated open-ended questions
    private ContextCompressor contextCompressor;
    private PrefetchEngine prefetchEngine;   // background-resolves likely follow-up questions
    private ResponseLog responseLog;         // full unfiltered transcript, every turn - see its own class comment

    public AIManager() {
        pluginManager = new PluginManager();
        knowledgeBase = new KnowledgeBase();
        knowledge = new Hashtable();
        feedback = new RLFeedback();
        recentTurns = new Vector();
        responseCache = new ResponseCache();
        contextCompressor = new ContextCompressor();
        prefetchEngine = new PrefetchEngine(this);
        responseLog = new ResponseLog();
        loadKnowledge();
        seedKnowledge();
    }

    public PluginManager getPluginManager() {
        return pluginManager;
    }

    private void seedKnowledge() {
        if (!knowledge.containsKey("gravity")) {
            knowledge.put("gravity", "Gravity is a force that pulls objects toward each other. "
                    + "It keeps planets in orbit and holds objects on the ground.");
        }
    }

    // ---- Async entry point: network calls must never freeze the UI thread ----

    public interface ResultCallback {
        void onResult(AIResult result);
    }

    /** Runs process() on a background thread; callback fires from that same background thread. */
    public void processAsync(final String input, final ResultCallback callback) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                AIResult result = process(input);
                callback.onResult(result);
            }
        });
        t.start();
    }

    // ---- Feedback hook: ChatScreen calls this when the user rates the last reply ----

    public void rate(AIResult result, boolean up) {
        if (result == null || result.source == null) {
            return;
        }
        if (up) {
            feedback.recordUp(result.source);
        } else {
            feedback.recordDown(result.source);
        }
    }

    // ---- Main routing (safe to call from a background thread) ----

    public AIResult process(String input) {
        AIResult result = processInternal(input);
        responseLog.record(input, result != null ? result.text : null);
        return result;
    }

    private AIResult processInternal(String input) {
        if (input == null) {
            return new AIResult("...", "system");
        }
        String trimmed = input.trim();
        if (trimmed.length() == 0) {
            return new AIResult("Say something!", "system");
        }

        Vector parts = StringUtil.split(trimmed, ' ');
        String firstWord = ((String) parts.elementAt(0)).toLowerCase();
        String args = trimmed.length() > firstWord.length() ? trimmed.substring(firstWord.length()).trim() : "";

        // 1. Installed plugin commands - deterministic, always offline
        if (pluginManager.isInstalled(firstWord)) {
            AIResult result = pluginManager.execute(firstWord, args);
            if (result != null) {
                remember(trimmed, result.text);
                if (firstWord.equals("search")) {
                    learnFromSearch(args, result.text);
                }
                return result;
            }
        }

        // 2. Built-in commands - deterministic, always offline
        String builtin = handleBuiltin(firstWord, args);
        if (builtin != null) {
            AIResult result = new AIResult(builtin, "builtin:" + firstWord);
            remember(trimmed, result.text);
            return result;
        }

        // 3. Teaching the AI new facts - writes to local storage, always offline
        if (StringUtil.startsWithIgnoreCase(trimmed, "learn ")) {
            AIResult result = new AIResult(handleLearn(trimmed.substring(6)), "system");
            remember(trimmed, result.text);
            return result;
        }

        // 3.5 Real device/system questions - deterministic, straight from the JVM's own
        // APIs (see DeviceInfo's class comment). Intercepted before open-ended chat so
        // DSpark never gets a chance to guess at hardware/OS facts it can't see - that
        // guessing is exactly what produced the old "Series 30" answer for a phone
        // that's really running Nucleus OS.
        if (isDeviceQuery(trimmed)) {
            AIResult result = new AIResult(DeviceInfo.fullReport(), "device");
            remember(trimmed, result.text);
            return result;
        }

        // 3.6 Natural-language "am I up to date" questions - same reasoning as the
        // device-query interception above: this is a real, checkable fact (a version
        // number on a server), so it should never be answered by DSpark guessing.
        if (isUpdateQuery(trimmed)) {
            UniverseAI midlet = UniverseAI.getInstance();
            AppUpdateChecker.UpdateResult r = AppUpdateChecker.check(midlet);
            openUpdateScreenIfAvailable(midlet, r);
            AIResult result = new AIResult(AppUpdateChecker.describe(r), "update");
            remember(trimmed, result.text);
            return result;
        }

        // 4. Things we already know locally, exact phrasing - answer instantly, no need to call out
        String topic = extractTopic(trimmed);
        if (topic != null) {
            String fact = (String) knowledge.get(topic.toLowerCase());
            if (fact != null) {
                AIResult result = new AIResult(fact, "knowledge");
                remember(trimmed, result.text);
                return result;
            }
        }

        // 5. Open-ended chat - offline-first confidence pipeline, network only as last resort
        AIResult result = routeOpenEndedChat(trimmed);
        remember(trimmed, result.text);
        return result;
    }

    /**
     * Tries every offline technique in increasing cost/breadth order before
     * ever touching the network. DSpark is only called once offline has
     * genuinely come up empty - either nothing matched, or nothing matched
     * confidently enough to trust.
     */
    private AIResult routeOpenEndedChat(String trimmed) {
        // 5a0. Already-resolved by the background prefetch engine from a
        // previous reply's predicted follow-ups - instant, no rescoring needed.
        String prefetched = prefetchEngine.getPrefetched(trimmed);
        if (prefetched != null) {
            return new AIResult(prefetched, "prefetch");
        }

        // 5a1. Response cache - same question asked before, still within TTL.
        String cached = responseCache.getCached(trimmed);
        if (cached != null) {
            return new AIResult(cached, "cache");
        }

        AIResult result = resolveOffline(trimmed);
        if (result == null) {
            // Every offline technique came back empty or under-confident -
            // this is exactly when the network is worth the round trip.
            String reply = DSparkClient.ask(trimmed, buildContext());
            if (reply != null) {
                // Fold the answer back into the offline corpus so this question
                // (or a close paraphrase) doesn't need the network next time.
                knowledgeBase.learn(trimmed, reply, "dspark");
                result = new AIResult(reply, "llm");
            } else {
                // Network unreachable/declined too - still leave the user with
                // something honest rather than silence.
                result = new AIResult("I don't know that yet, and I couldn't reach the network either. "
                        + "Try 'learn " + trimmed + " is ...' to teach me, or type 'help'.", "chat");
            }
        }

        // Cache it and queue likely follow-ups, but only for genuinely reusable
        // offline/LLM answers - not the "I don't know" fallback above.
        if (result.source != null && (result.source.equals("knowledge-retrieval")
                || result.source.equals("chat") || result.source.equals("llm"))) {
            responseCache.store(trimmed, result.text);
            prefetchEngine.predictNextQueries(trimmed, result.text);
        }

        return result;
    }

    /**
     * Offline-only resolution (quick replies + KnowledgeBase fuzzy retrieval),
     * no network. Package-visible so PrefetchEngine can call it from its own
     * background thread without touching the network or re-entering cache/prefetch logic.
     */
    AIResult resolveOffline(String trimmed) {
        String quick = tryQuickReply(trimmed);
        if (quick != null) {
            return new AIResult(quick, "chat");
        }
        KnowledgeBase.KBResult kbResult = knowledgeBase.query(trimmed);
        if (kbResult != null) {
            return new AIResult(kbResult.response, "knowledge-retrieval");
        }
        return null;
    }

    private void remember(String userText, String aiText) {
        recentTurns.addElement("User: " + userText + "\nUniverse AI: " + aiText);
        while (recentTurns.size() > MAX_CONTEXT_TURNS) {
            recentTurns.removeElementAt(0);
        }
    }

    /** Compressed (stopwords stripped, word-capped) context - keeps any future network payload small. */
    private String buildContext() {
        return contextCompressor.compress(recentTurns);
    }

    private String handleBuiltin(String firstWord, String args) {
        if (firstWord.equals("calculate")) {
            return Utils.calculate(args);
        }
        if (firstWord.equals("draw")) {
            return Utils.drawAscii(args);
        }
        if (firstWord.equals("define")) {
            return Utils.define(args);
        }
        if (firstWord.equals("help")) {
            return helpText();
        }
        if (firstWord.equals("status")) {
            return knowledgeBase.describeBackend() + "\n" + knowledgeBase.describeSources() + "\n"
                    + pluginManager.describeBackend() + "\n" + responseLog.describeLog();
        }
        if (firstWord.equals("confidence")) {
            return handleConfidence(args);
        }
        if (firstWord.equals("log")) {
            return handleLog(args);
        }
        if (firstWord.equals("timer")) {
            return handleTimer(args);
        }
        if (firstWord.equals("reverse")) {
            return Utils.reverse(args);
        }
        if (firstWord.equals("countwords")) {
            return Utils.countWords(args);
        }
        if (firstWord.equals("uppercase")) {
            return Utils.toUpperCase(args);
        }
        if (firstWord.equals("lowercase")) {
            return Utils.toLowerCase(args);
        }
        if (firstWord.equals("striphtml")) {
            return Utils.stripHtml(args);
        }
        if (firstWord.equals("corpus")) {
            return handleCorpus(args);
        }
        if (firstWord.equals("savecorpus")) {
            return knowledgeBase.saveCorpus();
        }
        if (firstWord.equals("loadcorpus")) {
            return knowledgeBase.importCorpus(args);
        }
        if (firstWord.equals("perf")) {
            return getPerformanceStats();
        }
        if (firstWord.equals("device") || firstWord.equals("phone") || firstWord.equals("sysinfo")) {
            return DeviceInfo.fullReport();
        }
        if (firstWord.equals("update") || firstWord.equals("checkupdate")) {
            UniverseAI midlet = UniverseAI.getInstance();
            AppUpdateChecker.UpdateResult r = AppUpdateChecker.check(midlet);
            openUpdateScreenIfAvailable(midlet, r);
            return AppUpdateChecker.describe(r);
        }
        return null;
    }

    /**
     * "perf" - a formatted snapshot of memory, RMS store sizes, cache hit rate,
     * and knowledge base index status, for diagnosing slowness/bloat on a
     * feature phone's tight heap without needing a cable or debugger attached.
     */
    private String getPerformanceStats() {
        Runtime rt = Runtime.getRuntime();
        long total = rt.totalMemory();
        long free = rt.freeMemory();
        long used = total - free;

        StringBuffer sb = new StringBuffer();
        sb.append("Memory: ").append(used / 1024).append("KB used / ")
                .append(total / 1024).append("KB total (").append(free / 1024).append("KB free)\n");

        sb.append("Storage records: ")
                .append("chat=").append(Storage.listRecordIds("chat_history").length)
                .append(" cache=").append(Storage.listRecordIds("cache_db").length)
                .append(" learned=").append(Storage.listRecordIds("learned_corpus_db").length)
                .append(" log=").append(Storage.listRecordIds("response_log_db").length)
                .append("\n");

        sb.append(responseCache.describeStats()).append("\n");
        sb.append(knowledgeBase.describeBackend());
        return sb.toString();
    }

    /** "corpus export" / "corpus import" - see KnowledgeBase.exportCorpus()/importCorpus()
     * for the file format and storage location (UniverseAI/corpus_export.txt and
     * UniverseAI/corpus_import.txt on the device's writable storage root).
     * "savecorpus" and "loadcorpus <filename>" are alternate top-level commands
     * for the same underlying export/import - loadcorpus additionally accepts a
     * specific file name in UniverseAI/ instead of always using corpus_import.txt. */
    /** "confidence" (show current) / "confidence 0.60" (set, clamped 0.40-0.80) -
     * the wishlist's "confidence threshold adjustment" as a chat command instead
     * of a settings slider, since this project has no settings screen yet. */
    private String handleConfidence(String args) {
        String a = args == null ? "" : args.trim();
        if (a.length() == 0) {
            return "Current offline confidence threshold: " + knowledgeBase.getMinConfidence()
                    + " (higher = stricter matches only, lower = looser/more matches). "
                    + "Try: confidence 0.60";
        }
        try {
            double v = Double.parseDouble(a);
            knowledgeBase.setMinConfidence(v);
            return "Confidence threshold set to " + knowledgeBase.getMinConfidence() + " (0.40-0.80 range enforced).";
        } catch (NumberFormatException e) {
            return "Usage: confidence <0.40-0.80>, e.g. confidence 0.60";
        }
    }

    private String handleCorpus(String args) {
        String sub = args == null ? "" : args.trim().toLowerCase();
        if (sub.equals("export")) {
            return knowledgeBase.exportCorpus();
        }
        if (sub.equals("import")) {
            return knowledgeBase.importCorpus();
        }
        return "Usage: corpus export | corpus import";
    }

    /**
     * Shows the last n turns of the response transcript in-app - handy on a
     * device with no easy way to browse to responses.txt itself. Defaults
     * to 5, capped at 20 so the reply itself stays readable on a small
     * feature-phone screen instead of dumping the whole history at once.
     */
    private String handleLog(String args) {
        int n = 5;
        if (args != null && args.trim().length() > 0) {
            try {
                n = Integer.parseInt(args.trim());
            } catch (NumberFormatException e) {
                // keep default
            }
        }
        if (n < 1) {
            n = 1;
        }
        if (n > 20) {
            n = 20;
        }
        Vector lines = responseLog.tail(n);
        if (lines.size() == 0) {
            return "Nothing logged yet.";
        }
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append((String) lines.elementAt(i));
        }
        return sb.toString();
    }

    /**
     * Starts a countdown on a background thread and pops an Alert over whatever
     * screen is current when it finishes - via Display.callSerially(), same
     * pattern ChatScreen uses to get off a background thread safely. This
     * command has no UI reference of its own, so it goes through
     * UniverseAI.getInstance() to reach the shared Display.
     */
    private String handleTimer(String args) {
        final int seconds;
        try {
            seconds = Integer.parseInt(args.trim());
        } catch (NumberFormatException e) {
            return "Usage: timer <seconds>";
        }
        if (seconds <= 0) {
            return "Please enter a positive number of seconds.";
        }

        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(seconds * 1000L);
                } catch (InterruptedException ie) {
                    return;
                }
                final UniverseAI midlet = UniverseAI.getInstance();
                if (midlet == null || midlet.getDisplay() == null) {
                    return;
                }
                midlet.getDisplay().callSerially(new Runnable() {
                    public void run() {
                        Alert a = new Alert("Timer", "Timer finished (" + seconds + "s)!",
                                null, AlertType.ALARM);
                        a.setTimeout(Alert.FOREVER);
                        midlet.getDisplay().setCurrent(a);
                    }
                });
            }
        });
        t.start();
        return "Timer set for " + seconds + " seconds.";
    }

    private String handleLearn(String statement) {
        statement = statement.trim();
        if (StringUtil.startsWithIgnoreCase(statement, "from file")) {
            return knowledgeBase.batchLearnFromFile();
        }
        Vector parts = StringUtil.split(statement, ' ');
        if (parts.size() == 0 || statement.length() == 0) {
            return "Learn what? Try: learn <topic> is <fact>";
        }
        String topic = (String) parts.elementAt(0);
        knowledge.put(topic.toLowerCase(), statement);
        Storage.saveString(STORE_KNOWLEDGE, topic.toLowerCase(), statement);
        // Also index it in the fuzzy-retrieval corpus, so a future paraphrase
        // (not just an exact "what is <topic>") can still find it.
        knowledgeBase.learn(topic, statement, "user");
        return "Learned: " + statement;
    }

    /**
     * Folds a "search" command's result list into the same offline corpus
     * DSpark replies already feed via knowledgeBase.learn() (see
     * routeOpenEndedChat) - KnowledgeBase.learn() itself is what actually
     * writes the line, through JSR-75 ("fast road", corpus.txt) when a
     * writable filesystem root exists, falling back to RMS otherwise; see
     * KnowledgeBase's own class comment for that storage tier logic. This
     * just decides *when* a search is worth remembering: skip an empty
     * query (nothing to key it on) and skip the plugin's own failure
     * messages ("No results...", "Search failed...") so those don't get
     * learned as if they were real answers.
     */
    private void learnFromSearch(String query, String responseText) {
        if (query == null || query.trim().length() == 0 || responseText == null) {
            return;
        }
        if (StringUtil.startsWithIgnoreCase(responseText, "No results")
                || StringUtil.startsWithIgnoreCase(responseText, "Search failed")) {
            return;
        }
        knowledgeBase.learn(query, responseText, "search");
    }

    private String extractTopic(String input) {
        String lower = input.toLowerCase();
        if (StringUtil.startsWithIgnoreCase(lower, "what is ")) {
            return stripQuestionMark(input.substring(8).trim());
        }
        if (StringUtil.startsWithIgnoreCase(lower, "who is ")) {
            return stripQuestionMark(input.substring(7).trim());
        }
        return null;
    }

    private String stripQuestionMark(String s) {
        if (s.endsWith("?")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** Fast, rule-based replies for a handful of conversational patterns. Returns null if nothing matched. */
    /**
     * Heuristic catch for natural-language device/hardware questions
     * ("what os does my phone use", "how much ram do I have", "what phone
     * model is this") so they hit DeviceInfo's real APIs instead of falling
     * through to KnowledgeBase/DSpark, where they'd get answered by pattern-
     * matching or an LLM guess instead of an actual system call. Deliberately
     * broad rather than narrow - a false positive here just shows an honest
     * device report a turn early; a false negative lets the OS-name
     * hallucination bug back in.
     */
    /**
     * Heuristic catch for natural-language app-update questions ("am I up to
     * date", "is there a new version", "do I need to update") so they hit the
     * real version check instead of DSpark guessing about a version number it
     * has no way to actually know.
     */
    private boolean isUpdateQuery(String input) {
        String lower = input.toLowerCase();
        boolean aboutUpdate = lower.indexOf("update") >= 0 || lower.indexOf("new version") >= 0
                || lower.indexOf("latest version") >= 0 || lower.indexOf("up to date") >= 0
                || lower.indexOf("up-to-date") >= 0 || lower.indexOf("outdated") >= 0;
        if (!aboutUpdate) {
            return false;
        }
        boolean aboutThisApp = lower.indexOf("app") >= 0 || lower.indexOf("universe") >= 0
                || lower.indexOf("you") >= 0 || lower.indexOf("this") >= 0
                || lower.indexOf("my version") >= 0;
        return aboutThisApp;
    }

    private boolean isDeviceQuery(String input) {
        String lower = input.toLowerCase();
        boolean aboutDevice = lower.indexOf("my phone") >= 0 || lower.indexOf("this phone") >= 0
                || lower.indexOf("your phone") >= 0 || lower.indexOf("what phone") >= 0
                || lower.indexOf("which phone") >= 0 || lower.indexOf("phone model") >= 0
                || lower.indexOf("device") >= 0 || lower.indexOf("operating system") >= 0
                || lower.indexOf(" os ") >= 0 || lower.startsWith("os ") || lower.endsWith(" os")
                || lower.equals("os") || lower.indexOf("firmware") >= 0
                || lower.indexOf("platform") >= 0
                || ((lower.indexOf("ram") >= 0 || lower.indexOf("storage") >= 0
                        || lower.indexOf("memory") >= 0) && (lower.indexOf("my") >= 0
                        || lower.indexOf("device") >= 0 || lower.indexOf("phone") >= 0
                        || lower.indexOf("how much") >= 0 || lower.indexOf("how many") >= 0));
        if (!aboutDevice) {
            return false;
        }
        boolean questionLike = lower.indexOf("what") >= 0 || lower.indexOf("which") >= 0
                || lower.indexOf("how much") >= 0 || lower.indexOf("how many") >= 0
                || lower.indexOf("tell me") >= 0 || lower.indexOf("do i have") >= 0
                || lower.indexOf("does") >= 0 || lower.indexOf("?") >= 0;
        return questionLike;
    }

    /**
     * Switches the shared Display over to UpdateScreen when check() found a real update -
     * called from a background thread (processInternal already runs off-UI, see process()),
     * so this goes through callSerially() the same way handleTimer()'s Alert does. Deliberately
     * does nothing when there's no update or the check failed outright - the chat reply from
     * describe() already covers those cases in text, no screen needed for either.
     */
    private void openUpdateScreenIfAvailable(final UniverseAI midlet, final AppUpdateChecker.UpdateResult r) {
        if (midlet == null || !r.checked || !r.updateAvailable || midlet.getDisplay() == null) {
            return;
        }
        midlet.getDisplay().callSerially(new Runnable() {
            public void run() {
                midlet.getDisplay().setCurrent(new UpdateScreen(midlet, midlet.getMainCanvas(), r));
            }
        });
    }

    private String tryQuickReply(String input) {
        String lower = input.toLowerCase();
        if (lower.indexOf("hello") >= 0 || lower.indexOf("hi") >= 0) {
            return "Hi there! How are you?";
        }
        if (lower.indexOf("how are you") >= 0) {
            return "I'm running smoothly offline, thanks for asking!";
        }
        if (lower.indexOf("thank") >= 0) {
            return "You're welcome!";
        }
        return null;
    }

    private String helpText() {
        return "I can chat, calculate, draw ascii art, define words, and learn facts. "
                + "For open questions I search a local knowledge corpus for a confident match "
                + "before ever going online - type 'status' to see which storage backend that "
                + "corpus is using. Only when nothing offline is confident enough do I reach out "
                + "to DSpark, and what it tells me gets folded back into the offline corpus for "
                + "next time. Also try timer <secs>, reverse, countwords, uppercase, lowercase, "
                + "striphtml, convert (unit conversion), and fact (random fact) - both work "
                + "fully offline, no download needed. Try imagegen <width> <height> [rings|grid|bars] "
                + "for a generated picture, or videogen <frames> <fps> [width] [height] [orbit|bounce|wave] "
                + "for a live animation - both open fullscreen automatically, or press '*' to reopen "
                + "the last one. For the network: get <url> and post <url> <body> hit the CF proxy "
                + "directly, search <query> scrapes DuckDuckGo lite for results, and scrape <url> "
                + "summarizes a page as JSON (title/headings/paragraphs/links) - all four built in, "
                + "no install needed. Real-world commands built on top of those - joke, define <word>, "
                + "wiki <topic>, quote, ip, news <topic>, summarize <url>, shorten <url> - are ordinary "
                + "plugins, install them from the Plugins menu first. Rate replies with 1 (good) / 3 "
                + "(bad) for feedback. Visit the Plugins menu to install more commands. Every reply "
                + "is also saved to a running responses.txt transcript - type 'status' to see where "
                + "it's stored, or 'log <n>' (default 5, max 20) to read the last few turns right here. "
                + "'corpus export' backs up everything learned so far to UniverseAI/corpus_export.txt "
                + "on your storage card; 'corpus import' loads UniverseAI/corpus_import.txt back in - "
                + "handy for sharing a trained corpus between devices. 'savecorpus' does the same backup, "
                + "and 'loadcorpus <filename>' loads a specifically named file from UniverseAI/ instead of "
                + "always using corpus_import.txt, so you can keep several corpus files around. "
                + "'learn from file' reads "
                + "UniverseAI/learn.txt (topic|response per line) and learns every entry at once. "
                + "'confidence' shows the offline match threshold, 'confidence 0.60' adjusts it (0.40-0.80). "
                + "'perf' shows memory, storage, and cache stats. 'device' (or 'phone'/'sysinfo') reads "
                + "real platform ID, JVM heap, and storage straight from the phone's Java layer - I'll "
                + "also jump straight to that for questions like 'what os is this' or 'how much ram do I have' "
                + "instead of guessing, since Java ME can't actually name your phone's OS. 'update' (or "
                + "'checkupdate') checks the server for a newer Universe AI build and tells you if you're "
                + "already current. Font size and accent color live in the Settings menu.";
    }

    private void loadKnowledge() {
        Vector pairs = Storage.loadAllPairs(STORE_KNOWLEDGE);
        for (int i = 0; i < pairs.size(); i++) {
            String[] kv = (String[]) pairs.elementAt(i);
            knowledge.put(kv[0], kv[1]);
        }
    }
}