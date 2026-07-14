package com.universeai;

import java.util.*;

/**
 * Small in-memory + RMS-backed cache for open-ended chat/knowledge replies.
 *
 * Only ever used for the offline-first chat path (see AIManager.routeOpenEndedChat) -
 * deterministic commands (calculate, timer, plugins, learn, ...) never touch this,
 * since caching a "timer 10" reply would silently stop it from starting a new timer.
 *
 * Each entry tracks a timestamp (for TTL expiry) and a hit count (for eviction
 * scoring), persisted to RMS as "timestamp\u0001response\u0001hits" so the cache
 * survives app restarts without needing its own always-on background thread.
 */
public class ResponseCache {

    private static final String STORE = "cache_db";
    private static final int MAX_CACHE_SIZE = 30;
    private static final long CACHE_TTL = 86400000L; // 24 hours
    private static final char SEP = '\u0001';

    private Hashtable cache; // key (lowercased/trimmed question) -> Object[]{Long time, String response, int[] hits}

    // Session-only counters (not persisted) - just for the "perf" command's cache
    // hit rate readout, so it reflects what actually happened since the app was
    // last launched rather than an all-time figure nothing else here tracks.
    private int sessionHits = 0;
    private int sessionMisses = 0;

    public ResponseCache() {
        cache = new Hashtable();
        loadCache();
    }

    /** Returns the cached response, or null on a miss/expiry. Bumps the hit count on a hit. */
    public synchronized String getCached(String question) {
        if (question == null) {
            sessionMisses++;
            return null;
        }
        String key = question.toLowerCase().trim();
        Object[] entry = (Object[]) cache.get(key);
        if (entry == null) {
            sessionMisses++;
            return null;
        }
        long timestamp = ((Long) entry[0]).longValue();
        if (System.currentTimeMillis() - timestamp >= CACHE_TTL) {
            cache.remove(key);
            sessionMisses++;
            return null; // expired - caller will re-fetch and store() will overwrite
        }
        int[] hits = (int[]) entry[2];
        hits[0] = hits[0] + 1;
        sessionHits++;
        return (String) entry[1];
    }

    /** One-line summary of cache size and this session's hit/miss rate - used by AIManager's "perf" command. */
    public String describeStats() {
        int total = sessionHits + sessionMisses;
        String rate = total == 0 ? "n/a" : (sessionHits * 100 / total) + "%";
        return "Response cache: " + cache.size() + "/" + MAX_CACHE_SIZE + " entries stored, "
                + sessionHits + " hit(s)/" + sessionMisses + " miss(es) this session (" + rate + " hit rate)";
    }

    /** Stores/refreshes a response for a question, evicting the least valuable entry if full. */
    public synchronized void store(String question, String response) {
        if (question == null || response == null || response.length() == 0) {
            return;
        }
        String key = question.toLowerCase().trim();
        if (key.length() == 0) {
            return;
        }
        if (!cache.containsKey(key) && cache.size() >= MAX_CACHE_SIZE) {
            evictLeastValuable();
        }
        cache.put(key, new Object[]{new Long(System.currentTimeMillis()), response, new int[]{0}});
        saveCache();
    }

    private void evictLeastValuable() {
        Enumeration keys = cache.keys();
        Object worstKey = null;
        long worstScore = Long.MAX_VALUE;
        long now = System.currentTimeMillis();

        while (keys.hasMoreElements()) {
            Object k = keys.nextElement();
            Object[] entry = (Object[]) cache.get(k);
            int hits = ((int[]) entry[2])[0];
            long time = ((Long) entry[0]).longValue();
            // Score: fewer hits + older age = evict first
            long score = hits * 10L + (now - time) / 60000L;
            if (score < worstScore) {
                worstScore = score;
                worstKey = k;
            }
        }
        if (worstKey != null) {
            cache.remove(worstKey);
        }
    }

    private void loadCache() {
        Vector pairs = Storage.loadAllPairs(STORE);
        for (int i = 0; i < pairs.size(); i++) {
            String[] kv = (String[]) pairs.elementAt(i);
            Vector parts = StringUtil.split(kv[1], SEP);
            if (parts.size() >= 3) {
                try {
                    long time = Long.parseLong((String) parts.elementAt(0));
                    String response = (String) parts.elementAt(1);
                    int hits = Integer.parseInt((String) parts.elementAt(2));
                    cache.put(kv[0], new Object[]{new Long(time), response, new int[]{hits}});
                } catch (NumberFormatException e) {
                    // corrupt entry - skip it
                }
            }
        }
    }

    private void saveCache() {
        Storage.deleteAll(STORE);
        Enumeration keys = cache.keys();
        while (keys.hasMoreElements()) {
            String key = (String) keys.nextElement();
            Object[] entry = (Object[]) cache.get(key);
            StringBuffer sb = new StringBuffer();
            sb.append(((Long) entry[0]).longValue()).append(SEP)
              .append((String) entry[1]).append(SEP)
              .append(((int[]) entry[2])[0]);
            Storage.saveString(STORE, key, sb.toString());
        }
    }
}