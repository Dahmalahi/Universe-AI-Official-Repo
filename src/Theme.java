package com.universeai;

import javax.microedition.lcdui.Font;
import java.util.Vector;

/**
 * Shared look & feel: a Termux-style dark, monospace terminal base, with
 * Anthropic/Claude's warm clay accent color for branding and the user's own
 * chat bubbles.
 *
 * Only MainCanvas and ChatScreen apply this fully - they're custom-painted
 * Canvas screens, so every pixel is under our control. PluginScreen (List) and
 * HistoryScreen (Form) are native MIDP high-level UI widgets; MIDP gives apps
 * no API to recolor those, so they still follow the phone's own theme.
 */
public class Theme {

    // ---- Palette ----
    public static final int BG = 0x0E0E10;           // near-black terminal background

    // ACCENT/ACCENT_DIM are user-selectable (see SettingsScreen) so they're
    // plain mutable statics rather than final constants; DEFAULT_ACCENT* are
    // what they reset to and what a brand-new install starts with.
    private static final int DEFAULT_ACCENT = 0xC96442;      // Anthropic clay/coral
    private static final int DEFAULT_ACCENT_DIM = 0x8A4A33;  // pressed / unselected-but-tinted variant
    public static int ACCENT = DEFAULT_ACCENT;
    public static int ACCENT_DIM = DEFAULT_ACCENT_DIM;

    public static final int AI_BUBBLE = 0x1B1B1E;      // dark gray bubble
    public static final int AI_TEXT = 0xECECE3;        // warm off-white

    // The user's own bubble fill always follows ACCENT - see userBubble() below
    // rather than a separate USER_BUBBLE constant, since ACCENT itself changes.
    public static final int USER_TEXT = 0xFFFFFF;

    public static final int MUTED = 0x6B6B6B;          // footers / hints
    public static final int MUTED_BRIGHT = 0x9A9A9A;   // unselected menu items
    public static final int BORDER = 0x2A2A2D;         // subtle separators

    public static final int HEADER_BG = 0x1A1A1D;       // header bar fill, slightly lifted off BG
    public static final int FOOTER_BG = 0x1A1A1D;       // footer bar fill
    public static final int SELECTED_BG = 0x2A2A3D;     // menu row highlight (distinct from chat bubbles)
    public static final int SCROLLBAR = 0x3A3A4D;       // ChatScreen scroll position indicator

    // *bold* text inside a chat bubble is emphasized with a color swap rather
    // than a heavier font weight (see parseMarkdown() below); these are the
    // two colors used depending which bubble it's rendered on, since a single
    // "bold color" wouldn't read against both a dark AI bubble and an
    // accent-colored user bubble.
    public static final int BOLD_ON_USER = 0xFFE3B8;   // warm highlight, readable against the accent-colored user bubble

    /** Named accent presets a user can pick in Settings. Index 0 is always the app default. */
    public static final String[] ACCENT_NAMES = { "Default", "Blue", "Green", "Purple", "Red" };
    private static final int[] ACCENT_VALUES = { DEFAULT_ACCENT, 0x3B82C4, 0x3FA34D, 0x8A5FBF, 0xC0392B };
    private static final int[] ACCENT_DIM_VALUES = { DEFAULT_ACCENT_DIM, 0x2A5D89, 0x2C7236, 0x5F3F82, 0x862119 };
    private static int accentIndex = 0;

    /** Returns the bubble fill color for the user's own messages - always follows ACCENT. */
    public static int userBubble() {
        return ACCENT;
    }

    public static int getAccentIndex() {
        return accentIndex;
    }

    /**
     * Switches the accent palette by preset index (see ACCENT_NAMES). Out-of-range
     * indices are ignored rather than throwing, so a corrupted/stale saved
     * preference just falls back to whatever's currently active instead of
     * crashing the screen that reads it.
     */
    public static void setAccentPreset(int index) {
        if (index < 0 || index >= ACCENT_VALUES.length) {
            return;
        }
        accentIndex = index;
        ACCENT = ACCENT_VALUES[index];
        ACCENT_DIM = ACCENT_DIM_VALUES[index];
    }

    // ---- Fonts (monospace everywhere = the Termux part of the look) ----

    // User-selectable text size (see SettingsScreen) - SIZE_INDEX_* map onto
    // MIDP's own Font.SIZE_SMALL/MEDIUM/LARGE constants, which is all a J2ME
    // app is allowed to ask for; there's no arbitrary point size in MIDP 2.0.
    public static final int SIZE_SMALL = 0;
    public static final int SIZE_MEDIUM = 1;
    public static final int SIZE_LARGE = 2;
    public static final String[] SIZE_NAMES = { "Small", "Medium", "Large" };
    private static final int[] FONT_SIZE_CONSTANTS = { Font.SIZE_SMALL, Font.SIZE_MEDIUM, Font.SIZE_LARGE };
    private static int fontSizeIndex = SIZE_SMALL;

    public static void setFontSizeIndex(int index) {
        if (index < 0 || index >= FONT_SIZE_CONSTANTS.length) {
            return;
        }
        fontSizeIndex = index;
    }

    public static int getFontSizeIndex() {
        return fontSizeIndex;
    }

    public static Font mono() {
        return Font.getFont(Font.FACE_MONOSPACE, Font.STYLE_PLAIN, FONT_SIZE_CONSTANTS[fontSizeIndex]);
    }

    public static Font monoBold() {
        return Font.getFont(Font.FACE_MONOSPACE, Font.STYLE_BOLD, FONT_SIZE_CONSTANTS[fontSizeIndex]);
    }

    public static Font monoItalic() {
        return Font.getFont(Font.FACE_MONOSPACE, Font.STYLE_ITALIC, FONT_SIZE_CONSTANTS[fontSizeIndex]);
    }

    // ---- Markdown (chat bubble emphasis: *bold*, _italic_) ----

    /** One contiguous run of same-styled text, as produced by parseMarkdown(). */
    public static final class Span {
        public String text;
        public boolean bold;
        public boolean italic;
        public Span(String text, boolean bold, boolean italic) {
            this.text = text;
            this.bold = bold;
            this.italic = italic;
        }
    }

    /**
     * Splits raw text into a Vector of Spans, stripping *bold* and _italic_
     * markers and tagging the text they wrapped. Markers only count as
     * emphasis when there's a real character (not a space) directly inside
     * both sides and a matching closing marker exists later in the string -
     * so a lone "*" used as a bullet point or multiplication sign, or a "_"
     * in a variable name, is left as plain text rather than accidentally
     * swallowed. Markers don't nest (the first "*"/"_" found closes the
     * span), which covers the common single-emphasis case this app's short
     * replies actually use without the ambiguity of a full markdown parser.
     */
    public static Vector parseMarkdown(String raw) {
        Vector spans = new Vector();
        int n = raw.length();
        StringBuffer plain = new StringBuffer();
        int i = 0;
        while (i < n) {
            char c = raw.charAt(i);
            if ((c == '*' || c == '_') && i + 1 < n && raw.charAt(i + 1) != ' ' && raw.charAt(i + 1) != c) {
                int close = findCloseMarker(raw, i + 1, c);
                if (close > i + 1 && raw.charAt(close - 1) != ' ') {
                    if (plain.length() > 0) {
                        spans.addElement(new Span(plain.toString(), false, false));
                        plain = new StringBuffer();
                    }
                    spans.addElement(new Span(raw.substring(i + 1, close), c == '*', c == '_'));
                    i = close + 1;
                    continue;
                }
            }
            plain.append(c);
            i++;
        }
        if (plain.length() > 0 || spans.size() == 0) {
            spans.addElement(new Span(plain.toString(), false, false));
        }
        return spans;
    }

    private static int findCloseMarker(String s, int from, char marker) {
        for (int j = from; j < s.length(); j++) {
            if (s.charAt(j) == marker) {
                return j;
            }
        }
        return -1;
    }

    // ---- Adaptive text (footer hints etc.) ----

    /**
     * Picks the widest of a set of candidate strings (ordered most- to least-descriptive)
     * that still fits within maxWidth pixels when drawn in the given font. Falls back to
     * the shortest candidate, hard-truncated with "..." if even that overflows. Used so
     * footer hint text degrades gracefully on narrow screens instead of clipping - see
     * MainCanvas/ChatScreen/StoragePickerScreen footers.
     */
    public static String fitText(Font f, String[] candidates, int maxWidth) {
        for (int i = 0; i < candidates.length; i++) {
            if (f.stringWidth(candidates[i]) <= maxWidth) {
                return candidates[i];
            }
        }
        String shortest = candidates[candidates.length - 1];
        String ellipsis = "...";
        if (f.stringWidth(ellipsis) >= maxWidth) {
            return ""; // absurdly narrow screen - draw nothing rather than garbage
        }
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < shortest.length(); i++) {
            sb.append(shortest.charAt(i));
            if (f.stringWidth(sb.toString() + ellipsis) > maxWidth) {
                sb.setLength(sb.length() - 1);
                break;
            }
        }
        return sb.toString() + ellipsis;
    }

    /**
     * Word-wraps a string into a Vector of Strings (lines), each fitting within
     * maxWidth pixels when drawn in the given font. Breaks on spaces where possible;
     * a single word longer than maxWidth is hard-broken mid-word so it still can't
     * run off-canvas. Used for list rows (e.g. PluginScreen) where content length
     * is dynamic/unbounded and a single drawString would otherwise get chopped off
     * the edge of the screen.
     */
    public static Vector wrapText(Font f, String s, int maxWidth) {
        Vector lines = new Vector();
        int len = s.length();
        int start = 0;
        while (start < len) {
            int end = start;
            int lastSpace = -1;
            while (end < len) {
                char c = s.charAt(end);
                if (c == ' ') {
                    lastSpace = end;
                }
                if (f.stringWidth(s.substring(start, end + 1)) > maxWidth) {
                    break;
                }
                end++;
            }
            if (end >= len) {
                // Rest of the string fits on this final line.
                lines.addElement(s.substring(start));
                break;
            }
            if (lastSpace > start) {
                // Break at the last space before the overflow point.
                lines.addElement(s.substring(start, lastSpace));
                start = lastSpace + 1;
            } else if (end > start) {
                // No space to break on (single long word) - hard break at the limit.
                lines.addElement(s.substring(start, end));
                start = end;
            } else {
                // Even one character doesn't fit - take it anyway to avoid looping forever.
                lines.addElement(s.substring(start, start + 1));
                start++;
            }
        }
        if (lines.size() == 0) {
            lines.addElement("");
        }
        return lines;
    }
}