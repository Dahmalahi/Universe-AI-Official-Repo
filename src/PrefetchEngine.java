package com.universeai;

import java.util.*;

/**
 * Predicts likely follow-up questions after a reply and resolves them on a
 * low-priority background thread so a fast-follow question can be answered
 * instantly from prefetchCache instead of waiting on offline scoring/DSpark.
 *
 * Only ever fed back through AIManager.routeOpenEndedChat, same as
 * ResponseCache - deterministic commands are never predicted/prefetched.
 */
public class PrefetchEngine implements Runnable {

    private static final int MAX_PREFETCH = 5;

    private Vector predictedQueries;
    private Hashtable prefetchCache;
    private boolean running = false;
    private Thread prefetchThread;
    private final AIManager aiManager;

    public PrefetchEngine(AIManager manager) {
        this.aiManager = manager;
        predictedQueries = new Vector();
        prefetchCache = new Hashtable();
    }

    public synchronized void start() {
        if (prefetchThread == null || !prefetchThread.isAlive()) {
            running = true;
            prefetchThread = new Thread(this);
            try {
                prefetchThread.setPriority(Thread.MIN_PRIORITY);
            } catch (Exception ignore) {
                // some CLDC implementations restrict priority changes - non-fatal
            }
            prefetchThread.start();
        }
    }

    public void stop() {
        running = false;
        if (prefetchThread != null) {
            prefetchThread.interrupt();
        }
    }

    /** Call after a successful open-ended reply to queue likely follow-ups for background resolution. */
    public synchronized void predictNextQueries(String currentQuery, String currentResponse) {
        predictedQueries.removeAllElements();
        String lower = currentQuery.toLowerCase();

        String topic = extractTopic(currentQuery);

        if (topic != null && topic.length() > 0) {
            addPrediction("tell me more about " + topic);
            addPrediction("why is " + topic + " important");
            addPrediction("how does " + topic + " work");
        }

        if (lower.indexOf("what") >= 0) {
            addPrediction("how does that work?");
            addPrediction("why is that important?");
        } else if (lower.indexOf("how") >= 0) {
            addPrediction("can you give an example?");
        } else if (lower.indexOf("why") >= 0) {
            addPrediction("can you explain more?");
        }

        if (predictedQueries.size() > 0) {
            start();
        }
    }

    private void addPrediction(String query) {
        if (predictedQueries.size() < MAX_PREFETCH
                && !prefetchCache.containsKey(query)
                && !containsQuery(predictedQueries, query)) {
            predictedQueries.addElement(query);
        }
    }

    private boolean containsQuery(Vector queries, String query) {
        for (int i = 0; i < queries.size(); i++) {
            if (((String) queries.elementAt(i)).equals(query)) {
                return true;
            }
        }
        return false;
    }

    public void run() {
        while (running) {
            String query;
            synchronized (this) {
                if (predictedQueries.size() == 0) {
                    break;
                }
                query = (String) predictedQueries.elementAt(0);
                predictedQueries.removeElementAt(0);
            }

            if (prefetchCache.containsKey(query.toLowerCase().trim())) {
                continue;
            }

            try {
                Thread.sleep(200); // don't compete with foreground work
                AIResult result = aiManager.resolveOffline(query);
                if (result != null && result.text != null) {
                    prefetchCache.put(query.toLowerCase().trim(), result.text);
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                // best-effort - a failed prefetch just means no cache hit later
            }
        }
    }

    /** Returns and consumes a prefetched answer, or null if nothing's ready yet. */
    public String getPrefetched(String query) {
        if (query == null) {
            return null;
        }
        String key = query.toLowerCase().trim();
        String result = (String) prefetchCache.get(key);
        if (result != null) {
            prefetchCache.remove(key);
            return result;
        }
        return null;
    }

    private String extractTopic(String query) {
        String lower = query.toLowerCase();
        int idx = lower.indexOf("what is ");
        if (idx >= 0) {
            String rest = query.substring(idx + 8).trim();
            if (rest.endsWith("?")) {
                rest = rest.substring(0, rest.length() - 1);
            }
            if (rest.length() > 2 && rest.length() < 30) {
                return rest;
            }
        }
        idx = lower.indexOf("tell me about ");
        if (idx >= 0) {
            String rest = query.substring(idx + 14).trim();
            if (rest.endsWith("?")) {
                rest = rest.substring(0, rest.length() - 1);
            }
            if (rest.length() > 2 && rest.length() < 30) {
                return rest;
            }
        }
        return null;
    }
}