package com.universeai;

/**
 * DSpark - the "online" half of Universe AI's dual-path response engine.
 *
 * Offline (AIManager's built-in rules) is instant and always available, but
 * can only answer what it's been explicitly coded or taught to. DSpark is
 * the other path: it relays the user's message to a hosted AI chat worker
 * for genuinely open-ended, creative replies, and AIManager falls back
 * offline automatically if this call fails. It is a network relay, not an
 * on-device model - a CLDC 1.1 feature phone has no realistic way to run an
 * LLM locally.
 *
 * Endpoint: GET {CHAT_PROXY}<urlencoded text> -> reply.
 * Response shape isn't guaranteed by the worker, so the body is handled two
 * ways: if it looks like JSON, a handful of common reply field names are
 * pulled out manually (CLDC 1.1 has no JSON parser to lean on); otherwise
 * the whole trimmed body is treated as the plain-text reply.
 */
public class DSparkClient {

    private static final String CHAT_PROXY =
            "http://api-dl-j2meuploader.ndukadavid70.workers.dev/api/ai/chatgpt?text=";

    /** Field names tried, in order, when the worker responds with JSON instead of plain text. */
    private static final String[] JSON_REPLY_FIELDS = {
            "response", "reply", "text", "answer", "message", "result", "content"
    };

    /**
     * Returns the AI's reply text, or null if the relay is unreachable, empty,
     * or its response couldn't be understood. recentContext is accepted for a
     * future version of the worker that supports conversational memory; the
     * current endpoint only takes a single "text" parameter, so it's unused
     * for now.
     */
    public static String ask(String message, String recentContext) {
        if (message == null || message.trim().length() == 0) {
            return null;
        }
        String url = CHAT_PROXY + StringUtil.urlEncode(message);
        String response = HttpHelper.getDirect(url);
        if (response == null) {
            return null;
        }
        String trimmed = response.trim();
        if (trimmed.length() == 0) {
            return null;
        }
        if (StringUtil.startsWithIgnoreCase(trimmed, "ERROR")) {
            return null;
        }

        if (trimmed.charAt(0) == '{' || trimmed.charAt(0) == '[') {
            for (int i = 0; i < JSON_REPLY_FIELDS.length; i++) {
                String value = extractJsonString(trimmed, JSON_REPLY_FIELDS[i]);
                if (value != null && value.trim().length() > 0) {
                    return value.trim();
                }
            }
            // Looked like JSON but none of the known fields were present -
            // rather than show raw JSON to the user, treat it as no answer.
            return null;
        }

        return trimmed;
    }

    /** Minimal manual extraction of "key":"value" from a JSON body - no parser dependency on CLDC 1.1. */
    private static String extractJsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) {
            return null;
        }
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) {
            return null;
        }
        int i = colon + 1;
        while (i < json.length() && isJsonWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= json.length() || json.charAt(i) != '"') {
            return null;
        }
        i++; // skip opening quote
        StringBuffer sb = new StringBuffer();
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                if (next == 'n') {
                    sb.append('\n');
                } else if (next == 't') {
                    sb.append('\t');
                } else if (next == '"' || next == '\\' || next == '/') {
                    sb.append(next);
                } else {
                    sb.append(next);
                }
                i += 2;
                continue;
            }
            if (c == '"') {
                break;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static boolean isJsonWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }
}
