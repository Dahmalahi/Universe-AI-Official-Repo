package com.universeai;

import java.util.Vector;

/**
 * Minimal dotted-numeric version comparison ("1.2" vs "1.10" vs "2.0"), CLDC 1.1
 * compatible (no generics, no java.util regex/split). Plain string comparison is
 * wrong here - "1.9" > "1.10" alphabetically even though 1.10 is the newer
 * version - so plugin update checks need this instead.
 *
 * Non-numeric or missing segments are treated as 0, and a null/empty version
 * compares as strictly older than anything real, so a plugin installed before
 * this project tracked versions still gets flagged as updatable rather than
 * silently never offering an upgrade.
 */
public class VersionUtil {

    /** True if candidate is a strictly newer version than current. */
    public static boolean isNewer(String candidate, String current) {
        return compare(candidate, current) > 0;
    }

    /** Returns <0 if a<b, 0 if equal, >0 if a>b - standard comparator contract. */
    public static int compare(String a, String b) {
        int[] pa = parse(a);
        int[] pb = parse(b);
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) {
                return va - vb;
            }
        }
        return 0;
    }

    private static int[] parse(String v) {
        if (v == null || v.trim().length() == 0) {
            return new int[0];
        }
        Vector parts = StringUtil.split(v.trim(), '.');
        int[] out = new int[parts.size()];
        for (int i = 0; i < parts.size(); i++) {
            out[i] = toInt((String) parts.elementAt(i));
        }
        return out;
    }

    /** Pulls the leading digits out of a segment (e.g. "3-beta" -> 3, "v2" -> 0
     * since 'v' isn't a digit and stops the scan immediately - versions here are
     * expected as plain dotted numbers, this is just a safety net against a
     * malformed one throwing instead of comparing as best-effort). */
    private static int toInt(String s) {
        int n = 0;
        int i = 0;
        boolean any = false;
        while (i < s.length() && Character.isDigit(s.charAt(i))) {
            n = n * 10 + (s.charAt(i) - '0');
            any = true;
            i++;
        }
        return any ? n : 0;
    }
}
