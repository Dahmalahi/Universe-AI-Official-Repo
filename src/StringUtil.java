package com.universeai;

import java.util.Vector;

public class StringUtil {

    public static Vector split(String s, char delim) {
        Vector parts = new Vector();
        StringBuffer cur = new StringBuffer();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == delim) {
                parts.addElement(cur.toString());
                cur = new StringBuffer();
            } else {
                cur.append(c);
            }
        }
        parts.addElement(cur.toString());
        return parts;
    }

    public static String urlEncode(String s) {
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append(c);
            } else if (c == ' ') {
                sb.append("%20");
            } else {
                String hex = Integer.toHexString(c & 0xFF);
                if (hex.length() == 1) {
                    hex = "0" + hex;
                }
                sb.append('%').append(hex.toUpperCase());
            }
        }
        return sb.toString();
    }

    /** Reverses urlEncode()'s %XX escaping (and turns literal '+' into a space, the common form-encoding convention). */
    public static String urlDecode(String s) {
        StringBuffer sb = new StringBuffer(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                try {
                    int val = Integer.parseInt(s.substring(i + 1, i + 3), 16);
                    sb.append((char) val);
                    i += 3;
                    continue;
                } catch (NumberFormatException e) {
                    // not a valid %XX escape - fall through and treat '%' literally
                }
            } else if (c == '+') {
                sb.append(' ');
                i++;
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    public static boolean startsWithIgnoreCase(String s, String prefix) {
        if (s.length() < prefix.length()) {
            return false;
        }
        return s.substring(0, prefix.length()).toLowerCase().equals(prefix.toLowerCase());
    }

    public static boolean endsWithIgnoreCase(String s, String suffix) {
        if (s.length() < suffix.length()) {
            return false;
        }
        return s.substring(s.length() - suffix.length()).toLowerCase().equals(suffix.toLowerCase());
    }

    /** Joins a Vector of Strings with separator between each element. */
    public static String join(Vector strings, String separator) {
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < strings.size(); i++) {
            if (i > 0) {
                sb.append(separator);
            }
            sb.append((String) strings.elementAt(i));
        }
        return sb.toString();
    }

    public static boolean contains(String str, String substr) {
        return str.indexOf(substr) != -1;
    }

    /** Replaces every occurrence of find with replace in str (literal, non-regex - CLDC 1.1 has no regex). */
    public static String replace(String str, String find, String replace) {
        if (find.length() == 0) {
            return str;
        }
        int idx = str.indexOf(find);
        if (idx < 0) {
            return str;
        }
        StringBuffer sb = new StringBuffer();
        int pos = 0;
        while (idx >= 0) {
            sb.append(str.substring(pos, idx));
            sb.append(replace);
            pos = idx + find.length();
            idx = str.indexOf(find, pos);
        }
        sb.append(str.substring(pos));
        return sb.toString();
    }
}
