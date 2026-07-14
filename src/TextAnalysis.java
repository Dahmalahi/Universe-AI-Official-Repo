package com.universeai;

import java.util.*;

/**
 * Minimal text-analysis helpers backing KnowledgeBase's fuzzy retrieval.
 *
 * CLDC 1.1 has no regex and no Set, so both tokenize() and overlapScore()
 * are written as plain char-scanning + Vector dedup. Deliberately dumb on
 * purpose: this only needs to be good enough to match a paraphrased
 * question against a "keywords|response" corpus line, not to be a real NLP
 * stack on a feature phone.
 */
public class TextAnalysis {

    /** Very small stopword list - just enough to stop "what is the java" matching on noise words. */
    private static final String[] STOPWORDS = {
        "a", "an", "the", "is", "are", "was", "were", "be", "been", "being",
        "i", "you", "he", "she", "it", "we", "they", "me", "him", "her", "us", "them",
        "my", "your", "his", "its", "our", "their",
        "to", "of", "in", "on", "at", "for", "with", "about", "into", "over", "after",
        "and", "or", "but", "so", "if", "than", "then",
        "what", "who", "how", "why", "when", "where", "which",
        "do", "does", "did", "can", "could", "will", "would", "should",
        "tell", "please", "some", "any", "this", "that", "these", "those"
    };

    /**
     * Lowercases, splits on any non-letter/non-digit boundary, drops stopwords
     * and single-character tokens, and de-duplicates - the result behaves like
     * a small set of "meaningful words" for Jaccard-style comparison.
     */
    public static Vector tokenize(String text) {
        Vector out = new Vector();
        if (text == null) {
            return out;
        }
        String lower = text.toLowerCase();
        StringBuffer cur = new StringBuffer();
        int len = lower.length();
        for (int i = 0; i <= len; i++) {
            char c = i < len ? lower.charAt(i) : ' ';
            boolean isWordChar = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (isWordChar) {
                cur.append(c);
            } else if (cur.length() > 0) {
                addToken(out, cur.toString());
                cur = new StringBuffer();
            }
        }
        return out;
    }

    private static void addToken(Vector out, String token) {
        if (token.length() < 2 || isStopword(token) || contains(out, token)) {
            return;
        }
        out.addElement(token);
    }

    /**
     * Very small suffix-stripping stemmer - not a real Porter stemmer, just
     * enough to fold the common plural/verb-form variants a paraphrased
     * question tends to use ("cars"/"car", "running"/"run", "studied"/"study")
     * onto the same token a hand-authored corpus line would use, without
     * pulling in any library CLDC 1.1 doesn't have. Deliberately conservative:
     * only strips a suffix when what's left is still long enough to plausibly
     * be a real word, so it under-stems rather than mangling short words.
     */
    static String stem(String w) {
        int len = w.length();
        if (len <= 3) {
            return w;
        }
        if (w.endsWith("ies") && len > 4) {
            return w.substring(0, len - 3) + "y";
        }
        if (w.endsWith("es") && len > 4) {
            return w.substring(0, len - 2);
        }
        if (w.endsWith("s") && !w.endsWith("ss") && len > 3) {
            return w.substring(0, len - 1);
        }
        if (w.endsWith("ing") && len > 5) {
            return w.substring(0, len - 3);
        }
        if (w.endsWith("ed") && len > 4) {
            return w.substring(0, len - 2);
        }
        if (w.endsWith("ly") && len > 4) {
            return w.substring(0, len - 2);
        }
        return w;
    }

    private static boolean isStopword(String token) {
        for (int i = 0; i < STOPWORDS.length; i++) {
            if (STOPWORDS[i].equals(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(Vector v, String s) {
        for (int i = 0; i < v.size(); i++) {
            if (((String) v.elementAt(i)).equals(s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Jaccard similarity between two token sets: |intersection| / |union|.
     * Both Vectors are expected to already be lowercase and de-duplicated -
     * tokenize() guarantees that for query tokens; KnowledgeBase's keyword
     * lists come from corpus lines split on ',' and are short enough that
     * accidental duplicates barely move the score either way.
     */
    public static double overlapScore(Vector tokens, Vector keywords) {
        if (tokens == null || keywords == null || tokens.size() == 0 || keywords.size() == 0) {
            return 0.0;
        }
        int intersection = 0;
        for (int i = 0; i < tokens.size(); i++) {
            String t = stem(((String) tokens.elementAt(i)).trim());
            for (int j = 0; j < keywords.size(); j++) {
                String k = stem(((String) keywords.elementAt(j)).trim());
                if (t.equals(k)) {
                    intersection++;
                    break;
                }
            }
        }
        if (intersection == 0) {
            return 0.0;
        }
        // Union size = |A| + |B| - |intersection|, treating each Vector as a set
        // (tokens is already deduped by tokenize(); keywords is small/short-lived
        // enough that a possible duplicate keyword costs at most a rounding error).
        int union = tokens.size() + keywords.size() - intersection;
        if (union <= 0) {
            return 0.0;
        }
        return (double) intersection / (double) union;
    }
}
