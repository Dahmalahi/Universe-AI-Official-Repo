package com.universeai;

import java.util.Vector;

/**
 * HtmlScraper - turns a fetched web page into a small structured JSON object
 * instead of a wall of raw markup: {"url","title","headings":[...],
 * "paragraphs":[...],"links":[{"text","href"}, ...]}.
 *
 * CLDC 1.1 has neither a real HTML/DOM parser nor java.util.regex, so this is
 * all manual indexOf/substring scanning - the same style already used
 * elsewhere in this project (DSparkClient's extractJsonString, the Doogle
 * Browser worker's HTML rewriting). It is deliberately best-effort: it won't
 * handle every malformed page on the web, but it's enough to pull a usable
 * summary out of typical article/blog/news markup, and it caps everything
 * (paragraph count, link count, total length) so a huge page can't blow the
 * heap on a feature phone.
 */
final class HtmlScraper {

    private static final int MAX_PARAGRAPHS = 12;
    private static final int MAX_LINKS = 20;
    private static final int MAX_FIELD_LEN = 400;   // per paragraph/heading/link-text
    private static final int MAX_HTML_LEN = 200000; // truncate absurdly large pages before scanning at all

    private HtmlScraper() {
    }

    /** Fetches url through the CF proxy (HttpHelper.get) and returns it scraped to JSON. Never null. */
    static String scrapeUrlToJson(String url) {
        if (url == null || url.trim().length() == 0) {
            return "{\"error\":\"No URL given\"}";
        }
        String html = HttpHelper.get(url.trim());
        if (html == null) {
            return "{\"error\":\"Fetch failed\",\"url\":" + JsonUtil.quote(url.trim()) + "}";
        }
        return htmlToJson(html, url.trim());
    }

    /** Pure converter - no network I/O - so it's separately testable and reusable (e.g. WebSearch result pages). */
    static String htmlToJson(String html, String sourceUrl) {
        if (html.length() > MAX_HTML_LEN) {
            html = html.substring(0, MAX_HTML_LEN);
        }
        // Strip script/style blocks up front - their contents would otherwise
        // pollute paragraph/text extraction below.
        String cleaned = stripBlock(stripBlock(html, "script"), "style");

        String title = truncate(stripTags(extractFirstTag(cleaned, "title")), MAX_FIELD_LEN);

        Vector headings = new Vector();
        collectTagText(cleaned, "h1", headings, MAX_PARAGRAPHS);
        collectTagText(cleaned, "h2", headings, MAX_PARAGRAPHS);
        collectTagText(cleaned, "h3", headings, MAX_PARAGRAPHS);

        Vector paragraphs = new Vector();
        collectTagText(cleaned, "p", paragraphs, MAX_PARAGRAPHS);

        Vector linkHrefs = new Vector();
        Vector linkTexts = new Vector();
        collectLinks(cleaned, linkHrefs, linkTexts, MAX_LINKS);

        StringBuffer json = new StringBuffer();
        json.append("{");
        json.append("\"url\":").append(JsonUtil.quote(sourceUrl)).append(",");
        json.append("\"title\":").append(JsonUtil.quote(title)).append(",");
        json.append("\"headings\":").append(stringArray(headings)).append(",");
        json.append("\"paragraphs\":").append(stringArray(paragraphs)).append(",");
        json.append("\"links\":[");
        for (int i = 0; i < linkHrefs.size(); i++) {
            if (i > 0) json.append(",");
            json.append("{\"text\":").append(JsonUtil.quote((String) linkTexts.elementAt(i)))
                .append(",\"href\":").append(JsonUtil.quote((String) linkHrefs.elementAt(i))).append("}");
        }
        json.append("]}");
        return json.toString();
    }

    // ---------------------------------------------------------------
    // Manual scanning helpers - package-private so WebSearch can reuse them
    // ---------------------------------------------------------------

    /** Removes every <tag ...>...</tag> block (case-insensitive), e.g. <script>/<style>. */
    static String stripBlock(String html, String tag) {
        String openLower = "<" + tag;
        String closeLower = "</" + tag;
        String lower = html.toLowerCase();
        StringBuffer out = new StringBuffer(html.length());
        int i = 0;
        while (i < html.length()) {
            int openIdx = lower.indexOf(openLower, i);
            if (openIdx < 0) {
                out.append(html.substring(i));
                break;
            }
            out.append(html.substring(i, openIdx));
            int closeIdx = lower.indexOf(closeLower, openIdx);
            if (closeIdx < 0) {
                break; // unterminated block - drop the rest rather than risk scanning garbage
            }
            int afterClose = lower.indexOf('>', closeIdx);
            i = (afterClose < 0) ? html.length() : afterClose + 1;
        }
        return out.toString();
    }

    /** First <tag ...>CONTENT</tag> match, raw (still has nested markup) - null if absent. */
    static String extractFirstTag(String html, String tag) {
        String lower = html.toLowerCase();
        int openIdx = lower.indexOf("<" + tag);
        if (openIdx < 0) return null;
        int gt = lower.indexOf('>', openIdx);
        if (gt < 0) return null;
        int closeIdx = lower.indexOf("</" + tag, gt);
        if (closeIdx < 0) return null;
        return html.substring(gt + 1, closeIdx);
    }

    /** Appends up to `max` stripped-text occurrences of <tag>...</tag> into `out`. */
    static void collectTagText(String html, String tag, Vector out, int max) {
        String lower = html.toLowerCase();
        int pos = 0;
        while (out.size() < max) {
            int openIdx = lower.indexOf("<" + tag, pos);
            if (openIdx < 0) break;
            int gt = lower.indexOf('>', openIdx);
            if (gt < 0) break;
            int closeIdx = lower.indexOf("</" + tag, gt);
            if (closeIdx < 0) break;
            String text = truncate(stripTags(html.substring(gt + 1, closeIdx)), MAX_FIELD_LEN);
            if (text.length() > 0) {
                out.addElement(text);
            }
            pos = closeIdx + tag.length() + 3;
        }
    }

    /** Appends up to `max` (href, anchorText) pairs from <a href="...">text</a> tags. */
    static void collectLinks(String html, Vector hrefsOut, Vector textsOut, int max) {
        String lower = html.toLowerCase();
        int pos = 0;
        while (hrefsOut.size() < max) {
            int openIdx = lower.indexOf("<a", pos);
            if (openIdx < 0) break;
            int gt = lower.indexOf('>', openIdx);
            if (gt < 0) break;
            String tagAttrs = html.substring(openIdx, gt);
            int closeIdx = lower.indexOf("</a", gt);
            if (closeIdx < 0) break;

            String href = extractAttr(tagAttrs, "href");
            String text = truncate(stripTags(html.substring(gt + 1, closeIdx)), MAX_FIELD_LEN);
            pos = closeIdx + 3;

            if (href != null && href.length() > 0 && text.length() > 0
                    && !StringUtil.startsWithIgnoreCase(href, "javascript:")
                    && !href.equals("#")) {
                hrefsOut.addElement(href);
                textsOut.addElement(text);
            }
        }
    }

    /** Pulls attr="value" (or attr='value') out of a raw "<a ...>"-style attribute blob. */
    static String extractAttr(String tagAttrs, String attr) {
        String lower = tagAttrs.toLowerCase();
        int idx = lower.indexOf(attr + "=");
        if (idx < 0) return null;
        int i = idx + attr.length() + 1;
        if (i >= tagAttrs.length()) return null;
        char quote = tagAttrs.charAt(i);
        if (quote != '"' && quote != '\'') return null;
        int end = tagAttrs.indexOf(quote, i + 1);
        if (end < 0) return null;
        return tagAttrs.substring(i + 1, end);
    }

    /** Strips all <...> markup from a fragment and decodes the handful of common HTML entities. */
    static String stripTags(String fragment) {
        if (fragment == null) return "";
        StringBuffer sb = new StringBuffer(fragment.length());
        boolean inTag = false;
        for (int i = 0; i < fragment.length(); i++) {
            char c = fragment.charAt(i);
            if (c == '<') {
                inTag = true;
            } else if (c == '>') {
                inTag = false;
            } else if (!inTag) {
                sb.append(c);
            }
        }
        return decodeEntities(collapseWhitespace(sb.toString()));
    }

    static String collapseWhitespace(String s) {
        StringBuffer sb = new StringBuffer(s.length());
        boolean lastWasSpace = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean isSpace = (c == ' ' || c == '\t' || c == '\n' || c == '\r');
            if (isSpace) {
                if (!lastWasSpace && sb.length() > 0) sb.append(' ');
                lastWasSpace = true;
            } else {
                sb.append(c);
                lastWasSpace = false;
            }
        }
        int len = sb.length();
        while (len > 0 && sb.charAt(len - 1) == ' ') len--;
        sb.setLength(len);
        return sb.toString();
    }

    static String decodeEntities(String s) {
        if (s.indexOf('&') < 0) return s;
        StringBuffer sb = new StringBuffer(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '&') {
                int semi = s.indexOf(';', i + 1);
                if (semi > i && semi - i <= 8) {
                    String ent = s.substring(i + 1, semi);
                    String rep = entityFor(ent);
                    if (rep != null) {
                        sb.append(rep);
                        i = semi + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static String entityFor(String ent) {
        if (ent.equals("amp")) return "&";
        if (ent.equals("lt")) return "<";
        if (ent.equals("gt")) return ">";
        if (ent.equals("quot")) return "\"";
        if (ent.equals("apos") || ent.equals("#39")) return "'";
        if (ent.equals("nbsp")) return " ";
        if (ent.equals("mdash") || ent.equals("#8212")) return "-";
        if (ent.equals("ndash") || ent.equals("#8211")) return "-";
        if (ent.equals("hellip") || ent.equals("#8230")) return "...";
        if (ent.equals("#39")) return "'";
        return null; // unknown entity - leave the original "&xyz;" text alone
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String stringArray(Vector items) {
        StringBuffer sb = new StringBuffer("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(JsonUtil.quote((String) items.elementAt(i)));
        }
        sb.append("]");
        return sb.toString();
    }
}
