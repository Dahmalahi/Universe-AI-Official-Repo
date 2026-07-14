package com.universeai;

import javax.microedition.lcdui.*;
import java.util.*;

/**
 * Shared bubble-based message list: layout, wrapping, scrolling, and drawing.
 * Extracted so ChatScreen (interactive) and HistoryScreen (read-only) render
 * pixel-identical bubbles from the same persisted record format, and any
 * future fix (wrapping, scrollbar, image captions) only has to happen once.
 *
 * Owns nothing about input, AI, or persistence - just: raw record strings in,
 * wrapped/scrolled bubbles out. Callers own the Canvas, its Commands, and its
 * key handling.
 */
public class BubbleList {

    /**
     * Marker prefix for a persisted AI image record. Layout after the marker:
     * "<imageData>\u0001<caption>" where imageData is ImageCodec's "WxH:hex"
     * text and caption is the plugin's bracketed name, e.g. "[Pixel Art]".
     * \u0001 (SOH) is used as a field separator since it can never appear in
     * either hex pixel data or normal typed text.
     */
    public static final String IMG_MARKER = "Universe AI\u0001IMG\u0001";
    public static final char FIELD_SEP = '\u0001';

    /**
     * Marker character wrapping an optional "HH:MM" timestamp prepended to a
     * persisted record, e.g. "\u000214:30\u0002You: hi". Stripped before any
     * other parsing (IMG_MARKER, "You:"/"Universe AI:") so it works uniformly
     * across every record kind. \u0002 (STX) can't appear in normal typed
     * text or in ImageCodec's hex payloads, same reasoning as FIELD_SEP above.
     */
    public static final char TS_MARKER = '\u0002';

    /** Wraps an "HH:MM" string in TS_MARKER so ChatScreen can prefix a record with it. */
    public static String timestampPrefix(String hhmm) {
        return hhmm == null || hhmm.length() == 0 ? "" : TS_MARKER + hhmm + TS_MARKER;
    }

    /** Strips a leading TS_MARKER timestamp from a raw record, if present, returning just the rest. */
    public static String stripTimestamp(String record) {
        if (record.length() > 0 && record.charAt(0) == TS_MARKER) {
            int end = record.indexOf(TS_MARKER, 1);
            if (end > 1) {
                return record.substring(end + 1);
            }
        }
        return record;
    }

    private static final int PAD = 6;          // interior bubble padding
    private static final int SIDE_MARGIN = 6;  // gap from the screen edge on the "far" side
    private static final int BLOCK_GAP = 6;    // vertical gap between bubbles
    private static final int LINE_H = 14;

    /** One full message rendered as a single rounded bubble. */
    private static final class MessageBlock {
        boolean isUser;
        Image image;       // null if text-only
        Vector lines;       // Vector<Vector<Theme.Span>> - wrapped+styled message text, or image caption lines
        String timestamp;   // "HH:MM", or null if this record had none
        int contentWidth;   // widest line / image width, pre-padding
        int contentHeight;  // text+image(+timestamp) height, pre-padding
        int blockHeight;    // contentHeight + 2*PAD + BLOCK_GAP - used for layout/scroll math
    }

    private Vector messages = new Vector();  // raw persisted record strings, in display order
    private Vector displayBlocks;            // Vector<MessageBlock>, rebuilt on change/resize
    private int wrapWidth = -1;
    private int scrollOffset = 0;            // pixel offset from the top of all content (0 = top)

    // ---- Feeding data in ----

    public void setMessages(Vector rawRecords) {
        this.messages = rawRecords;
        displayBlocks = null;
    }

    public void addMessage(String record) {
        messages.addElement(record);
        if (displayBlocks != null) {
            // Incremental: build just the new bubble, keep every already-built
            // block untouched. wrapWidth is only known once rebuildIfNeeded()
            // has run at least once; if it hasn't yet, leaving displayBlocks
            // null is fine - the next draw() builds everything, this message
            // included.
            displayBlocks.addElement(buildBlockFor(record, contentWidthFor(wrapWidth)));
        }
    }

    public void removeLast() {
        if (messages.size() > 0) {
            messages.removeElementAt(messages.size() - 1);
        }
        if (displayBlocks != null && displayBlocks.size() > 0) {
            displayBlocks.removeElementAt(displayBlocks.size() - 1);
        }
    }

    /**
     * Replaces the last message's raw record in place - used for the
     * progressive/typewriter reveal, which calls this on every tick (a
     * couple of characters at a time). Only the last bubble is re-wrapped;
     * previously this nulled out the entire displayBlocks vector, so every
     * bubble in the whole conversation got re-wrapped from scratch on every
     * tick of every reply - the more history piled up, the slower (and
     * eventually the more it stuttered/hung) each new reply became.
     */
    public void updateLast(String record) {
        if (messages.size() > 0) {
            messages.setElementAt(record, messages.size() - 1);
        } else {
            messages.addElement(record);
        }
        if (displayBlocks != null && displayBlocks.size() == messages.size()) {
            displayBlocks.setElementAt(buildBlockFor(record, contentWidthFor(wrapWidth)), displayBlocks.size() - 1);
        } else if (displayBlocks != null) {
            // out of sync (e.g. a resize landed between add and update) - safest
            // is a full rebuild rather than risk indexing the wrong block
            displayBlocks = null;
        }
    }

    /**
     * Inserts an older page of messages at the front - used when the user
     * scrolls to the top of what ChatScreen has currently loaded from
     * RecordStore and it pages in an earlier batch. Only the new blocks are
     * built; everything already on screen keeps its cached block, and the
     * scroll position is shifted by the same pixel height so the view
     * doesn't jump.
     */
    public void prependMessages(Vector olderRecordsInOrder) {
        int n = olderRecordsInOrder.size();
        if (n == 0) {
            return;
        }
        for (int i = n - 1; i >= 0; i--) {
            messages.insertElementAt(olderRecordsInOrder.elementAt(i), 0);
        }
        if (displayBlocks != null) {
            int maxContentWidth = contentWidthFor(wrapWidth);
            int addedHeight = 0;
            for (int i = n - 1; i >= 0; i--) {
                MessageBlock nb = buildBlockFor((String) olderRecordsInOrder.elementAt(i), maxContentWidth);
                displayBlocks.insertElementAt(nb, 0);
                addedHeight += nb.blockHeight;
            }
            scrollOffset += addedHeight;
        }
    }

    public int messageCount() {
        return messages.size();
    }

    /** Force a re-layout on the next draw() - call on resize (sizeChanged). */
    public void invalidate() {
        displayBlocks = null;
    }

    // ---- Layout: build one bubble block per message ----

    // Both text and image bubbles size themselves to their actual content
    // (see buildTextBlock/buildImageBlock: contentWidth comes from the real
    // line/image width, not this number) - this is only the ceiling they're
    // allowed to grow to before wrapping kicks in. Raised from 0.78 to 0.90
    // so a bubble with more content genuinely gets to occupy more of the
    // screen instead of wrapping sooner than it needs to.
    private int maxBubbleWidth(int canvasWidth) {
        return Math.max(60, (int) (canvasWidth * 0.90));
    }

    private void rebuildIfNeeded(int canvasWidth) {
        if (displayBlocks != null && wrapWidth == canvasWidth) {
            return;
        }
        wrapWidth = canvasWidth;
        displayBlocks = new Vector();
        int maxContentWidth = contentWidthFor(canvasWidth);
        for (int i = 0; i < messages.size(); i++) {
            displayBlocks.addElement(buildBlockFor((String) messages.elementAt(i), maxContentWidth));
        }
    }

    private int contentWidthFor(int canvasWidth) {
        return maxBubbleWidth(canvasWidth) - 2 * PAD;
    }

    private MessageBlock buildBlockFor(String msg, int maxContentWidth) {
        String timestamp = null;
        if (msg.length() > 0 && msg.charAt(0) == TS_MARKER) {
            int end = msg.indexOf(TS_MARKER, 1);
            if (end > 1) {
                timestamp = msg.substring(1, end);
                msg = msg.substring(end + 1);
            }
        }

        MessageBlock b;
        if (msg.startsWith(IMG_MARKER)) {
            b = buildImageBlock(msg, maxContentWidth);
        } else {
            boolean isUser = msg.startsWith("You:");
            b = buildTextBlock(msg, isUser, maxContentWidth);
        }

        b.timestamp = timestamp;
        if (timestamp != null && timestamp.length() > 0) {
            b.contentHeight += LINE_H;
            b.blockHeight = b.contentHeight + 2 * PAD + BLOCK_GAP;
        }
        return b;
    }

    private MessageBlock buildImageBlock(String msg, int maxContentWidth) {
        String rest = msg.substring(IMG_MARKER.length());
        int sep = rest.indexOf(FIELD_SEP);
        String imageData = sep >= 0 ? rest.substring(0, sep) : rest;
        String caption = sep >= 0 ? rest.substring(sep + 1) : "";

        MessageBlock b = new MessageBlock();
        b.isUser = false;
        b.image = ImageCodec.toImage(ImageCodec.decode(imageData));

        if (b.image == null) {
            caption = caption.length() == 0
                    ? "[image could not be displayed]"
                    : caption + " [image could not be displayed]";
        }
        b.lines = wrapStyled(caption, maxContentWidth);

        int textW = lineSetWidth(b.lines);
        int imgW = b.image != null ? b.image.getWidth() : 0;
        b.contentWidth = Math.max(textW, imgW);

        int imgH = b.image != null ? b.image.getHeight() + (b.lines.size() > 0 ? 3 : 0) : 0;
        b.contentHeight = imgH + b.lines.size() * LINE_H;
        b.blockHeight = b.contentHeight + 2 * PAD + BLOCK_GAP;
        return b;
    }

    private MessageBlock buildTextBlock(String msg, boolean isUser, int maxContentWidth) {
        // strip the "You: " / "Universe AI: " prefix - the bubble side already says who's talking
        String body = msg;
        if (isUser && body.startsWith("You: ")) {
            body = body.substring(5);
        } else if (!isUser && body.startsWith("Universe AI: ")) {
            body = body.substring(13);
        }

        MessageBlock b = new MessageBlock();
        b.isUser = isUser;
        b.image = null;
        b.lines = wrapStyled(body, maxContentWidth);
        b.contentWidth = lineSetWidth(b.lines);
        b.contentHeight = b.lines.size() * LINE_H;
        b.blockHeight = b.contentHeight + 2 * PAD + BLOCK_GAP;
        return b;
    }

    private Font fontFor(Theme.Span sp) {
        if (sp.italic) {
            return Theme.monoItalic();
        }
        return Theme.mono(); // bold is a color change, not a font change - see drawBlock()
    }

    private int lineSetWidth(Vector lines) {
        int max = 0;
        for (int i = 0; i < lines.size(); i++) {
            Vector line = (Vector) lines.elementAt(i);
            int w = 0;
            for (int j = 0; j < line.size(); j++) {
                Theme.Span sp = (Theme.Span) line.elementAt(j);
                w += fontFor(sp).stringWidth(sp.text);
            }
            if (w > max) max = w;
        }
        return max;
    }

    /**
     * Word-wraps text to maxWidth pixels, same break semantics as the old
     * plain wrapText (break on spaces, hard-break a single word longer than
     * the line) but working over Theme.Span runs from parseMarkdown() so
     * *bold* / _italic_ emphasis survives wrapping. Each returned line is a
     * Vector of Theme.Span - one or more spans drawn left to right.
     */
    private Vector wrapStyled(String text, int maxWidth) {
        Vector result = new Vector(); // Vector<Vector<Theme.Span>>
        Vector rawLines = StringUtil.split(text, '\n');
        for (int r = 0; r < rawLines.size(); r++) {
            String rawLine = (String) rawLines.elementAt(r);
            Vector spans = Theme.parseMarkdown(rawLine);

            // Break each span into word/space tokens so wrapping can happen at
            // word boundaries while every token still remembers its own style.
            Vector tokens = new Vector(); // Vector<Theme.Span>, each one word or one single space
            for (int si = 0; si < spans.size(); si++) {
                Theme.Span sp = (Theme.Span) spans.elementAt(si);
                Vector words = StringUtil.split(sp.text, ' ');
                for (int wi = 0; wi < words.size(); wi++) {
                    if (wi > 0) {
                        tokens.addElement(new Theme.Span(" ", sp.bold, sp.italic));
                    }
                    String w = (String) words.elementAt(wi);
                    if (w.length() > 0) {
                        tokens.addElement(new Theme.Span(w, sp.bold, sp.italic));
                    }
                }
            }

            Vector curLine = new Vector();
            int curWidth = 0;
            for (int ti = 0; ti < tokens.size(); ti++) {
                Theme.Span tok = (Theme.Span) tokens.elementAt(ti);
                Font tf = fontFor(tok);
                int tw = tf.stringWidth(tok.text);

                if (tok.text.equals(" ")) {
                    if (curLine.size() > 0 && curWidth + tw <= maxWidth) {
                        curLine.addElement(tok);
                        curWidth += tw;
                    }
                    continue;
                }

                if (tw > maxWidth) {
                    // single word wider than the bubble - hard break by character
                    if (curLine.size() > 0) {
                        trimTrailingSpace(curLine);
                        result.addElement(curLine);
                        curLine = new Vector();
                        curWidth = 0;
                    }
                    StringBuffer piece = new StringBuffer();
                    for (int ci = 0; ci < tok.text.length(); ci++) {
                        char c = tok.text.charAt(ci);
                        if (piece.length() > 0 && tf.stringWidth(piece.toString() + c) > maxWidth) {
                            Vector pieceLine = new Vector();
                            pieceLine.addElement(new Theme.Span(piece.toString(), tok.bold, tok.italic));
                            result.addElement(pieceLine);
                            piece = new StringBuffer();
                        }
                        piece.append(c);
                    }
                    if (piece.length() > 0) {
                        curLine.addElement(new Theme.Span(piece.toString(), tok.bold, tok.italic));
                        curWidth = tf.stringWidth(piece.toString());
                    }
                    continue;
                }

                if (curWidth + tw > maxWidth && curLine.size() > 0) {
                    trimTrailingSpace(curLine);
                    result.addElement(curLine);
                    curLine = new Vector();
                    curWidth = 0;
                }
                curLine.addElement(tok);
                curWidth += tw;
            }
            trimTrailingSpace(curLine);
            result.addElement(curLine); // always add, even if empty, to preserve blank raw lines
        }
        if (result.size() == 0) {
            result.addElement(new Vector());
        }
        return result;
    }

    /** Drops a trailing single-space token so lines don't end on a dangling space before a wrap. */
    private void trimTrailingSpace(Vector line) {
        if (line.size() > 0) {
            Theme.Span last = (Theme.Span) line.elementAt(line.size() - 1);
            if (last.text.equals(" ")) {
                line.removeElementAt(line.size() - 1);
            }
        }
    }

    // ---- Scrolling over variable-height bubbles ----

    /**
     * Max pixel offset that still leaves the bottom of the content flush
     * with the bottom of the viewport (0 if everything already fits).
     * Pixel-granularity on purpose: the old version of this returned a
     * *block index*, so scrollUp/scrollDown could only ever land on a whole
     * bubble boundary. That meant a single bubble taller than the visible
     * area (a long "open"/"wiki" reply, for instance) had no way to reveal
     * its lower half - the only block was already "fully included" from its
     * top, and there was nowhere further to scroll to. Measuring in pixels
     * instead lets the view stop partway through one oversized bubble.
     */
    public int computeMaxStart(int canvasWidth, int availableHeight) {
        rebuildIfNeeded(canvasWidth);
        int total = 0;
        for (int i = 0; i < displayBlocks.size(); i++) {
            total += ((MessageBlock) displayBlocks.elementAt(i)).blockHeight;
        }
        return Math.max(0, total - availableHeight);
    }

    public int getScrollOffset() {
        return scrollOffset;
    }

    public void scrollToEnd(int canvasWidth, int visibleHeight) {
        scrollOffset = computeMaxStart(canvasWidth, visibleHeight);
    }

    /** amount is in text lines (LINE_H px each) - callers keep passing "1", "PAGE_JUMP", etc. */
    public void scrollUp(int amount) {
        scrollOffset = Math.max(0, scrollOffset - amount * LINE_H);
    }

    public void scrollDown(int amount, int canvasWidth, int visibleHeight) {
        int maxStart = computeMaxStart(canvasWidth, visibleHeight);
        scrollOffset = Math.min(maxStart, scrollOffset + amount * LINE_H);
    }

    // ---- Drawing ----

    /** Draws every visible bubble between the given top/bottom y-bounds, plus the scroll indicator. */
    public void draw(Graphics g, int top, int bottom, int canvasWidth) {
        rebuildIfNeeded(canvasWidth);
        int availableHeight = bottom - top;
        int maxStart = computeMaxStart(canvasWidth, availableHeight);
        int start = Math.max(0, Math.min(scrollOffset, maxStart));

        // Walk the blocks to find which one the pixel offset `start` falls
        // inside, and how far into that block (in px) we've already
        // scrolled past - that's the piece that lets drawing resume
        // mid-bubble instead of only ever starting at a bubble's top.
        int cum = 0;
        int idx = 0;
        int skip = 0;
        while (idx < displayBlocks.size()) {
            MessageBlock b = (MessageBlock) displayBlocks.elementAt(idx);
            if (cum + b.blockHeight > start) {
                skip = start - cum;
                break;
            }
            cum += b.blockHeight;
            idx++;
        }

        // Clip to the viewport so a partially-scrolled bubble's off-screen
        // portion doesn't paint over the header/footer - this is what
        // actually makes drawing a bubble "from the middle" look right.
        int clipX = g.getClipX(), clipY = g.getClipY(), clipW = g.getClipWidth(), clipH = g.getClipHeight();
        g.clipRect(0, top, canvasWidth, Math.max(0, availableHeight));

        int y = top - skip;
        int i = idx;
        while (i < displayBlocks.size() && y < bottom) {
            y = drawBlock(g, (MessageBlock) displayBlocks.elementAt(i), y, canvasWidth, top, bottom);
            i++;
        }

        g.setClip(clipX, clipY, clipW, clipH);

        drawScrollbar(g, top, bottom, canvasWidth, maxStart);
    }

    /** Draws a thin scroll-position indicator on the right edge, only when content overflows. */
    private void drawScrollbar(Graphics g, int top, int bottom, int canvasWidth, int maxStart) {
        if (maxStart <= 0 || displayBlocks.size() == 0) {
            return; // everything fits - nothing to indicate
        }
        int trackX = canvasWidth - 3;
        int trackH = bottom - top;
        g.setColor(Theme.BORDER);
        g.drawLine(trackX, top, trackX, bottom);

        int clampedStart = Math.max(0, Math.min(scrollOffset, maxStart));
        int thumbH = Math.max(8, trackH / (maxStart + 1));
        int thumbY = top + (int) ((long) clampedStart * (trackH - thumbH) / maxStart);

        g.setColor(Theme.SCROLLBAR);
        g.fillRect(trackX - 1, thumbY, 3, thumbH);
    }

    /** Draws one bubble and returns the y position just below it. viewTop/viewBottom bound
     * what's actually visible - g's clipRect already prevents off-screen pixels from painting,
     * but it doesn't stop the drawString/drawImage *calls* themselves from happening, which is
     * the real cost on a large single bubble (a 5000-char wiki chunk can wrap to 800+ lines -
     * issuing 800 drawString calls every repaint when ~20 are visible is what stalls/stutters
     * on real hardware, not the pixel fill). Lines are laid out top-to-bottom, so once one line
     * starts at or past viewBottom every remaining line in the bubble is off-screen too and the
     * loop can stop outright rather than keep checking. */
    private int drawBlock(Graphics g, MessageBlock b, int y, int canvasWidth, int viewTop, int viewBottom) {
        int bubbleW = b.contentWidth + 2 * PAD;
        int bubbleH = b.contentHeight + 2 * PAD;
        int x = b.isUser ? canvasWidth - SIDE_MARGIN - bubbleW : SIDE_MARGIN;

        // Skip the fill/border calls too when the whole bubble is off-screen (a bubble
        // scrolled fully above viewTop or fully below viewBottom still gets its y computed
        // for layout, but there's no reason to ask the graphics layer to paint it).
        boolean bubbleVisible = (y + bubbleH) > viewTop && y < viewBottom;

        if (bubbleVisible) {
            g.setColor(b.isUser ? Theme.userBubble() : Theme.AI_BUBBLE);
            g.fillRoundRect(x, y, bubbleW, bubbleH, 8, 8);

            if (!b.isUser && b.image != null) {
                g.setColor(Theme.BORDER);
                g.drawRoundRect(x, y, bubbleW - 1, bubbleH - 1, 8, 8);
            }
        }

        int textColor = b.isUser ? Theme.USER_TEXT : Theme.AI_TEXT;
        int boldColor = b.isUser ? Theme.BOLD_ON_USER : Theme.ACCENT;
        int cy = y + PAD;
        Font mono = Theme.mono();
        g.setFont(mono);

        if (b.image != null) {
            int imgH = b.image.getHeight();
            if (cy + imgH > viewTop && cy < viewBottom) {
                int imgX = x + PAD + (b.contentWidth - b.image.getWidth()) / 2;
                g.drawImage(b.image, imgX, cy, Graphics.TOP | Graphics.LEFT);
            }
            cy += imgH + (b.lines.size() > 0 ? 3 : 0);
        }

        for (int j = 0; j < b.lines.size(); j++) {
            if (cy >= viewBottom) {
                break; // this and every remaining line in the bubble are below the viewport
            }
            if (cy + LINE_H > viewTop) {
                Vector line = (Vector) b.lines.elementAt(j);
                int lx = x + PAD;
                for (int k = 0; k < line.size(); k++) {
                    Theme.Span sp = (Theme.Span) line.elementAt(k);
                    Font sf = fontFor(sp);
                    g.setFont(sf);
                    g.setColor(sp.bold ? boldColor : textColor);
                    g.drawString(sp.text, lx, cy, Graphics.TOP | Graphics.LEFT);
                    lx += sf.stringWidth(sp.text);
                }
                g.setFont(mono);
            }
            cy += LINE_H;
        }

        if (b.timestamp != null && b.timestamp.length() > 0 && cy < viewBottom && cy + LINE_H > viewTop) {
            g.setColor(Theme.MUTED);
            int tsW = mono.stringWidth(b.timestamp);
            g.drawString(b.timestamp, x + bubbleW - PAD - tsW, cy, Graphics.TOP | Graphics.LEFT);
        }

        return y + bubbleH + BLOCK_GAP;
    }
}