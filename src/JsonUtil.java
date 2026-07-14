package com.universeai;

/**
 * JsonUtil - the one piece of manual JSON *writing* this project needs on the
 * Java side. JSEngine already has a full JSON.parse/stringify pair, but
 * that's only reachable from inside a JS plugin's sandbox - WebSearch and
 * HtmlScraper build their JSON strings in plain Java (they're doing real
 * network I/O and HTML scanning, which the minimal JS engine can't do on its
 * own), so they need their own escaper to hand back valid JSON text that a
 * plugin can then JSON.parse() normally.
 */
final class JsonUtil {

    private JsonUtil() {
    }

    /** Escapes a string for use inside a JSON string literal (quotes not included). */
    static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuffer sb = new StringBuffer(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(' '); // control chars aren't worth a \\uXXXX escape here - just drop to a space
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** Wraps escape() with the surrounding quotes, for convenience at call sites. */
    static String quote(String s) {
        return "\"" + escape(s) + "\"";
    }
}
