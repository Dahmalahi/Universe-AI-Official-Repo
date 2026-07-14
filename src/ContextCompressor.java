package com.universeai;

import java.util.*;

/**
 * Shrinks AIManager's recentTurns context down to its most meaningful words
 * before it's handed to DSparkClient - stopwords stripped, capped at a fixed
 * word budget, newest turns kept first. Keeps future network payloads (once
 * the worker endpoint accepts a context param) small without losing the
 * topic words that actually help disambiguate a follow-up question.
 */
public class ContextCompressor {

    private static final int MAX_CONTEXT_WORDS = 150;

    private static final String[] STOP_WORDS = {
        "the", "a", "an", "of", "for", "on", "at", "to", "in", "with",
        "and", "or", "but", "so", "because", "if", "then", "else",
        "is", "are", "was", "were", "be", "been", "being"
    };

    public String compress(Vector recentTurns) {
        if (recentTurns == null || recentTurns.size() == 0) {
            return "";
        }

        StringBuffer compressed = new StringBuffer();
        int wordCount = 0;

        // Newest to oldest, so if the budget runs out we lose old context first.
        for (int i = recentTurns.size() - 1; i >= 0 && wordCount < MAX_CONTEXT_WORDS; i--) {
            String turn = (String) recentTurns.elementAt(i);
            Vector words = splitIntoWords(turn);

            StringBuffer keyWords = new StringBuffer();
            for (int j = 0; j < words.size() && wordCount < MAX_CONTEXT_WORDS; j++) {
                String word = (String) words.elementAt(j);
                if (!isStopWord(word) && word.length() > 2) {
                    keyWords.append(word).append(' ');
                    wordCount++;
                }
            }

            if (keyWords.length() > 0) {
                compressed.insert(0, keyWords.toString());
            }
        }

        return compressed.toString().trim();
    }

    private Vector splitIntoWords(String text) {
        Vector words = new Vector();
        StringBuffer current = new StringBuffer();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '\'' || c == '-') {
                current.append(c);
            } else if (current.length() > 0) {
                words.addElement(current.toString().toLowerCase());
                current = new StringBuffer();
            }
        }
        if (current.length() > 0) {
            words.addElement(current.toString().toLowerCase());
        }
        return words;
    }

    private boolean isStopWord(String word) {
        for (int i = 0; i < STOP_WORDS.length; i++) {
            if (STOP_WORDS[i].equals(word)) {
                return true;
            }
        }
        return false;
    }
}