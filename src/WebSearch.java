package com.universeai;

import java.util.Vector;

/**
 * WebSearch - the "search" half of the new networking trio (get/post/search/
 * scrape). Same idea as this project's earlier Doogle Browser worker (DDG
 * Lite scraping through a Cloudflare proxy), reimplemented here as a plain
 * Java helper so both the "search" chat command and any JS plugin's
 * search(query) global can share it.
 *
 * DuckDuckGo's "lite" HTML results page (no JS, table-based markup) is
 * fetched through HttpHelper.get(), which already tunnels everything via
 * cf-proxy.ndukadavid70.workers.dev. The page is then scanned with
 * HtmlScraper's link-extraction helpers rather than a bespoke parser, and
 * DDG's own "/l/?uddg=<encoded target>" redirect wrapper is unwrapped so the
 * real destination URL comes back, not a DDG bounce link.
 *
 * This is inherently best-effort: it depends on DuckDuckGo's lite markup
 * staying roughly stable. If DDG changes it enough to break this, results
 * will just come back empty rather than throw - callers already have to
 * handle "no results" for other reasons (offline, query too obscure, etc).
 */
final class WebSearch {

    private static final String SEARCH_URL = "http://lite.duckduckgo.com/lite/?q=";
    private static final int MAX_RESULTS = 8;
    private static final String DDG_REDIRECT_PREFIX_1 = "//duckduckgo.com/l/?uddg=";
    private static final String DDG_REDIRECT_PREFIX_2 = "http://duckduckgo.com/l/?uddg=";

    private WebSearch() {
    }

    /** Runs the search and returns {"query":"...","results":[{"title":"...","url":"..."}]} - never null. */
    static String searchJson(String query) {
        if (query == null || query.trim().length() == 0) {
            return "{\"query\":\"\",\"results\":[]}";
        }
        String q = query.trim();
        String html = HttpHelper.get(SEARCH_URL + StringUtil.urlEncode(q));
        if (html == null) {
            return "{\"query\":" + JsonUtil.quote(q) + ",\"error\":\"Fetch failed\",\"results\":[]}";
        }

        Vector hrefs = new Vector();
        Vector texts = new Vector();
        HtmlScraper.collectLinks(html, hrefs, texts, 60); // grab generously, then filter down below

        StringBuffer json = new StringBuffer();
        json.append("{\"query\":").append(JsonUtil.quote(q)).append(",\"results\":[");
        int kept = 0;
        for (int i = 0; i < hrefs.size() && kept < MAX_RESULTS; i++) {
            String href = resolveRedirect((String) hrefs.elementAt(i));
            String title = (String) texts.elementAt(i);
            if (!isLikelyResultLink(href, title)) {
                continue;
            }
            if (kept > 0) json.append(",");
            json.append("{\"title\":").append(JsonUtil.quote(title))
                .append(",\"url\":").append(JsonUtil.quote(href)).append("}");
            kept++;
        }
        json.append("]}");
        return json.toString();
    }

    /** Unwraps DuckDuckGo's own "bounce through us first" redirect links to get the real destination. */
    private static String resolveRedirect(String href) {
        int idx = -1;
        String prefix = null;
        if (href.startsWith(DDG_REDIRECT_PREFIX_1)) {
            prefix = DDG_REDIRECT_PREFIX_1;
        } else if (href.startsWith(DDG_REDIRECT_PREFIX_2)) {
            prefix = DDG_REDIRECT_PREFIX_2;
        }
        if (prefix == null) {
            return href;
        }
        String rest = href.substring(prefix.length());
        int amp = rest.indexOf('&');
        String encoded = amp >= 0 ? rest.substring(0, amp) : rest;
        return StringUtil.urlDecode(encoded);
    }

    /** Filters out DuckDuckGo's own nav/chrome links, leaving only what look like real result links. */
    private static boolean isLikelyResultLink(String href, String title) {
        if (href == null || title == null || title.trim().length() < 3) {
            return false;
        }
        if (href.indexOf("duckduckgo.com") >= 0) {
            return false; // still points at DDG itself (nav, "more results", settings, etc.) - not a real hit
        }
        return StringUtil.startsWithIgnoreCase(href, "http://") || StringUtil.startsWithIgnoreCase(href, "https://");
    }
}
