package com.universeai;

import java.util.*;

/**
 * Lightweight persisted feedback store used to bias which response path
 * (DSpark online vs. the offline rule-based fallback) AIManager tries first
 * for open-ended chat.
 *
 * Honest scope: this is NOT reinforcement learning in the textbook sense -
 * there's no policy network, no reward function beyond a literal thumbs
 * up/down, no gradient updates. It's a simple per-source counter (+1 / -1,
 * clamped to [-10, 10]) persisted to RMS via Storage, used to answer one
 * question each turn: "has this path been working out for the user lately?"
 * That's deliberately as far as it goes - CLDC 1.1 has no real numeric or
 * training facilities to do anything heavier on a feature phone.
 */
public class RLFeedback {

    private static final String STORE = "feedback_db";
    private Hashtable scores; // source key (String) -> Integer score

    public RLFeedback() {
        scores = new Hashtable();
        load();
    }

    public int getScore(String sourceKey) {
        Integer v = (Integer) scores.get(sourceKey);
        return v == null ? 0 : v.intValue();
    }

    public void recordUp(String sourceKey) {
        adjust(sourceKey, 1);
    }

    public void recordDown(String sourceKey) {
        adjust(sourceKey, -1);
    }

    private void adjust(String sourceKey, int delta) {
        if (sourceKey == null) {
            return;
        }
        int newScore = getScore(sourceKey) + delta;
        if (newScore > 10) {
            newScore = 10;
        }
        if (newScore < -10) {
            newScore = -10;
        }
        scores.put(sourceKey, new Integer(newScore));
        Storage.saveString(STORE, sourceKey, String.valueOf(newScore));
    }

    private void load() {
        Vector pairs = Storage.loadAllPairs(STORE);
        for (int i = 0; i < pairs.size(); i++) {
            String[] kv = (String[]) pairs.elementAt(i);
            try {
                scores.put(kv[0], new Integer(Integer.parseInt(kv[1])));
            } catch (NumberFormatException e) {
                // ignore corrupt record
            }
        }
    }
}
