package com.universeai;

import java.util.*;
import javax.microedition.lcdui.Image;

/**
 * JSEngine - a small JavaScript-subset interpreter for J2ME (CLDC 1.1 / MIDP 2.0).
 *
 * This is what makes plugins "real" instead of a hardcoded if/else chain: a plugin
 * .txt file's Code: section is actual JavaScript, parsed into an AST once and
 * tree-walked on every execute(). No java.util.regex, no generics, no autoboxing -
 * everything here compiles and runs under CLDC 1.1.
 *
 * Supported language subset:
 *   var, function declarations, if/else, for(;;), while, return, break, continue,
 *   try/catch, throw, arrays ([1,2,3], arr[i], arr.length), and object literals
 *   ({a:1, b:2}, obj.key, obj["key"], insertion-ordered keys) via JSObject.
 *   string methods (split, trim, toUpperCase, toLowerCase, indexOf, replace,
 *   charAt, charCodeAt, substring, length), Math.* (sqrt, pow, abs, floor, ceil,
 *   round, random, max, min), parseFloat/parseInt/Number/String, eval(),
 *   regex literals /pattern/flags with BASIC support (literal alternation a|b|c
 *   and \s \d \w \n \t classes, no quantifiers/groups), and the plugin built-ins
 *   get(url), post(url,data), search(query), scrape(url), random(min,max).
 *   get/post/scrape all tunnel through HttpHelper's Cloudflare CORS proxy
 *   (cf-proxy.ndukadavid70.workers.dev); search(query) scrapes DuckDuckGo's
 *   lite results page through the same proxy (see WebSearch.java) and
 *   scrape(url) returns a small JSON object {title,headings,paragraphs,links}
 *   instead of raw HTML (see HtmlScraper.java) - both return JSON text, so a
 *   plugin can pull the fields it needs with JSON.parse(search("...")).
 *
 *   Built-in globals: JSON (stringify/parse), Date (now(); new Date()/new
 *   Date(millis) with getTime()/valueOf() only - no calendar math, see JSDate),
 *   Array (new Array(), new Array(len)), Object (new Object(), same as {}),
 *   Function (marker only, for `typeof fn === "function"` / instanceof checks),
 *   and Error/TypeError/RangeError/SyntaxError (new Error("msg") -> a plain
 *   JSObject with .name/.message; throwing one uncaught surfaces just
 *   "name: message" via errorToStr(), not a raw object dump). `new Fn()` on a
 *   user-defined function also works and approximates a constructor call.
 *
 *   Offline pixel drawing: newImage(w,h) creates a JSImage (max 96x96) backed by
 *   a packed 0xRRGGBB pixel buffer. Draw on it with img.setPixel(x,y,color),
 *   img.getPixel(x,y), img.clear(color), img.fillRect/drawRect(x,y,w,h,color),
 *   img.drawLine(x1,y1,x2,y2,color), img.fillCircle(cx,cy,r,color), img.width,
 *   img.height. Build colors with rgb(r,g,b). There's no bitmap surface for
 *   plugins to paint onto (results are text), so returning a JSImage - or
 *   calling img.toAscii() explicitly - renders it as luminance-ramped ASCII art,
 *   one canvas row per line, same idea as Utils.drawAscii() but generated
 *   pixel-by-pixel instead of hand-typed.
 */
public class JSEngine {

    /** RecordStore backing remember()/recall() - small cross-call scratch space for plugins. */
    private static final String STORE_PLUGIN_KV = "plugin_kv";

    /** Cap on a downloaded image's compressed size before fetchImage() will even attempt to decode it. */
    private static final int MAX_IMAGE_FETCH_BYTES = 200000;

    public static class JSError extends Exception {
        public JSError(String msg) { super(msg); }
    }

    // ============================ Control-flow signals ============================

    private static class ReturnSignal extends RuntimeException {
        Object value;
        ReturnSignal(Object v) { value = v; }
    }
    private static class BreakSignal extends RuntimeException {}
    private static class ContinueSignal extends RuntimeException {}
    private static class ThrownValue extends RuntimeException {
        Object value;
        ThrownValue(Object v) { value = v; }
    }

    // ============================ Runtime value helpers ============================

    static final class JSArray {
        Vector items = new Vector();
        JSArray() {}
        JSArray(Vector v) { items = v; }
    }

    /**
     * JSObject - a plain key/value object ({ a: 1, b: 2 }) plus enough state to make
     * `new Fn()` and `this` inside constructors work. Keys are kept in insertion
     * order (a Vector alongside the Hashtable) so JSON.stringify() and for-loops
     * over Object.keys()-style code produce stable, JS-like output - Hashtable's
     * own enumeration order is unspecified and CLDC has no LinkedHashMap.
     *
     * `ctor` records which constructor function created this instance (set only
     * by the `new` operator) so `instanceof` can approximate a prototype check
     * without this engine having real prototype chains.
     */
    static final class JSObject {
        Vector keys = new Vector();       // String, insertion order
        Hashtable values = new Hashtable(); // String -> value (NULL_MARK for null)
        JSFunction ctor;                  // set by `new Fn()`, null for object literals

        Object get(String key) {
            if (!values.containsKey(key)) return null;
            Object v = values.get(key);
            return v == NULL_MARK ? null : v;
        }

        boolean hasKey(String key) {
            return values.containsKey(key);
        }

        void set(String key, Object val) {
            if (!values.containsKey(key)) keys.addElement(key);
            values.put(key, val == null ? NULL_MARK : val);
        }

        void remove(String key) {
            if (values.containsKey(key)) {
                values.remove(key);
                for (int i = 0; i < keys.size(); i++) {
                    if (keys.elementAt(i).equals(key)) { keys.removeElementAt(i); break; }
                }
            }
        }
    }

    /**
     * JSDate - minimal Date support: just enough to store a millisecond
     * timestamp and read it back. No calendar math (getFullYear/getMonth/etc.)
     * since CLDC 1.1 has no java.util.Calendar worth relying on consistently
     * across devices - plugins needing wall-clock formatting should keep doing
     * that in Java (see AIManager) rather than in plugin JS.
     */
    static final class JSDate {
        long millis;
        JSDate(long millis) { this.millis = millis; }
    }

    static final class JSFunction {
        String name;
        Vector params;     // Vector<String>
        Vector body;       // Vector<Node> statements
        Environment closure;
        JSFunction(String name, Vector params, Vector body, Environment closure) {
            this.name = name; this.params = params; this.body = body; this.closure = closure;
        }
    }

    static final class JSRegex {
        String pattern;
        String flags;
        JSRegex(String p, String f) { pattern = p; flags = f; }
        boolean isGlobal() { return flags != null && flags.indexOf('g') >= 0; }
        boolean isIgnoreCase() { return flags != null && flags.indexOf('i') >= 0; }
    }

    /**
     * JSImage - a tiny offline pixel canvas a plugin can draw on.
     * Pixels are packed 0xRRGGBB ints. There's no real GUI surface for plugins to
     * paint onto (results are text), so the canvas is rendered down to ASCII art
     * via toAscii() - same idea as Utils.drawAscii(), just generated pixel-by-pixel
     * instead of hand-typed. toStr() falls back to toAscii() automatically so a
     * plugin can just "return img;".
     */
    static final class JSImage {
        static final int MAX_DIM = 96; // keep ASCII output and memory sane on CLDC devices
        int width, height;
        int[] pixels; // packed 0xRRGGBB, row-major
        /** Optional plugin-set text to show alongside the image instead of the
         *  default "[pluginName]" bubble caption - see PluginManager.execute(). */
        String caption;

        JSImage(int w, int h) {
            width = clampDim(w);
            height = clampDim(h);
            pixels = new int[width * height];
            for (int i = 0; i < pixels.length; i++) pixels[i] = 0xFFFFFF; // white background
        }

        private static int clampDim(int d) {
            if (d < 1) return 1;
            if (d > MAX_DIM) return MAX_DIM;
            return d;
        }

        boolean inBounds(int x, int y) {
            return x >= 0 && y >= 0 && x < width && y < height;
        }

        void setPixel(int x, int y, int color) {
            if (inBounds(x, y)) pixels[y * width + x] = color & 0xFFFFFF;
        }

        int getPixel(int x, int y) {
            return inBounds(x, y) ? pixels[y * width + x] : -1;
        }

        void clear(int color) {
            for (int i = 0; i < pixels.length; i++) pixels[i] = color & 0xFFFFFF;
        }

        void fillRect(int rx, int ry, int rw, int rh, int color) {
            for (int y = ry; y < ry + rh; y++) {
                for (int x = rx; x < rx + rw; x++) {
                    setPixel(x, y, color);
                }
            }
        }

        void drawRect(int rx, int ry, int rw, int rh, int color) {
            for (int x = rx; x < rx + rw; x++) {
                setPixel(x, ry, color);
                setPixel(x, ry + rh - 1, color);
            }
            for (int y = ry; y < ry + rh; y++) {
                setPixel(rx, y, color);
                setPixel(rx + rw - 1, y, color);
            }
        }

        void drawLine(int x0, int y0, int x1, int y1, int color) {
            // Bresenham - no floating point, fine for CLDC.
            int dx = Math.abs(x1 - x0), sx = x0 < x1 ? 1 : -1;
            int dy = -Math.abs(y1 - y0), sy = y0 < y1 ? 1 : -1;
            int err = dx + dy;
            int x = x0, y = y0;
            while (true) {
                setPixel(x, y, color);
                if (x == x1 && y == y1) break;
                int e2 = 2 * err;
                if (e2 >= dy) { err += dy; x += sx; }
                if (e2 <= dx) { err += dx; y += sy; }
            }
        }

        void fillCircle(int cx, int cy, int r, int color) {
            for (int y = -r; y <= r; y++) {
                for (int x = -r; x <= r; x++) {
                    if (x * x + y * y <= r * r) setPixel(cx + x, cy + y, color);
                }
            }
        }

        /** Luminance-ramped ASCII art, one row of the canvas per text line. */
        String toAscii() {
            final String ramp = " .:-=+*#%@";
            StringBuffer sb = new StringBuffer();
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int c = pixels[y * width + x];
                    int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                    int luma = (r * 299 + g * 587 + b * 114) / 1000; // 0=black,255=white
                    int idx = (255 - luma) * (ramp.length() - 1) / 255; // dark -> dense glyph
                    sb.append(ramp.charAt(idx));
                }
                if (y < height - 1) sb.append('\n');
            }
            return sb.toString();
        }
    }

    // Marker singleton representing the built-in "Math" object.
    static final Object MATH_OBJ = new Object();

    // Same marker-object pattern as MATH_OBJ, for the newly added globals.
    // JSON_OBJ/DATE_CTOR are looked up via getMember/callMethod (JSON.stringify(),
    // Date.now()); ARRAY_CTOR/OBJECT_CTOR/FUNCTION_CTOR only exist so `x instanceof
    // Array` etc. have something real to compare against - see applyBinOp's
    // "instanceof" case.
    static final Object JSON_OBJ = new Object();
    static final Object DATE_CTOR = new Object();
    static final Object ARRAY_CTOR = new Object();
    static final Object OBJECT_CTOR = new Object();
    static final Object FUNCTION_CTOR = new Object();
    static final Object CONSOLE_OBJ = new Object();

    // CLDC 1.1 java.lang.Math has no random() - only abs/ceil/floor/sqrt/max/min/pow-less.
    private static final Random rng = new Random();

    static final class Environment {
        Hashtable vars;
        Environment parent;
        Environment(Environment parent) {
            this.parent = parent;
            this.vars = new Hashtable();
        }
        Object get(String name) {
            Environment e = this;
            while (e != null) {
                if (e.vars.containsKey(name)) {
                    Object v = e.vars.get(name);
                    return v == NULL_MARK ? null : v;
                }
                e = e.parent;
            }
            return null; // undefined treated as null
        }
        boolean has(String name) {
            Environment e = this;
            while (e != null) {
                if (e.vars.containsKey(name)) return true;
                e = e.parent;
            }
            return false;
        }
        void define(String name, Object val) {
            vars.put(name, val == null ? NULL_MARK : val);
        }
        void assign(String name, Object val) {
            Environment e = this;
            while (e != null) {
                if (e.vars.containsKey(name)) {
                    e.vars.put(name, val == null ? NULL_MARK : val);
                    return;
                }
                e = e.parent;
            }
            // implicit global
            Environment g = this;
            while (g.parent != null) g = g.parent;
            g.vars.put(name, val == null ? NULL_MARK : val);
        }
    }
    // Hashtable cannot store null, so we use a marker object for "null" values.
    private static final Object NULL_MARK = new Object();

    // ============================ Timers & console (per-run state) ============================
    //
    // The plugin runtime is a single synchronous call: PluginManager.execute() calls
    // JSEngine.run() and returns its result directly to chat - there is no persistent
    // event loop a real setTimeout/setInterval could defer into later. So these are
    // implemented as a *deferred queue*: callbacks registered during execute() are run
    // (in ascending delay order, as a best-effort ordering hint rather than real wall-clock
    // timing) right after execute() returns but before run() hands the result back.
    // This is useful for sequencing logic, not for anything that needs to appear in chat
    // after a real delay - see PluginManager.execute() for why.
    private Vector consoleLog;
    private Vector timerQueue;      // Object[]{Integer id, JSFunction cb, Double delay, Boolean repeating}
    private Hashtable clearedTimers;
    private int nextTimerId;
    private static final int MAX_TIMER_FIRINGS = 200; // safety valve against runaway setInterval chains

    /** Lines passed to console.log/print/log during the most recent run(), oldest first. */
    public Vector getConsoleLog() {
        return consoleLog == null ? new Vector() : consoleLog;
    }

    private void drainTimers() {
        int firings = 0;
        while (timerQueue.size() > 0 && firings < MAX_TIMER_FIRINGS) {
            sortTimerQueueByDelay();
            Object[] entry = (Object[]) timerQueue.elementAt(0);
            timerQueue.removeElementAt(0);
            Integer id = (Integer) entry[0];
            if (clearedTimers.containsKey(id)) continue;
            JSFunction cb = (JSFunction) entry[1];
            boolean repeating = ((Boolean) entry[3]).booleanValue();
            try {
                callFunction(cb, new Vector());
            } catch (RuntimeException re) {
                // one bad timer callback shouldn't abort the whole drain
            }
            firings++;
            if (repeating && !clearedTimers.containsKey(id) && firings < MAX_TIMER_FIRINGS) {
                timerQueue.addElement(entry);
            }
        }
    }

    /** Small insertion sort - timer queues stay tiny, so this is plenty fast. */
    private void sortTimerQueueByDelay() {
        int n = timerQueue.size();
        for (int i = 1; i < n; i++) {
            Object[] cur = (Object[]) timerQueue.elementAt(i);
            double curDelay = ((Double) cur[2]).doubleValue();
            int j = i - 1;
            while (j >= 0 && ((Double) ((Object[]) timerQueue.elementAt(j))[2]).doubleValue() > curDelay) {
                timerQueue.setElementAt(timerQueue.elementAt(j), j + 1);
                j--;
            }
            timerQueue.setElementAt(cur, j + 1);
        }
    }

    // ============================ Public entry points ============================

    /** Parses and runs script, then calls its execute(input) function. */
    public Object run(String script, String input) throws JSError {
        Vector program = parse(script);
        Environment global = newGlobalEnv();
        consoleLog = new Vector();
        timerQueue = new Vector();
        clearedTimers = new Hashtable();
        nextTimerId = 1;
        hoist(program, global);
        Object fn = global.get("execute");
        if (!(fn instanceof JSFunction)) {
            throw new JSError("No 'execute(input)' function defined in plugin script");
        }
        Vector args = new Vector();
        args.addElement(input);
        try {
            Object result = callFunction((JSFunction) fn, args);
            drainTimers();
            return result;
        } catch (ThrownValue tv) {
            throw new JSError(errorToStr(tv.value));
        } catch (RuntimeException re) {
            throw new JSError(re.getMessage() == null ? re.toString() : re.getMessage());
        }
    }

    /** Parses script and runs top-level statements only (no execute() call). Used by eval(). */
    private Object evalSnippet(String src, Environment env) {
        Vector program = parse(src);
        Object last = null;
        for (int i = 0; i < program.size(); i++) {
            last = execStatement((Node) program.elementAt(i), env);
        }
        return last;
    }

    private Environment newGlobalEnv() {
        Environment g = new Environment(null);
        g.define("Math", MATH_OBJ);
        g.define("JSON", JSON_OBJ);
        g.define("Date", DATE_CTOR);
        g.define("Array", ARRAY_CTOR);
        g.define("Object", OBJECT_CTOR);
        g.define("Function", FUNCTION_CTOR);
        g.define("console", CONSOLE_OBJ);
        return g;
    }

    // ============================ Lexer ============================

    private static final int T_NUM=1, T_STR=2, T_REGEX=3, T_IDENT=4, T_KEYWORD=5, T_PUNCT=6, T_EOF=7;

    private static final class Token {
        int type; String text; double num; String str; String flags;
        Token(int t, String txt) { type = t; text = txt; }
    }

    private static final String[] KEYWORDS = {
        "var","function","if","else","for","while","return","true","false","null",
        "undefined","new","try","catch","break","continue","typeof","do",
        "switch","case","default","this","instanceof","in","delete","void"
    };

    private boolean isKeyword(String s) {
        for (int i = 0; i < KEYWORDS.length; i++) if (KEYWORDS[i].equals(s)) return true;
        return false;
    }

    private Vector tokenize(String src) {
        Vector tokens = new Vector();
        int i = 0, n = src.length();
        Token prevSignificant = null;
        while (i < n) {
            char c = src.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') { i++; continue; }
            // comments
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) i++;
                i += 2;
                continue;
            }
            // number
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                int start = i;
                while (i < n && isDigit(src.charAt(i))) i++;
                if (i < n && src.charAt(i) == '.') {
                    i++;
                    while (i < n && isDigit(src.charAt(i))) i++;
                }
                String numStr = src.substring(start, i);
                Token t = new Token(T_NUM, numStr);
                try { t.num = Double.parseDouble(numStr); } catch (Exception e) { t.num = 0; }
                tokens.addElement(t);
                prevSignificant = t;
                continue;
            }
            // string
            if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                StringBuffer sb = new StringBuffer();
                while (i < n && src.charAt(i) != quote) {
                    char cc = src.charAt(i);
                    if (cc == '\\' && i + 1 < n) {
                        char esc = src.charAt(i + 1);
                        if (esc == 'n') sb.append('\n');
                        else if (esc == 't') sb.append('\t');
                        else if (esc == 'r') sb.append('\r');
                        else if (esc == '\\') sb.append('\\');
                        else if (esc == '\'') sb.append('\'');
                        else if (esc == '"') sb.append('"');
                        else sb.append(esc);
                        i += 2;
                    } else {
                        sb.append(cc);
                        i++;
                    }
                }
                i++; // closing quote
                Token t = new Token(T_STR, sb.toString());
                t.str = sb.toString();
                tokens.addElement(t);
                prevSignificant = t;
                continue;
            }
            // regex literal (heuristic: '/' starts a regex unless previous token looks like
            // the end of an expression, in which case '/' is division)
            if (c == '/' && !looksLikeDivisionContext(prevSignificant)) {
                int start = i;
                i++;
                StringBuffer pat = new StringBuffer();
                while (i < n && src.charAt(i) != '/') {
                    if (src.charAt(i) == '\\' && i + 1 < n) {
                        pat.append(src.charAt(i)).append(src.charAt(i + 1));
                        i += 2;
                    } else {
                        pat.append(src.charAt(i));
                        i++;
                    }
                }
                i++; // closing slash
                StringBuffer flags = new StringBuffer();
                while (i < n && isLetter(src.charAt(i))) { flags.append(src.charAt(i)); i++; }
                Token t = new Token(T_REGEX, pat.toString());
                t.str = pat.toString();
                t.flags = flags.toString();
                tokens.addElement(t);
                prevSignificant = t;
                continue;
            }
            // identifier / keyword
            if (isLetter(c) || c == '_' || c == '$') {
                int start = i;
                while (i < n && (isLetter(src.charAt(i)) || isDigit(src.charAt(i)) || src.charAt(i) == '_' || src.charAt(i) == '$')) i++;
                String word = src.substring(start, i);
                Token t = new Token(isKeyword(word) ? T_KEYWORD : T_IDENT, word);
                tokens.addElement(t);
                prevSignificant = t;
                continue;
            }
            // punctuators (longest match first)
            String three = i + 3 <= n ? src.substring(i, i + 3) : "";
            String two = i + 2 <= n ? src.substring(i, i + 2) : "";
            if (three.equals("===") || three.equals("!==")) {
                Token t = new Token(T_PUNCT, three); tokens.addElement(t); prevSignificant = t; i += 3; continue;
            }
            if (two.equals("==") || two.equals("!=") || two.equals("<=") || two.equals(">=") ||
                two.equals("&&") || two.equals("||") || two.equals("++") || two.equals("--") ||
                two.equals("+=") || two.equals("-=") || two.equals("*=") || two.equals("/=") ||
                two.equals("%=") || two.equals("<<") || two.equals(">>")) {
                Token t = new Token(T_PUNCT, two); tokens.addElement(t); prevSignificant = t; i += 2; continue;
            }
            Token t = new Token(T_PUNCT, String.valueOf(c));
            tokens.addElement(t);
            prevSignificant = t;
            i++;
        }
        tokens.addElement(new Token(T_EOF, ""));
        return tokens;
    }

    private boolean looksLikeDivisionContext(Token prev) {
        if (prev == null) return false;
        if (prev.type == T_NUM || prev.type == T_STR || prev.type == T_IDENT) return true;
        if (prev.type == T_PUNCT && (prev.text.equals(")") || prev.text.equals("]"))) return true;
        if (prev.type == T_KEYWORD && (prev.text.equals("true") || prev.text.equals("false") || prev.text.equals("null"))) return true;
        return false;
    }

    private boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    private boolean isLetter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }

    // ============================ AST Node ============================

    private static final class Node {
        static final int NUM=1, STR=2, BOOL=3, NUL=4, REGEX=5, ARRAYLIT=6, IDENT=7,
            ASSIGN=8, BINOP=9, LOGICAL=10, UNARY=11, UPDATE=12, TERNARY=13, CALL=14,
            MEMBER=15, FUNCEXPR=16, VARDECLLIST=17, FUNCDECL=18, IF=19, FOR=20,
            WHILE=21, RETURN=22, BREAK=23, CONTINUE=24, BLOCK=25, EXPRSTMT=26, TRY=27,
            OBJLIT=28, THIS=29, NEW=30, DOWHILE=31, SWITCH=32;
        int type;
        Object a, b, c, d;
        Node(int type) { this.type = type; }
    }

    // ============================ Parser ============================

    private Vector toks;
    private int pos;

    private Vector parse(String src) {
        toks = tokenize(src);
        pos = 0;
        Vector program = new Vector();
        while (!check(T_EOF, null)) {
            program.addElement(parseStatement());
        }
        return program;
    }

    private Token peek() { return (Token) toks.elementAt(pos); }
    private Token peekAt(int off) {
        int p = pos + off;
        if (p >= toks.size()) p = toks.size() - 1;
        return (Token) toks.elementAt(p);
    }
    private Token advance() { Token t = peek(); if (t.type != T_EOF) pos++; return t; }
    private boolean check(int type, String text) {
        Token t = peek();
        if (t.type != type) return false;
        if (text != null && !t.text.equals(text)) return false;
        return true;
    }
    private boolean match(int type, String text) {
        if (check(type, text)) { advance(); return true; }
        return false;
    }
    private Token expect(int type, String text) {
        if (check(type, text)) return advance();
        Token t = peek();
        throw new RuntimeException("Parse error: expected '" + text + "' but got '" + t.text + "'");
    }

    private Vector parseBlock() {
        expect(T_PUNCT, "{");
        Vector stmts = new Vector();
        while (!check(T_PUNCT, "}") && !check(T_EOF, null)) {
            stmts.addElement(parseStatement());
        }
        expect(T_PUNCT, "}");
        return stmts;
    }

    private Node parseStatement() {
        if (check(T_PUNCT, "{")) {
            Node n = new Node(Node.BLOCK);
            n.a = parseBlock();
            return n;
        }
        if (check(T_KEYWORD, "var")) return parseVarDecl();
        if (check(T_KEYWORD, "function")) return parseFunctionDecl();
        if (check(T_KEYWORD, "if")) return parseIf();
        if (check(T_KEYWORD, "for")) return parseFor();
        if (check(T_KEYWORD, "while")) return parseWhile();
        if (check(T_KEYWORD, "do")) return parseDoWhile();
        if (check(T_KEYWORD, "switch")) return parseSwitch();
        if (check(T_KEYWORD, "return")) {
            advance();
            Node n = new Node(Node.RETURN);
            if (!check(T_PUNCT, ";") && !check(T_PUNCT, "}") && !check(T_EOF, null)) {
                n.a = parseExpression();
            }
            match(T_PUNCT, ";");
            return n;
        }
        if (check(T_KEYWORD, "break")) { advance(); match(T_PUNCT, ";"); return new Node(Node.BREAK); }
        if (check(T_KEYWORD, "continue")) { advance(); match(T_PUNCT, ";"); return new Node(Node.CONTINUE); }
        if (check(T_KEYWORD, "try")) return parseTry();
        // expression statement
        Node expr = parseExpression();
        match(T_PUNCT, ";");
        Node n = new Node(Node.EXPRSTMT);
        n.a = expr;
        return n;
    }

    private Node parseVarDecl() {
        advance(); // 'var'
        Vector decls = new Vector();
        while (true) {
            String name = expect(T_IDENT, null).text;
            Node init = null;
            if (match(T_PUNCT, "=")) {
                init = parseAssignExpr();
            }
            decls.addElement(new Object[]{ name, init });
            if (!match(T_PUNCT, ",")) break;
        }
        match(T_PUNCT, ";");
        Node n = new Node(Node.VARDECLLIST);
        n.a = decls;
        return n;
    }

    private Node parseFunctionDecl() {
        advance(); // 'function'
        String name = expect(T_IDENT, null).text;
        Vector params = parseParamList();
        Vector body = parseBlock();
        Node n = new Node(Node.FUNCDECL);
        n.a = name; n.b = params; n.c = body;
        return n;
    }

    private Vector parseParamList() {
        expect(T_PUNCT, "(");
        Vector params = new Vector();
        while (!check(T_PUNCT, ")")) {
            params.addElement(expect(T_IDENT, null).text);
            if (!match(T_PUNCT, ",")) break;
        }
        expect(T_PUNCT, ")");
        return params;
    }

    private Node parseIf() {
        advance(); // 'if'
        expect(T_PUNCT, "(");
        Node cond = parseExpression();
        expect(T_PUNCT, ")");
        Vector thenBlock = parseStatementAsBlock();
        Vector elseBlock = null;
        if (match(T_KEYWORD, "else")) {
            if (check(T_KEYWORD, "if")) {
                Vector wrap = new Vector();
                wrap.addElement(parseIf());
                elseBlock = wrap;
            } else {
                elseBlock = parseStatementAsBlock();
            }
        }
        Node n = new Node(Node.IF);
        n.a = cond; n.b = thenBlock; n.c = elseBlock;
        return n;
    }

    private Vector parseStatementAsBlock() {
        if (check(T_PUNCT, "{")) return parseBlock();
        Vector v = new Vector();
        v.addElement(parseStatement());
        return v;
    }

    private Node parseFor() {
        advance(); // 'for'
        expect(T_PUNCT, "(");
        Node init = null;
        if (!check(T_PUNCT, ";")) {
            if (check(T_KEYWORD, "var")) {
                init = parseVarDeclNoSemi();
            } else {
                Node e = parseExpression();
                Node es = new Node(Node.EXPRSTMT); es.a = e;
                init = es;
            }
        }
        expect(T_PUNCT, ";");
        Node cond = null;
        if (!check(T_PUNCT, ";")) cond = parseExpression();
        expect(T_PUNCT, ";");
        Node update = null;
        if (!check(T_PUNCT, ")")) update = parseExpression();
        expect(T_PUNCT, ")");
        Vector body = parseStatementAsBlock();
        Node n = new Node(Node.FOR);
        n.a = init; n.b = cond; n.c = update; n.d = body;
        return n;
    }

    private Node parseVarDeclNoSemi() {
        advance(); // 'var'
        Vector decls = new Vector();
        while (true) {
            String name = expect(T_IDENT, null).text;
            Node init = null;
            if (match(T_PUNCT, "=")) init = parseAssignExpr();
            decls.addElement(new Object[]{ name, init });
            if (!match(T_PUNCT, ",")) break;
        }
        Node n = new Node(Node.VARDECLLIST);
        n.a = decls;
        return n;
    }

    private Node parseWhile() {
        advance(); // 'while'
        expect(T_PUNCT, "(");
        Node cond = parseExpression();
        expect(T_PUNCT, ")");
        Vector body = parseStatementAsBlock();
        Node n = new Node(Node.WHILE);
        n.a = cond; n.b = body;
        return n;
    }

    private Node parseDoWhile() {
        advance(); // 'do'
        Vector body = parseStatementAsBlock();
        if (!match(T_KEYWORD, "while")) {
            throw new RuntimeException("Parse error: expected 'while' after do-block");
        }
        expect(T_PUNCT, "(");
        Node cond = parseExpression();
        expect(T_PUNCT, ")");
        match(T_PUNCT, ";");
        Node n = new Node(Node.DOWHILE);
        n.a = cond; n.b = body;
        return n;
    }

    /** switch/case/default. n.a = discriminant Node, n.b = Vector<Object[]{caseExprNode-or-null, Vector<Node> body}>. */
    private Node parseSwitch() {
        advance(); // 'switch'
        expect(T_PUNCT, "(");
        Node disc = parseExpression();
        expect(T_PUNCT, ")");
        expect(T_PUNCT, "{");
        Vector cases = new Vector();
        while (!check(T_PUNCT, "}") && !check(T_EOF, null)) {
            Node caseExpr = null;
            if (match(T_KEYWORD, "case")) {
                caseExpr = parseExpression();
                expect(T_PUNCT, ":");
            } else if (match(T_KEYWORD, "default")) {
                expect(T_PUNCT, ":");
            } else {
                throw new RuntimeException("Parse error: expected 'case' or 'default' in switch body");
            }
            Vector body = new Vector();
            while (!check(T_KEYWORD, "case") && !check(T_KEYWORD, "default") && !check(T_PUNCT, "}") && !check(T_EOF, null)) {
                body.addElement(parseStatement());
            }
            cases.addElement(new Object[]{ caseExpr, body });
        }
        expect(T_PUNCT, "}");
        Node n = new Node(Node.SWITCH);
        n.a = disc; n.b = cases;
        return n;
    }

    private Node parseTry() {
        advance(); // 'try'
        Vector tryBlock = parseBlock();
        String catchParam = null;
        Vector catchBlock = null;
        if (match(T_KEYWORD, "catch")) {
            if (match(T_PUNCT, "(")) {
                catchParam = expect(T_IDENT, null).text;
                expect(T_PUNCT, ")");
            }
            catchBlock = parseBlock();
        }
        Node n = new Node(Node.TRY);
        n.a = tryBlock; n.b = catchParam; n.c = catchBlock;
        return n;
    }

    // ---- expressions (precedence climbing) ----

    private Node parseExpression() {
        Node n = parseAssignExpr();
        while (match(T_PUNCT, ",")) {
            n = parseAssignExpr(); // comma operator: keep last
        }
        return n;
    }

    private Node parseAssignExpr() {
        Node left = parseTernary();
        if (check(T_PUNCT, "=") || check(T_PUNCT, "+=") || check(T_PUNCT, "-=") ||
            check(T_PUNCT, "*=") || check(T_PUNCT, "/=") || check(T_PUNCT, "%=")) {
            String op = advance().text;
            Node right = parseAssignExpr();
            Node n = new Node(Node.ASSIGN);
            n.a = left; n.b = op; n.c = right;
            return n;
        }
        return left;
    }

    private Node parseTernary() {
        Node cond = parseLogicalOr();
        if (match(T_PUNCT, "?")) {
            Node cons = parseAssignExpr();
            expect(T_PUNCT, ":");
            Node alt = parseAssignExpr();
            Node n = new Node(Node.TERNARY);
            n.a = cond; n.b = cons; n.c = alt;
            return n;
        }
        return cond;
    }

    private Node parseLogicalOr() {
        Node left = parseLogicalAnd();
        while (check(T_PUNCT, "||")) {
            advance();
            Node right = parseLogicalAnd();
            Node n = new Node(Node.LOGICAL); n.a = "||"; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseLogicalAnd() {
        Node left = parseBitwiseOr();
        while (check(T_PUNCT, "&&")) {
            advance();
            Node right = parseBitwiseOr();
            Node n = new Node(Node.LOGICAL); n.a = "&&"; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseBitwiseOr() {
        Node left = parseBitwiseXor();
        while (check(T_PUNCT, "|")) {
            advance();
            Node right = parseBitwiseXor();
            Node n = new Node(Node.BINOP); n.a = "|"; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseBitwiseXor() {
        Node left = parseBitwiseAnd();
        while (check(T_PUNCT, "^")) {
            advance();
            Node right = parseBitwiseAnd();
            Node n = new Node(Node.BINOP); n.a = "^"; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseBitwiseAnd() {
        Node left = parseEquality();
        while (check(T_PUNCT, "&")) {
            advance();
            Node right = parseEquality();
            Node n = new Node(Node.BINOP); n.a = "&"; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseEquality() {
        Node left = parseRelational();
        while (check(T_PUNCT, "==") || check(T_PUNCT, "!=") || check(T_PUNCT, "===") || check(T_PUNCT, "!==")) {
            String op = advance().text;
            Node right = parseRelational();
            Node n = new Node(Node.BINOP); n.a = op; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseRelational() {
        Node left = parseShift();
        while (check(T_PUNCT, "<") || check(T_PUNCT, ">") || check(T_PUNCT, "<=") || check(T_PUNCT, ">=")
                || check(T_KEYWORD, "instanceof") || check(T_KEYWORD, "in")) {
            String op = advance().text;
            Node right = parseShift();
            Node n = new Node(Node.BINOP); n.a = op; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseShift() {
        Node left = parseAdditive();
        while (check(T_PUNCT, "<<") || check(T_PUNCT, ">>")) {
            String op = advance().text;
            Node right = parseAdditive();
            Node n = new Node(Node.BINOP); n.a = op; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseAdditive() {
        Node left = parseMultiplicative();
        while (check(T_PUNCT, "+") || check(T_PUNCT, "-")) {
            String op = advance().text;
            Node right = parseMultiplicative();
            Node n = new Node(Node.BINOP); n.a = op; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseMultiplicative() {
        Node left = parseUnary();
        while (check(T_PUNCT, "*") || check(T_PUNCT, "/") || check(T_PUNCT, "%")) {
            String op = advance().text;
            Node right = parseUnary();
            Node n = new Node(Node.BINOP); n.a = op; n.b = left; n.c = right;
            left = n;
        }
        return left;
    }

    private Node parseUnary() {
        if (check(T_PUNCT, "!") || check(T_PUNCT, "-") || check(T_PUNCT, "+") || check(T_PUNCT, "~")) {
            String op = advance().text;
            Node operand = parseUnary();
            Node n = new Node(Node.UNARY); n.a = op; n.b = operand;
            return n;
        }
        if (check(T_KEYWORD, "typeof")) {
            advance();
            Node operand = parseUnary();
            Node n = new Node(Node.UNARY); n.a = "typeof"; n.b = operand;
            return n;
        }
        if (check(T_KEYWORD, "delete")) {
            advance();
            Node operand = parseUnary();
            Node n = new Node(Node.UNARY); n.a = "delete"; n.b = operand;
            return n;
        }
        if (check(T_KEYWORD, "void")) {
            advance();
            Node operand = parseUnary();
            Node n = new Node(Node.UNARY); n.a = "void"; n.b = operand;
            return n;
        }
        if (check(T_PUNCT, "++") || check(T_PUNCT, "--")) {
            String op = advance().text;
            Node operand = parseUnary();
            Node n = new Node(Node.UPDATE); n.a = op; n.b = operand; n.c = Boolean.TRUE;
            return n;
        }
        return parsePostfix();
    }

    private Node parsePostfix() {
        Node n = parseCallMember();
        if (check(T_PUNCT, "++") || check(T_PUNCT, "--")) {
            String op = advance().text;
            Node u = new Node(Node.UPDATE); u.a = op; u.b = n; u.c = Boolean.FALSE;
            return u;
        }
        return n;
    }

    /** `new Callee(args)` - Callee may be a dotted identifier chain (new a.b.c(...)). */
    private Node parseNewExpr() {
        advance(); // 'new'
        Node callee;
        if (check(T_IDENT, null)) {
            callee = new Node(Node.IDENT);
            callee.a = advance().text;
        } else {
            callee = parsePrimary();
        }
        while (match(T_PUNCT, ".")) {
            String prop = expect(T_IDENT, null).text;
            Node m = new Node(Node.MEMBER);
            m.a = callee; m.b = prop; m.d = Boolean.FALSE;
            callee = m;
        }
        Vector args = check(T_PUNCT, "(") ? parseArgs() : new Vector();
        Node n = new Node(Node.NEW);
        n.a = callee; n.b = args;
        return n;
    }

    private Node parseCallMember() {
        Node n = check(T_KEYWORD, "new") ? parseNewExpr() : parsePrimary();
        while (true) {
            if (match(T_PUNCT, ".")) {
                String prop = expect(T_IDENT, null).text;
                Node m = new Node(Node.MEMBER);
                m.a = n; m.b = prop; m.d = Boolean.FALSE;
                n = m;
            } else if (match(T_PUNCT, "[")) {
                Node idx = parseExpression();
                expect(T_PUNCT, "]");
                Node m = new Node(Node.MEMBER);
                m.a = n; m.c = idx; m.d = Boolean.TRUE;
                n = m;
            } else if (check(T_PUNCT, "(")) {
                Vector args = parseArgs();
                Node call = new Node(Node.CALL);
                call.a = n; call.b = args;
                n = call;
            } else {
                break;
            }
        }
        return n;
    }

    private Vector parseArgs() {
        expect(T_PUNCT, "(");
        Vector args = new Vector();
        while (!check(T_PUNCT, ")")) {
            args.addElement(parseAssignExpr());
            if (!match(T_PUNCT, ",")) break;
        }
        expect(T_PUNCT, ")");
        return args;
    }

    private Node parsePrimary() {
        Token t = peek();
        if (t.type == T_NUM) {
            advance();
            Node n = new Node(Node.NUM); n.a = new Double(t.num);
            return n;
        }
        if (t.type == T_STR) {
            advance();
            Node n = new Node(Node.STR); n.a = t.str;
            return n;
        }
        if (t.type == T_REGEX) {
            advance();
            Node n = new Node(Node.REGEX); n.a = t.str; n.b = t.flags;
            return n;
        }
        if (check(T_KEYWORD, "true")) { advance(); Node n = new Node(Node.BOOL); n.a = Boolean.TRUE; return n; }
        if (check(T_KEYWORD, "false")) { advance(); Node n = new Node(Node.BOOL); n.a = Boolean.FALSE; return n; }
        if (check(T_KEYWORD, "null") || check(T_KEYWORD, "undefined")) { advance(); return new Node(Node.NUL); }
        if (check(T_KEYWORD, "this")) { advance(); return new Node(Node.THIS); }
        if (check(T_PUNCT, "{")) return parseObjectLiteral();
        if (check(T_KEYWORD, "function")) {
            advance();
            String name = null;
            if (check(T_IDENT, null)) name = advance().text;
            Vector params = parseParamList();
            Vector body = parseBlock();
            Node n = new Node(Node.FUNCEXPR);
            n.a = name; n.b = params; n.c = body;
            return n;
        }
        if (t.type == T_IDENT) {
            advance();
            Node n = new Node(Node.IDENT); n.a = t.text;
            return n;
        }
        if (match(T_PUNCT, "(")) {
            Node n = parseExpression();
            expect(T_PUNCT, ")");
            return n;
        }
        if (match(T_PUNCT, "[")) {
            Vector elems = new Vector();
            while (!check(T_PUNCT, "]")) {
                elems.addElement(parseAssignExpr());
                if (!match(T_PUNCT, ",")) break;
            }
            expect(T_PUNCT, "]");
            Node n = new Node(Node.ARRAYLIT); n.a = elems;
            return n;
        }
        throw new RuntimeException("Parse error: unexpected token '" + t.text + "'");
    }

    /** Object literal { key: value, ... }. n.a = Vector<Object[]{String key, Node valueExpr}>. */
    private Node parseObjectLiteral() {
        expect(T_PUNCT, "{");
        Vector pairs = new Vector();
        while (!check(T_PUNCT, "}") && !check(T_EOF, null)) {
            String key;
            Token kt = peek();
            if (kt.type == T_STR) { advance(); key = kt.str; }
            else if (kt.type == T_NUM) { advance(); key = numToStr(kt.num); }
            else if (kt.type == T_IDENT || kt.type == T_KEYWORD) { key = advance().text; }
            else { throw new RuntimeException("Parse error: invalid object key '" + kt.text + "'"); }
            expect(T_PUNCT, ":");
            Node val = parseAssignExpr();
            pairs.addElement(new Object[]{ key, val });
            if (!match(T_PUNCT, ",")) break;
        }
        expect(T_PUNCT, "}");
        Node n = new Node(Node.OBJLIT);
        n.a = pairs;
        return n;
    }

    // ============================ Interpreter ============================

    private void hoist(Vector program, Environment env) {
        // First pass: register function declarations so they can be called before their
        // textual position (and so top-level helper functions are visible to execute()).
        for (int i = 0; i < program.size(); i++) {
            Node n = (Node) program.elementAt(i);
            if (n.type == Node.FUNCDECL) {
                env.define((String) n.a, new JSFunction((String) n.a, (Vector) n.b, (Vector) n.c, env));
            }
        }
        for (int i = 0; i < program.size(); i++) {
            Node n = (Node) program.elementAt(i);
            if (n.type != Node.FUNCDECL) {
                execStatement(n, env);
            }
        }
    }

    private void execBlock(Vector stmts, Environment env) {
        for (int i = 0; i < stmts.size(); i++) {
            execStatement((Node) stmts.elementAt(i), env);
        }
    }

    private Object execStatement(Node n, Environment env) {
        switch (n.type) {
            case Node.BLOCK:
                execBlock((Vector) n.a, new Environment(env));
                return null;
            case Node.VARDECLLIST: {
                Vector decls = (Vector) n.a;
                for (int i = 0; i < decls.size(); i++) {
                    Object[] pair = (Object[]) decls.elementAt(i);
                    String name = (String) pair[0];
                    Node init = (Node) pair[1];
                    Object val = init != null ? evalExpr(init, env) : null;
                    env.define(name, val);
                }
                return null;
            }
            case Node.FUNCDECL:
                env.define((String) n.a, new JSFunction((String) n.a, (Vector) n.b, (Vector) n.c, env));
                return null;
            case Node.IF: {
                boolean c = toBool(evalExpr((Node) n.a, env));
                if (c) {
                    execBlock((Vector) n.b, new Environment(env));
                } else if (n.c != null) {
                    execBlock((Vector) n.c, new Environment(env));
                }
                return null;
            }
            case Node.FOR: {
                Environment loopEnv = new Environment(env);
                if (n.a != null) execStatement((Node) n.a, loopEnv);
                while (n.b == null || toBool(evalExpr((Node) n.b, loopEnv))) {
                    try {
                        execBlock((Vector) n.d, new Environment(loopEnv));
                    } catch (BreakSignal bs) {
                        break;
                    } catch (ContinueSignal cs) {
                        // fall through to update
                    }
                    if (n.c != null) evalExpr((Node) n.c, loopEnv);
                }
                return null;
            }
            case Node.WHILE: {
                while (toBool(evalExpr((Node) n.a, env))) {
                    try {
                        execBlock((Vector) n.b, new Environment(env));
                    } catch (BreakSignal bs) {
                        break;
                    } catch (ContinueSignal cs) {
                        // continue
                    }
                }
                return null;
            }
            case Node.DOWHILE: {
                do {
                    try {
                        execBlock((Vector) n.b, new Environment(env));
                    } catch (BreakSignal bs) {
                        break;
                    } catch (ContinueSignal cs) {
                        // fall through to condition re-check
                    }
                } while (toBool(evalExpr((Node) n.a, env)));
                return null;
            }
            case Node.SWITCH: {
                Object discVal = evalExpr((Node) n.a, env);
                Vector cases = (Vector) n.b;
                Environment switchEnv = new Environment(env);
                int matchIdx = -1;
                for (int i = 0; i < cases.size(); i++) {
                    Object[] c = (Object[]) cases.elementAt(i);
                    Node caseExpr = (Node) c[0];
                    if (caseExpr != null && strictEquals(discVal, evalExpr(caseExpr, switchEnv))) {
                        matchIdx = i;
                        break;
                    }
                }
                if (matchIdx == -1) {
                    for (int i = 0; i < cases.size(); i++) {
                        Object[] c = (Object[]) cases.elementAt(i);
                        if (c[0] == null) { matchIdx = i; break; }
                    }
                }
                if (matchIdx >= 0) {
                    try {
                        for (int i = matchIdx; i < cases.size(); i++) {
                            Object[] c = (Object[]) cases.elementAt(i);
                            execBlock((Vector) c[1], switchEnv);
                        }
                    } catch (BreakSignal bs) {
                        // fall out of switch
                    }
                }
                return null;
            }
            case Node.RETURN: {
                Object v = n.a != null ? evalExpr((Node) n.a, env) : null;
                throw new ReturnSignal(v);
            }
            case Node.BREAK:
                throw new BreakSignal();
            case Node.CONTINUE:
                throw new ContinueSignal();
            case Node.TRY: {
                try {
                    execBlock((Vector) n.a, new Environment(env));
                } catch (ReturnSignal rs) {
                    throw rs;
                } catch (BreakSignal bs) {
                    throw bs;
                } catch (ContinueSignal cs) {
                    throw cs;
                } catch (RuntimeException re) {
                    if (n.c != null) {
                        Environment catchEnv = new Environment(env);
                        Object errVal = (re instanceof ThrownValue) ? ((ThrownValue) re).value
                                       : (re.getMessage() != null ? re.getMessage() : re.toString());
                        if (n.b != null) catchEnv.define((String) n.b, errVal);
                        execBlock((Vector) n.c, catchEnv);
                    }
                }
                return null;
            }
            case Node.EXPRSTMT:
                return evalExpr((Node) n.a, env);
            default:
                return evalExpr(n, env);
        }
    }

    private Object callFunction(JSFunction fn, Vector argVals) {
        return callFunctionWithThis(fn, argVals, null);
    }

    /** Same as callFunction but binds `this` inside the call frame (used for obj.method() and `new`). */
    private Object callFunctionWithThis(JSFunction fn, Vector argVals, Object thisVal) {
        Environment callEnv = new Environment(fn.closure);
        callEnv.define("this", thisVal);
        for (int i = 0; i < fn.params.size(); i++) {
            String pname = (String) fn.params.elementAt(i);
            Object val = i < argVals.size() ? argVals.elementAt(i) : null;
            callEnv.define(pname, val);
        }
        // hoist nested function declarations within the function body
        for (int i = 0; i < fn.body.size(); i++) {
            Node st = (Node) fn.body.elementAt(i);
            if (st.type == Node.FUNCDECL) {
                callEnv.define((String) st.a, new JSFunction((String) st.a, (Vector) st.b, (Vector) st.c, callEnv));
            }
        }
        try {
            for (int i = 0; i < fn.body.size(); i++) {
                Node st = (Node) fn.body.elementAt(i);
                if (st.type != Node.FUNCDECL) execStatement(st, callEnv);
            }
        } catch (ReturnSignal rs) {
            return rs.value;
        }
        return null;
    }

    /**
     * `new Callee(args)`. Handles the built-in constructor markers (Array, Object,
     * Date, Error/TypeError/...) plus user-defined `function Foo(){ this.x = 1 }`
     * constructors. Per JS semantics: if the constructor body explicitly returns an
     * object/array, that value is used instead of the freshly created `this`.
     */
    private Object evalNew(Node calleeNode, Vector argVals, Environment env) {
        if (calleeNode.type == Node.IDENT) {
            String name = (String) calleeNode.a;
            if (name.equals("Array")) {
                JSArray arr = new JSArray();
                if (argVals.size() == 1 && argVals.elementAt(0) instanceof Double) {
                    int len = (int) toNumber(argVals.elementAt(0));
                    for (int i = 0; i < len; i++) arr.items.addElement(null);
                } else {
                    for (int i = 0; i < argVals.size(); i++) arr.items.addElement(argVals.elementAt(i));
                }
                return arr;
            }
            if (name.equals("Object")) return new JSObject();
            if (name.equals("Date")) {
                if (argVals.size() > 0) return new JSDate((long) toNumber(argVals.elementAt(0)));
                return new JSDate(System.currentTimeMillis());
            }
            if (name.equals("Error") || name.equals("TypeError") || name.equals("RangeError") || name.equals("SyntaxError")) {
                JSObject err = new JSObject();
                err.set("name", name);
                err.set("message", argVals.size() > 0 ? toStr(argVals.elementAt(0)) : "");
                return err;
            }
        }
        Object fnVal = evalExpr(calleeNode, env);
        if (!(fnVal instanceof JSFunction)) {
            throw new RuntimeException("Not a constructor");
        }
        JSFunction fn = (JSFunction) fnVal;
        JSObject instance = new JSObject();
        instance.ctor = fn;
        Object ret = callFunctionWithThis(fn, argVals, instance);
        if (ret instanceof JSObject || ret instanceof JSArray) return ret;
        return instance;
    }

    private Object evalExpr(Node n, Environment env) {
        switch (n.type) {
            case Node.NUM: return n.a;
            case Node.STR: return n.a;
            case Node.BOOL: return n.a;
            case Node.NUL: return null;
            case Node.REGEX: return new JSRegex((String) n.a, (String) n.b);
            case Node.IDENT: return env.get((String) n.a);
            case Node.ARRAYLIT: {
                Vector elems = (Vector) n.a;
                JSArray arr = new JSArray();
                for (int i = 0; i < elems.size(); i++) {
                    arr.items.addElement(evalExpr((Node) elems.elementAt(i), env));
                }
                return arr;
            }
            case Node.FUNCEXPR:
                return new JSFunction((String) n.a, (Vector) n.b, (Vector) n.c, env);
            case Node.OBJLIT: {
                Vector pairs = (Vector) n.a;
                JSObject obj = new JSObject();
                for (int i = 0; i < pairs.size(); i++) {
                    Object[] pair = (Object[]) pairs.elementAt(i);
                    obj.set((String) pair[0], evalExpr((Node) pair[1], env));
                }
                return obj;
            }
            case Node.THIS:
                return env.get("this");
            case Node.NEW: {
                Node calleeNode = (Node) n.a;
                Vector argNodes = (Vector) n.b;
                Vector argVals = new Vector();
                for (int i = 0; i < argNodes.size(); i++) {
                    argVals.addElement(evalExpr((Node) argNodes.elementAt(i), env));
                }
                return evalNew(calleeNode, argVals, env);
            }
            case Node.ASSIGN: {
                Node target = (Node) n.a;
                String op = (String) n.b;
                Object rhs = evalExpr((Node) n.c, env);
                Object newVal = rhs;
                if (!op.equals("=")) {
                    Object cur = evalExpr(target, env);
                    char baseOp = op.charAt(0);
                    newVal = applyArith(baseOp, cur, rhs);
                }
                assignTo(target, newVal, env);
                return newVal;
            }
            case Node.LOGICAL: {
                String op = (String) n.a;
                Object left = evalExpr((Node) n.b, env);
                if (op.equals("&&")) {
                    if (!toBool(left)) return left;
                    return evalExpr((Node) n.c, env);
                } else { // ||
                    if (toBool(left)) return left;
                    return evalExpr((Node) n.c, env);
                }
            }
            case Node.TERNARY: {
                boolean c = toBool(evalExpr((Node) n.a, env));
                return c ? evalExpr((Node) n.b, env) : evalExpr((Node) n.c, env);
            }
            case Node.UNARY: {
                String op = (String) n.a;
                if (op.equals("typeof")) {
                    Object v = evalExpr((Node) n.b, env);
                    return jsTypeOf(v);
                }
                if (op.equals("void")) {
                    evalExpr((Node) n.b, env);
                    return null;
                }
                if (op.equals("delete")) {
                    Node operand = (Node) n.b;
                    if (operand.type == Node.MEMBER) {
                        Object obj = evalExpr((Node) operand.a, env);
                        boolean computed = ((Boolean) operand.d).booleanValue();
                        String prop = computed ? toStr(evalExpr((Node) operand.c, env)) : (String) operand.b;
                        if (obj instanceof JSObject) {
                            ((JSObject) obj).remove(prop);
                        } else if (obj instanceof JSArray) {
                            try {
                                int idx = Integer.parseInt(prop);
                                JSArray arr = (JSArray) obj;
                                if (idx >= 0 && idx < arr.items.size()) arr.items.setElementAt(null, idx);
                            } catch (NumberFormatException e) {
                                // non-numeric property on an array - nothing to delete
                            }
                        }
                    }
                    return Boolean.TRUE;
                }
                Object v = evalExpr((Node) n.b, env);
                if (op.equals("!")) return toBool(v) ? Boolean.FALSE : Boolean.TRUE;
                if (op.equals("-")) return new Double(-toNumber(v));
                if (op.equals("+")) return new Double(toNumber(v));
                if (op.equals("~")) return new Double((double) (~toInt32(v)));
                return v;
            }
            case Node.UPDATE: {
                String op = (String) n.a;
                Node operand = (Node) n.b;
                boolean prefix = ((Boolean) n.c).booleanValue();
                double oldVal = toNumber(evalExpr(operand, env));
                double newVal = op.equals("++") ? oldVal + 1 : oldVal - 1;
                assignTo(operand, new Double(newVal), env);
                return new Double(prefix ? newVal : oldVal);
            }
            case Node.BINOP: {
                String op = (String) n.a;
                Object left = evalExpr((Node) n.b, env);
                Object right = evalExpr((Node) n.c, env);
                return applyBinOp(op, left, right);
            }
            case Node.MEMBER: {
                Object obj = evalExpr((Node) n.a, env);
                boolean computed = ((Boolean) n.d).booleanValue();
                String prop = computed ? toStr(evalExpr((Node) n.c, env)) : (String) n.b;
                return getMember(obj, prop);
            }
            case Node.CALL: {
                Node calleeNode = (Node) n.a;
                Vector argNodes = (Vector) n.b;
                Vector argVals = new Vector();
                for (int i = 0; i < argNodes.size(); i++) {
                    argVals.addElement(evalExpr((Node) argNodes.elementAt(i), env));
                }
                if (calleeNode.type == Node.MEMBER) {
                    Node objNode = (Node) calleeNode.a;
                    Object obj = evalExpr(objNode, env);
                    boolean computed = ((Boolean) calleeNode.d).booleanValue();
                    String methodName = computed ? toStr(evalExpr((Node) calleeNode.c, env)) : (String) calleeNode.b;
                    if (obj instanceof JSObject) {
                        Object member = ((JSObject) obj).get(methodName);
                        if (member instanceof JSFunction) {
                            return callFunctionWithThis((JSFunction) member, argVals, obj);
                        }
                    }
                    return callMethod(obj, methodName, argVals, env);
                } else if (calleeNode.type == Node.IDENT) {
                    String fname = (String) calleeNode.a;
                    Object fnVal = env.get(fname);
                    if (fnVal instanceof JSFunction) {
                        return callFunction((JSFunction) fnVal, argVals);
                    }
                    return callBuiltinFunction(fname, argVals, env);
                } else {
                    Object fnVal = evalExpr(calleeNode, env);
                    if (fnVal instanceof JSFunction) {
                        return callFunction((JSFunction) fnVal, argVals);
                    }
                    throw new RuntimeException("Not a function");
                }
            }
            default:
                return null;
        }
    }

    private void assignTo(Node target, Object val, Environment env) {
        if (target.type == Node.IDENT) {
            env.assign((String) target.a, val);
        } else if (target.type == Node.MEMBER) {
            Object obj = evalExpr((Node) target.a, env);
            boolean computed = ((Boolean) target.d).booleanValue();
            if (obj instanceof JSArray) {
                JSArray arr = (JSArray) obj;
                int idx = computed ? (int) toNumber(evalExpr((Node) target.c, env)) : -1;
                if (!computed) throw new RuntimeException("Cannot assign to array property");
                while (arr.items.size() <= idx) arr.items.addElement(null);
                arr.items.setElementAt(val, idx);
            } else if (obj instanceof JSObject) {
                String prop = computed ? toStr(evalExpr((Node) target.c, env)) : (String) target.b;
                ((JSObject) obj).set(prop, val);
            } else if (obj instanceof JSImage) {
                String prop = computed ? toStr(evalExpr((Node) target.c, env)) : (String) target.b;
                if (prop.equals("caption")) {
                    ((JSImage) obj).caption = toStr(val);
                } else {
                    throw new RuntimeException("Cannot assign to property '" + prop + "' of an image");
                }
            } else {
                throw new RuntimeException("Cannot assign to member of this value");
            }
        } else {
            throw new RuntimeException("Invalid assignment target");
        }
    }

    private Object applyArith(char op, Object left, Object right) {
        if (op == '+') return applyBinOp("+", left, right);
        double l = toNumber(left), r = toNumber(right);
        if (op == '-') return new Double(l - r);
        if (op == '*') return new Double(l * r);
        if (op == '/') return new Double(l / r);
        if (op == '%') return new Double(l % r);
        return null;
    }

    private Object applyBinOp(String op, Object left, Object right) {
        if (op.equals("+")) {
            if (left instanceof String || right instanceof String) {
                return toStr(left) + toStr(right);
            }
            if (left instanceof JSArray || right instanceof JSArray || left instanceof JSImage || right instanceof JSImage) {
                return toStr(left) + toStr(right);
            }
            return new Double(toNumber(left) + toNumber(right));
        }
        if (op.equals("-")) return new Double(toNumber(left) - toNumber(right));
        if (op.equals("*")) return new Double(toNumber(left) * toNumber(right));
        if (op.equals("/")) return new Double(toNumber(left) / toNumber(right));
        if (op.equals("%")) return new Double(toNumber(left) % toNumber(right));
        if (op.equals("==")) return looseEquals(left, right) ? Boolean.TRUE : Boolean.FALSE;
        if (op.equals("!=")) return looseEquals(left, right) ? Boolean.FALSE : Boolean.TRUE;
        if (op.equals("===")) return strictEquals(left, right) ? Boolean.TRUE : Boolean.FALSE;
        if (op.equals("!==")) return strictEquals(left, right) ? Boolean.FALSE : Boolean.TRUE;
        if (op.equals("<") || op.equals(">") || op.equals("<=") || op.equals(">=")) {
            int cmp;
            if (left instanceof String && right instanceof String) {
                cmp = ((String) left).compareTo((String) right);
            } else {
                double l = toNumber(left), r = toNumber(right);
                cmp = l < r ? -1 : (l > r ? 1 : 0);
            }
            if (op.equals("<")) return cmp < 0 ? Boolean.TRUE : Boolean.FALSE;
            if (op.equals(">")) return cmp > 0 ? Boolean.TRUE : Boolean.FALSE;
            if (op.equals("<=")) return cmp <= 0 ? Boolean.TRUE : Boolean.FALSE;
            return cmp >= 0 ? Boolean.TRUE : Boolean.FALSE;
        }
        // Bitwise ops coerce through 32-bit int, matching JS's ToInt32 semantics closely
        // enough for a plugin subset (exact overflow/NaN edge cases aren't replicated).
        if (op.equals("&")) return new Double((double) (toInt32(left) & toInt32(right)));
        if (op.equals("|")) return new Double((double) (toInt32(left) | toInt32(right)));
        if (op.equals("^")) return new Double((double) (toInt32(left) ^ toInt32(right)));
        if (op.equals("<<")) return new Double((double) (toInt32(left) << (toInt32(right) & 31)));
        if (op.equals(">>")) return new Double((double) (toInt32(left) >> (toInt32(right) & 31)));
        if (op.equals("instanceof")) return jsInstanceOf(left, right) ? Boolean.TRUE : Boolean.FALSE;
        if (op.equals("in")) {
            String key = toStr(left);
            if (right instanceof JSObject) return ((JSObject) right).hasKey(key) ? Boolean.TRUE : Boolean.FALSE;
            if (right instanceof JSArray) {
                if (key.equals("length")) return Boolean.TRUE;
                try {
                    int idx = Integer.parseInt(key);
                    return (idx >= 0 && idx < ((JSArray) right).items.size()) ? Boolean.TRUE : Boolean.FALSE;
                } catch (NumberFormatException e) {
                    return Boolean.FALSE;
                }
            }
            return Boolean.FALSE;
        }
        return null;
    }

    /** Approximates JS `instanceof`: real prototype checks for built-in ctor markers,
     *  and a same-constructor check (set by `new`) for user-defined functions. */
    private boolean jsInstanceOf(Object val, Object ctor) {
        if (ctor == ARRAY_CTOR) return val instanceof JSArray;
        if (ctor == OBJECT_CTOR) return val instanceof JSObject || val instanceof JSArray;
        if (ctor == FUNCTION_CTOR) return val instanceof JSFunction;
        if (ctor == DATE_CTOR) return val instanceof JSDate;
        if (ctor instanceof JSFunction && val instanceof JSObject) {
            return ((JSObject) val).ctor == ctor;
        }
        return false;
    }

    /** Truncates a JS number value to a 32-bit int, the way real bitwise operators would. */
    private static int toInt32(Object v) {
        double d = toNumber(v);
        if (d != d || d == Double.POSITIVE_INFINITY || d == Double.NEGATIVE_INFINITY) return 0;
        return (int) (long) d;
    }

    private boolean strictEquals(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (a instanceof Double && b instanceof Double) return ((Double) a).doubleValue() == ((Double) b).doubleValue();
        if (a instanceof String && b instanceof String) return a.equals(b);
        if (a instanceof Boolean && b instanceof Boolean) return a.equals(b);
        return a == b;
    }

    private boolean looseEquals(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (a.getClass() == b.getClass()) return strictEquals(a, b);
        // coerce to number for comparison when types differ
        try {
            return toNumber(a) == toNumber(b);
        } catch (Exception e) {
            return toStr(a).equals(toStr(b));
        }
    }

    private String jsTypeOf(Object v) {
        if (v == null) return "undefined";
        if (v instanceof Double) return "number";
        if (v instanceof String) return "string";
        if (v instanceof Boolean) return "boolean";
        if (v instanceof JSFunction) return "function";
        return "object";
    }

    // ============================ Member / method access ============================

    private Object getMember(Object obj, String prop) {
        if (obj == MATH_OBJ) {
            if (prop.equals("PI")) return new Double(Math.PI);
            if (prop.equals("E")) return new Double(Math.E);
            if (prop.equals("LN2")) return new Double(jsLog(2));
            if (prop.equals("LN10")) return new Double(jsLog(10));
            if (prop.equals("LOG2E")) return new Double(1.0 / jsLog(2));
            if (prop.equals("LOG10E")) return new Double(1.0 / jsLog(10));
            if (prop.equals("SQRT2")) return new Double(Math.sqrt(2));
            if (prop.equals("SQRT1_2")) return new Double(Math.sqrt(0.5));
            return null; // Math.x accessed as property for anything else we don't define
        }
        if (obj instanceof JSArray) {
            JSArray arr = (JSArray) obj;
            if (prop.equals("length")) return new Double(arr.items.size());
            try {
                int idx = Integer.parseInt(prop);
                if (idx >= 0 && idx < arr.items.size()) return arr.items.elementAt(idx);
                return null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (obj instanceof String) {
            String s = (String) obj;
            if (prop.equals("length")) return new Double(s.length());
            try {
                int idx = Integer.parseInt(prop);
                if (idx >= 0 && idx < s.length()) return String.valueOf(s.charAt(idx));
            } catch (NumberFormatException e) {
                // not numeric, fall through
            }
            return null;
        }
        if (obj instanceof JSImage) {
            JSImage img = (JSImage) obj;
            if (prop.equals("width")) return new Double(img.width);
            if (prop.equals("height")) return new Double(img.height);
            if (prop.equals("caption")) return img.caption == null ? "" : img.caption;
            return null;
        }
        if (obj instanceof JSObject) {
            return ((JSObject) obj).get(prop);
        }
        return null;
    }

    private Object callMethod(Object obj, String name, Vector args, Environment env) {
        if (obj == MATH_OBJ) {
            return callMathMethod(name, args);
        }
        if (obj == JSON_OBJ) {
            return callJsonMethod(name, args);
        }
        if (obj == DATE_CTOR) {
            return callDateStaticMethod(name, args);
        }
        if (obj == CONSOLE_OBJ) {
            return callConsoleMethod(name, args);
        }
        if (obj == OBJECT_CTOR) {
            return callObjectCtorMethod(name, args);
        }
        if (obj == ARRAY_CTOR) {
            return callArrayCtorMethod(name, args);
        }
        if (obj instanceof String) {
            return callStringMethod((String) obj, name, args);
        }
        if (obj instanceof JSArray) {
            return callArrayMethod((JSArray) obj, name, args);
        }
        if (obj instanceof JSImage) {
            return callImageMethod((JSImage) obj, name, args);
        }
        if (obj instanceof JSDate) {
            return callDateMethod((JSDate) obj, name, args);
        }
        if (obj instanceof JSObject) {
            return callObjectMethod((JSObject) obj, name, args);
        }
        throw new RuntimeException("Cannot call method '" + name + "' on this value");
    }

    private Object callObjectMethod(JSObject obj, String name, Vector args) {
        if (name.equals("hasOwnProperty")) {
            String key = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return obj.hasKey(key) ? Boolean.TRUE : Boolean.FALSE;
        }
        if (name.equals("toString")) return "[object Object]";
        throw new RuntimeException("Unknown method '" + name + "' on object");
    }

    private Object callObjectCtorMethod(String name, Vector args) {
        Object target = args.size() > 0 ? args.elementAt(0) : null;
        if (name.equals("keys")) {
            JSArray out = new JSArray();
            if (target instanceof JSObject) {
                Vector keys = ((JSObject) target).keys;
                for (int i = 0; i < keys.size(); i++) out.items.addElement(keys.elementAt(i));
            }
            return out;
        }
        if (name.equals("values")) {
            JSArray out = new JSArray();
            if (target instanceof JSObject) {
                JSObject o = (JSObject) target;
                for (int i = 0; i < o.keys.size(); i++) out.items.addElement(o.get((String) o.keys.elementAt(i)));
            }
            return out;
        }
        if (name.equals("assign")) {
            if (target instanceof JSObject) {
                JSObject t = (JSObject) target;
                for (int i = 1; i < args.size(); i++) {
                    Object src = args.elementAt(i);
                    if (src instanceof JSObject) {
                        JSObject so = (JSObject) src;
                        for (int j = 0; j < so.keys.size(); j++) {
                            String k = (String) so.keys.elementAt(j);
                            t.set(k, so.get(k));
                        }
                    }
                }
            }
            return target;
        }
        throw new RuntimeException("Unknown Object." + name);
    }

    private Object callArrayCtorMethod(String name, Vector args) {
        if (name.equals("isArray")) {
            Object v = args.size() > 0 ? args.elementAt(0) : null;
            return (v instanceof JSArray) ? Boolean.TRUE : Boolean.FALSE;
        }
        throw new RuntimeException("Unknown Array." + name);
    }

    private Object callConsoleMethod(String name, Vector args) {
        if (name.equals("log") || name.equals("info") || name.equals("warn") || name.equals("error") || name.equals("debug")) {
            StringBuffer sb = new StringBuffer();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append(' ');
                sb.append(toStr(args.elementAt(i)));
            }
            String line = "[" + name + "] " + sb.toString();
            consoleLog.addElement(line);
            System.out.println(line);
            return null;
        }
        return null;
    }

    private Object callDateStaticMethod(String name, Vector args) {
        if (name.equals("now")) return new Double((double) System.currentTimeMillis());
        if (name.equals("parse")) return new Double(Double.NaN); // no calendar parsing on CLDC 1.1
        throw new RuntimeException("Unknown Date." + name);
    }

    private Object callDateMethod(JSDate d, String name, Vector args) {
        if (name.equals("getTime") || name.equals("valueOf")) return new Double((double) d.millis);
        if (name.equals("setTime")) { d.millis = (long) numArg(args, 0); return new Double((double) d.millis); }
        if (name.equals("toString")) return "Date(" + d.millis + ")";
        throw new RuntimeException("Unknown Date method: " + name);
    }

    // ---- JSON.stringify / JSON.parse ----

    private Object callJsonMethod(String name, Vector args) {
        if (name.equals("stringify")) {
            Object v = args.size() > 0 ? args.elementAt(0) : null;
            StringBuffer sb = new StringBuffer();
            jsonStringify(v, sb);
            return sb.toString();
        }
        if (name.equals("parse")) {
            String s = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            int[] pos = new int[]{ 0 };
            return jsonParseValue(s, pos);
        }
        throw new RuntimeException("Unknown JSON." + name);
    }

    private void jsonStringify(Object v, StringBuffer sb) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof String) { jsonAppendString((String) v, sb); return; }
        if (v instanceof Double) { sb.append(numToStr(((Double) v).doubleValue())); return; }
        if (v instanceof Boolean) { sb.append(v.toString()); return; }
        if (v instanceof JSArray) {
            sb.append('[');
            Vector items = ((JSArray) v).items;
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) sb.append(',');
                jsonStringify(items.elementAt(i), sb);
            }
            sb.append(']');
            return;
        }
        if (v instanceof JSObject) {
            sb.append('{');
            JSObject obj = (JSObject) v;
            boolean first = true;
            for (int i = 0; i < obj.keys.size(); i++) {
                String k = (String) obj.keys.elementAt(i);
                Object val = obj.get(k);
                if (val instanceof JSFunction) continue; // real JSON.stringify skips function-valued properties
                if (!first) sb.append(',');
                first = false;
                jsonAppendString(k, sb);
                sb.append(':');
                jsonStringify(val, sb);
            }
            sb.append('}');
            return;
        }
        jsonAppendString(toStr(v), sb);
    }

    private void jsonAppendString(String s, StringBuffer sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') { sb.append('\\'); sb.append(c); }
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else sb.append(c);
        }
        sb.append('"');
    }

    private void jsonSkipWs(String s, int[] pos) {
        while (pos[0] < s.length()) {
            char c = s.charAt(pos[0]);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos[0]++;
            else break;
        }
    }

    private void jsonExpectLiteral(String s, int[] pos, String lit) {
        if (!s.regionMatches(false, pos[0], lit, 0, lit.length())) {
            throw new RuntimeException("Invalid JSON near position " + pos[0]);
        }
        pos[0] += lit.length();
    }

    private Object jsonParseValue(String s, int[] pos) {
        jsonSkipWs(s, pos);
        if (pos[0] >= s.length()) throw new RuntimeException("Unexpected end of JSON input");
        char c = s.charAt(pos[0]);
        if (c == '{') return jsonParseObject(s, pos);
        if (c == '[') return jsonParseArray(s, pos);
        if (c == '"') return jsonParseString(s, pos);
        if (c == 't') { jsonExpectLiteral(s, pos, "true"); return Boolean.TRUE; }
        if (c == 'f') { jsonExpectLiteral(s, pos, "false"); return Boolean.FALSE; }
        if (c == 'n') { jsonExpectLiteral(s, pos, "null"); return null; }
        int start = pos[0];
        if (c == '-') pos[0]++;
        while (pos[0] < s.length()) {
            char cc = s.charAt(pos[0]);
            if (isDigit(cc) || cc == '.' || cc == 'e' || cc == 'E' || cc == '+' || cc == '-') pos[0]++;
            else break;
        }
        String numStr = s.substring(start, pos[0]);
        try {
            return new Double(Double.parseDouble(numStr));
        } catch (Exception e) {
            throw new RuntimeException("Invalid JSON number: " + numStr);
        }
    }

    private JSObject jsonParseObject(String s, int[] pos) {
        JSObject obj = new JSObject();
        pos[0]++; // '{'
        jsonSkipWs(s, pos);
        if (pos[0] < s.length() && s.charAt(pos[0]) == '}') { pos[0]++; return obj; }
        while (true) {
            jsonSkipWs(s, pos);
            String key = jsonParseString(s, pos);
            jsonSkipWs(s, pos);
            if (pos[0] >= s.length() || s.charAt(pos[0]) != ':') throw new RuntimeException("Expected ':' in JSON object");
            pos[0]++;
            Object val = jsonParseValue(s, pos);
            obj.set(key, val);
            jsonSkipWs(s, pos);
            if (pos[0] < s.length() && s.charAt(pos[0]) == ',') { pos[0]++; continue; }
            break;
        }
        jsonSkipWs(s, pos);
        if (pos[0] >= s.length() || s.charAt(pos[0]) != '}') throw new RuntimeException("Expected '}' in JSON object");
        pos[0]++;
        return obj;
    }

    private JSArray jsonParseArray(String s, int[] pos) {
        JSArray arr = new JSArray();
        pos[0]++; // '['
        jsonSkipWs(s, pos);
        if (pos[0] < s.length() && s.charAt(pos[0]) == ']') { pos[0]++; return arr; }
        while (true) {
            arr.items.addElement(jsonParseValue(s, pos));
            jsonSkipWs(s, pos);
            if (pos[0] < s.length() && s.charAt(pos[0]) == ',') { pos[0]++; continue; }
            break;
        }
        jsonSkipWs(s, pos);
        if (pos[0] >= s.length() || s.charAt(pos[0]) != ']') throw new RuntimeException("Expected ']' in JSON array");
        pos[0]++;
        return arr;
    }

    private String jsonParseString(String s, int[] pos) {
        if (pos[0] >= s.length() || s.charAt(pos[0]) != '"') throw new RuntimeException("Expected string in JSON");
        pos[0]++;
        StringBuffer sb = new StringBuffer();
        while (pos[0] < s.length() && s.charAt(pos[0]) != '"') {
            char c = s.charAt(pos[0]);
            if (c == '\\' && pos[0] + 1 < s.length()) {
                char esc = s.charAt(pos[0] + 1);
                if (esc == 'n') sb.append('\n');
                else if (esc == 't') sb.append('\t');
                else if (esc == 'r') sb.append('\r');
                else if (esc == '"') sb.append('"');
                else if (esc == '\\') sb.append('\\');
                else if (esc == '/') sb.append('/');
                else if (esc == 'u' && pos[0] + 5 < s.length()) {
                    String hex = s.substring(pos[0] + 2, pos[0] + 6);
                    try { sb.append((char) Integer.parseInt(hex, 16)); } catch (Exception e) { /* skip malformed escape */ }
                    pos[0] += 4;
                } else sb.append(esc);
                pos[0] += 2;
            } else {
                sb.append(c);
                pos[0]++;
            }
        }
        pos[0]++; // closing quote
        return sb.toString();
    }

    private Object callImageMethod(JSImage img, String name, Vector args) {
        if (name.equals("setPixel")) {
            int x = (int) numArg(args, 0), y = (int) numArg(args, 1), c = (int) numArg(args, 2);
            img.setPixel(x, y, c);
            return null;
        }
        if (name.equals("getPixel")) {
            int x = (int) numArg(args, 0), y = (int) numArg(args, 1);
            return new Double(img.getPixel(x, y));
        }
        if (name.equals("clear")) {
            int c = args.size() > 0 ? (int) numArg(args, 0) : 0xFFFFFF;
            img.clear(c);
            return null;
        }
        if (name.equals("fillRect")) {
            img.fillRect((int) numArg(args, 0), (int) numArg(args, 1),
                    (int) numArg(args, 2), (int) numArg(args, 3), (int) numArg(args, 4));
            return null;
        }
        if (name.equals("drawRect")) {
            img.drawRect((int) numArg(args, 0), (int) numArg(args, 1),
                    (int) numArg(args, 2), (int) numArg(args, 3), (int) numArg(args, 4));
            return null;
        }
        if (name.equals("drawLine")) {
            img.drawLine((int) numArg(args, 0), (int) numArg(args, 1),
                    (int) numArg(args, 2), (int) numArg(args, 3), (int) numArg(args, 4));
            return null;
        }
        if (name.equals("fillCircle")) {
            img.fillCircle((int) numArg(args, 0), (int) numArg(args, 1),
                    (int) numArg(args, 2), (int) numArg(args, 3));
            return null;
        }
        if (name.equals("toAscii") || name.equals("toString")) {
            return img.toAscii();
        }
        throw new RuntimeException("Unknown image method '" + name + "'");
    }

    private double numArg(Vector args, int i) {
        return args.size() > i ? toNumber(args.elementAt(i)) : 0;
    }

    private Object callMathMethod(String name, Vector args) {
        double a0 = args.size() > 0 ? toNumber(args.elementAt(0)) : 0;
        if (name.equals("sqrt")) return new Double(Math.sqrt(a0));
        if (name.equals("abs")) return new Double(Math.abs(a0));
        if (name.equals("floor")) return new Double(Math.floor(a0));
        if (name.equals("ceil")) return new Double(Math.ceil(a0));
        if (name.equals("round")) return new Double(Math.floor(a0 + 0.5));
        if (name.equals("pow")) {
            double b0 = args.size() > 1 ? toNumber(args.elementAt(1)) : 0;
            return new Double(jsPow(a0, b0));
        }
        if (name.equals("max")) {
            double m = a0;
            for (int i = 1; i < args.size(); i++) m = Math.max(m, toNumber(args.elementAt(i)));
            return new Double(m);
        }
        if (name.equals("min")) {
            double m = a0;
            for (int i = 1; i < args.size(); i++) m = Math.min(m, toNumber(args.elementAt(i)));
            return new Double(m);
        }
        if (name.equals("random")) return new Double(rng.nextDouble());
        if (name.equals("sin")) return new Double(jsSin(a0));
        if (name.equals("cos")) return new Double(jsCos(a0));
        if (name.equals("tan")) return new Double(jsSin(a0) / jsCos(a0));
        if (name.equals("asin")) return new Double(jsAsin(a0));
        if (name.equals("acos")) return new Double(Math.PI / 2 - jsAsin(a0));
        if (name.equals("atan")) return new Double(jsAtan(a0));
        if (name.equals("atan2")) {
            double b0 = args.size() > 1 ? toNumber(args.elementAt(1)) : 0;
            return new Double(jsAtan2(a0, b0));
        }
        if (name.equals("exp")) return new Double(jsExp(a0));
        if (name.equals("log")) return new Double(jsLog(a0));
        if (name.equals("log10")) return new Double(jsLog(a0) / jsLog(10));
        if (name.equals("log2")) return new Double(jsLog(a0) / jsLog(2));
        if (name.equals("sign")) return new Double(a0 > 0 ? 1 : (a0 < 0 ? -1 : 0));
        throw new RuntimeException("Unknown Math." + name);
    }

    // ---- Hand-rolled transcendental functions: CLDC 1.1's java.lang.Math only has
    // abs/ceil/floor/sqrt/max/min (see jsPow/rng above) - no trig, exp, or log at all.
    // These use standard range-reduction + series techniques for double precision
    // accuracy, not the crude/short series a quick port would use.

    private static double normalizeAngle(double x) {
        double twoPi = 2 * Math.PI;
        x = x % twoPi;
        if (x > Math.PI) x -= twoPi;
        if (x < -Math.PI) x += twoPi;
        return x;
    }

    /** Taylor series for sin, valid to full double precision once x is in [-PI, PI]. */
    private static double sinReduced(double x) {
        double term = x, sum = x, x2 = x * x;
        for (int n = 1; n <= 12; n++) {
            term *= -x2 / ((2 * n) * (2 * n + 1));
            sum += term;
        }
        return sum;
    }

    private static double jsSin(double x) { return sinReduced(normalizeAngle(x)); }
    private static double jsCos(double x) { return sinReduced(normalizeAngle(x + Math.PI / 2)); }

    /** atan via the half-angle identity atan(x) = 2*atan(x/(1+sqrt(1+x^2))), repeated until
     *  |x| is small enough for a short Taylor series to be exact to double precision. */
    private static double jsAtan(double x) {
        if (x != x) return Double.NaN;
        if (x == Double.POSITIVE_INFINITY) return Math.PI / 2;
        if (x == Double.NEGATIVE_INFINITY) return -Math.PI / 2;
        int reductions = 0;
        while (Math.abs(x) > 0.1 && reductions < 12) {
            x = x / (1 + Math.sqrt(1 + x * x));
            reductions++;
        }
        double x2 = x * x, term = x, sum = x;
        for (int n = 1; n <= 10; n++) {
            term *= -x2;
            sum += term / (2 * n + 1);
        }
        for (int i = 0; i < reductions; i++) sum *= 2;
        return sum;
    }

    private static double jsAsin(double x) {
        if (x >= 1) return Math.PI / 2;
        if (x <= -1) return -Math.PI / 2;
        return jsAtan(x / Math.sqrt(1 - x * x));
    }

    private static double jsAtan2(double y, double x) {
        if (x > 0) return jsAtan(y / x);
        if (x < 0) return y >= 0 ? jsAtan(y / x) + Math.PI : jsAtan(y / x) - Math.PI;
        if (y > 0) return Math.PI / 2;
        if (y < 0) return -Math.PI / 2;
        return 0;
    }

    /** exp via halving x until the Taylor series converges fast, then squaring back up. */
    private static double jsExp(double x) {
        if (x != x) return Double.NaN;
        boolean neg = x < 0;
        double ax = Math.abs(x);
        int k = 0;
        while (ax > 1) { ax /= 2; k++; }
        double term = 1, sum = 1;
        for (int n = 1; n <= 20; n++) {
            term *= ax / n;
            sum += term;
        }
        for (int i = 0; i < k; i++) sum *= sum;
        return neg ? 1.0 / sum : sum;
    }

    /** Natural log via the atanh-based series ln(x)=2*atanh((x-1)/(x+1)), with sqrt()
     *  range reduction (CLDC does have Math.sqrt) so the series always sees x near 1. */
    private static double jsLog(double x) {
        if (x < 0) return Double.NaN;
        if (x == 0) return Double.NEGATIVE_INFINITY;
        int k = 0;
        while (x > 1.5 || x < 0.75) {
            x = Math.sqrt(x);
            k++;
            if (k > 60) break; // safety valve - only ever needed for extreme magnitudes
        }
        double y = (x - 1) / (x + 1), y2 = y * y, term = y, sum = y;
        for (int n = 1; n <= 15; n++) {
            term *= y2;
            sum += term / (2 * n + 1);
        }
        double result = 2 * sum;
        for (int i = 0; i < k; i++) result *= 2;
        return result;
    }

    private double jsPow(double base, double exp) {
        int n = (int) exp;
        boolean neg = n < 0;
        if (neg) n = -n;
        double result = 1.0;
        for (int i = 0; i < n; i++) result *= base;
        return neg ? 1.0 / result : result;
    }

    private Object callStringMethod(String s, String name, Vector args) {
        if (name.equals("split")) {
            String delim = args.size() > 0 ? toStr(args.elementAt(0)) : " ";
            return new JSArray(splitString(s, delim));
        }
        if (name.equals("trim")) return s.trim();
        if (name.equals("toUpperCase")) return s.toUpperCase();
        if (name.equals("toLowerCase")) return s.toLowerCase();
        if (name.equals("indexOf")) {
            String needle = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            int from = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : 0;
            return new Double(s.indexOf(needle, from));
        }
        if (name.equals("lastIndexOf")) {
            String needle = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return new Double(lastIndexOfStr(s, needle));
        }
        if (name.equals("charAt")) {
            int idx = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            if (idx < 0 || idx >= s.length()) return "";
            return String.valueOf(s.charAt(idx));
        }
        if (name.equals("charCodeAt")) {
            int idx = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            if (idx < 0 || idx >= s.length()) return new Double(Double.NaN);
            return new Double((double) s.charAt(idx));
        }
        if (name.equals("substring") || name.equals("slice")) {
            int start = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            int end = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : s.length();
            if (start < 0) start = name.equals("slice") ? Math.max(0, s.length() + start) : 0;
            if (end < 0) end = name.equals("slice") ? Math.max(0, s.length() + end) : 0;
            if (start > s.length()) start = s.length();
            if (end > s.length()) end = s.length();
            if (start > end) { int tmp = start; start = end; end = tmp; }
            return s.substring(start, end);
        }
        if (name.equals("replace")) {
            Object pattern = args.size() > 0 ? args.elementAt(0) : "";
            String replacement = args.size() > 1 ? toStr(args.elementAt(1)) : "";
            if (pattern instanceof JSRegex) {
                return RegexLite.replace(s, (JSRegex) pattern, replacement);
            }
            return replaceFirst(s, toStr(pattern), replacement);
        }
        if (name.equals("concat")) {
            StringBuffer sb = new StringBuffer(s);
            for (int i = 0; i < args.size(); i++) sb.append(toStr(args.elementAt(i)));
            return sb.toString();
        }
        if (name.equals("toString")) return s;
        if (name.equals("startsWith")) {
            String prefix = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            int from = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : 0;
            if (from < 0) from = 0;
            return s.regionMatches(false, from, prefix, 0, prefix.length()) ? Boolean.TRUE : Boolean.FALSE;
        }
        if (name.equals("endsWith")) {
            String suffix = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return s.endsWith(suffix) ? Boolean.TRUE : Boolean.FALSE;
        }
        if (name.equals("includes")) {
            String needle = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return s.indexOf(needle) >= 0 ? Boolean.TRUE : Boolean.FALSE;
        }
        if (name.equals("repeat")) {
            int count = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            if (count <= 0) return "";
            StringBuffer sb = new StringBuffer();
            for (int i = 0; i < count; i++) sb.append(s);
            return sb.toString();
        }
        if (name.equals("padStart") || name.equals("padEnd")) {
            int targetLength = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            String padString = args.size() > 1 ? toStr(args.elementAt(1)) : " ";
            if (padString.length() == 0 || s.length() >= targetLength) return s;
            StringBuffer pad = new StringBuffer();
            while (pad.length() < targetLength - s.length()) pad.append(padString);
            pad.setLength(targetLength - s.length());
            return name.equals("padStart") ? pad.toString() + s : s + pad.toString();
        }
        if (name.equals("replaceAll")) {
            Object pattern = args.size() > 0 ? args.elementAt(0) : "";
            String replacement = args.size() > 1 ? toStr(args.elementAt(1)) : "";
            if (pattern instanceof JSRegex) {
                JSRegex rx = (JSRegex) pattern;
                // replaceAll always replaces every match, regardless of the /g flag
                JSRegex forced = new JSRegex(rx.pattern, rx.flags == null ? "g" : rx.flags + "g");
                return RegexLite.replace(s, forced, replacement);
            }
            String find = toStr(pattern);
            if (find.length() == 0) return s;
            StringBuffer sb = new StringBuffer();
            int pos = 0;
            while (true) {
                int idx = s.indexOf(find, pos);
                if (idx < 0) {
                    sb.append(s.substring(pos));
                    break;
                }
                sb.append(s.substring(pos, idx)).append(replacement);
                pos = idx + find.length();
            }
            return sb.toString();
        }
        throw new RuntimeException("Unknown string method: " + name);
    }

    private Object callArrayMethod(JSArray arr, String name, Vector args) {
        if (name.equals("push")) {
            for (int i = 0; i < args.size(); i++) arr.items.addElement(args.elementAt(i));
            return new Double(arr.items.size());
        }
        if (name.equals("pop")) {
            if (arr.items.size() == 0) return null;
            Object v = arr.items.elementAt(arr.items.size() - 1);
            arr.items.removeElementAt(arr.items.size() - 1);
            return v;
        }
        if (name.equals("join")) {
            String sep = args.size() > 0 ? toStr(args.elementAt(0)) : ",";
            StringBuffer sb = new StringBuffer();
            for (int i = 0; i < arr.items.size(); i++) {
                if (i > 0) sb.append(sep);
                sb.append(toStr(arr.items.elementAt(i)));
            }
            return sb.toString();
        }
        if (name.equals("indexOf")) {
            Object needle = args.size() > 0 ? args.elementAt(0) : null;
            for (int i = 0; i < arr.items.size(); i++) {
                if (strictEqualsSafe(arr.items.elementAt(i), needle)) return new Double(i);
            }
            return new Double(-1);
        }
        if (name.equals("slice")) {
            int start = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            int end = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : arr.items.size();
            if (start < 0) start = Math.max(0, arr.items.size() + start);
            if (end < 0) end = Math.max(0, arr.items.size() + end);
            if (end > arr.items.size()) end = arr.items.size();
            JSArray out = new JSArray();
            for (int i = start; i < end; i++) out.items.addElement(arr.items.elementAt(i));
            return out;
        }
        if (name.equals("toString")) return toStr(arr);
        if (name.equals("unshift")) {
            for (int i = args.size() - 1; i >= 0; i--) {
                arr.items.insertElementAt(args.elementAt(i), 0);
            }
            return new Double(arr.items.size());
        }
        if (name.equals("shift")) {
            if (arr.items.size() == 0) return null;
            Object v = arr.items.elementAt(0);
            arr.items.removeElementAt(0);
            return v;
        }
        if (name.equals("reverse")) {
            int n = arr.items.size();
            for (int i = 0; i < n / 2; i++) {
                Object tmp = arr.items.elementAt(i);
                arr.items.setElementAt(arr.items.elementAt(n - 1 - i), i);
                arr.items.setElementAt(tmp, n - 1 - i);
            }
            return arr;
        }
        if (name.equals("concat")) {
            JSArray out = new JSArray();
            for (int i = 0; i < arr.items.size(); i++) out.items.addElement(arr.items.elementAt(i));
            for (int i = 0; i < args.size(); i++) {
                Object a = args.elementAt(i);
                if (a instanceof JSArray) {
                    Vector src = ((JSArray) a).items;
                    for (int j = 0; j < src.size(); j++) out.items.addElement(src.elementAt(j));
                } else {
                    out.items.addElement(a);
                }
            }
            return out;
        }
        if (name.equals("splice")) {
            int size = arr.items.size();
            int start = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0;
            if (start < 0) start = Math.max(0, size + start);
            if (start > size) start = size;
            int deleteCount = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : size - start;
            if (deleteCount < 0) deleteCount = 0;
            if (deleteCount > size - start) deleteCount = size - start;

            JSArray removed = new JSArray();
            for (int i = 0; i < deleteCount; i++) {
                removed.items.addElement(arr.items.elementAt(start));
                arr.items.removeElementAt(start);
            }
            for (int i = 2; i < args.size(); i++) {
                arr.items.insertElementAt(args.elementAt(i), start + (i - 2));
            }
            return removed;
        }
        if (name.equals("forEach") || name.equals("every") || name.equals("some")) {
            Object callback = args.size() > 0 ? args.elementAt(0) : null;
            if (!(callback instanceof JSFunction)) {
                throw new RuntimeException(name + " requires a function argument");
            }
            JSFunction fn = (JSFunction) callback;
            for (int i = 0; i < arr.items.size(); i++) {
                Vector callArgs = new Vector();
                callArgs.addElement(arr.items.elementAt(i));
                callArgs.addElement(new Double(i));
                callArgs.addElement(arr);
                Object result = callFunction(fn, callArgs);
                if (name.equals("every") && !toBool(result)) return Boolean.FALSE;
                if (name.equals("some") && toBool(result)) return Boolean.TRUE;
            }
            if (name.equals("every")) return Boolean.TRUE;
            if (name.equals("some")) return Boolean.FALSE;
            return null; // forEach
        }
        throw new RuntimeException("Unknown array method: " + name);
    }

    private boolean strictEqualsSafe(Object a, Object b) {
        try { return strictEquals(a, b); } catch (Exception e) { return false; }
    }

    // ============================ Global built-in functions ============================

    /**
     * Downloads a real image (JPEG/PNG/etc) and downscales it into a JSImage
     * capped at JSImage.MAX_DIM per side - the same pixel-grid type plugins
     * like imagegen already produce. That's deliberate: it means a downloaded
     * photo rides the exact same persistence (ImageCodec.encode) and
     * rendering (BubbleList's IMG_MARKER records) path that procedural
     * images already use, with no format changes anywhere else in the app.
     *
     * This is a genuine area-average (box filter) downscale, not a crude
     * "grab whichever pixel happens to land there" compression step: every
     * source pixel is read exactly once and folded into the average of
     * whichever destination pixel it maps to. The old version sampled a
     * single point per destination pixel via Image.getRGB() and silently
     * threw the rest of the source image away - fast, but on a real photo
     * (as opposed to procedurally-drawn pixel art, which has none of this
     * detail to lose) that discards most of the actual picture and the
     * result looks like a crushed, aliased mosaic rather than a real photo.
     *
     * The full source is still never pulled into memory as one big decoded
     * int[] - a modest phone photo can be several megapixels, and that kind
     * of allocation is exactly what exhausts a CLDC heap. Instead this reads
     * one horizontal strip of source rows at a time (only as many rows as
     * map to a single destination row), averages every pixel in that strip
     * into the destination row, and discards it - so memory stays bounded by
     * "source width * a handful of rows", not by total image size.
     *
     * Returns null (not a thrown error) on any failure - fetch failure, over
     * the size cap, or an undecodable/corrupt image - so plugin scripts can
     * just check "if (!img)" the same way they already check other builtins.
     */
    private JSImage fetchImageThumbnail(String url) {
        if (url == null || url.trim().length() == 0) {
            return null;
        }
        byte[] bytes = HttpHelper.getBytes(url.trim(), MAX_IMAGE_FETCH_BYTES);
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            Image full = Image.createImage(bytes, 0, bytes.length);
            int srcW = full.getWidth();
            int srcH = full.getHeight();
            if (srcW <= 0 || srcH <= 0) {
                return null;
            }
            int maxDim = JSImage.MAX_DIM;
            int dstW, dstH;
            if (srcW >= srcH) {
                dstW = Math.min(maxDim, srcW);
                dstH = Math.max(1, srcH * dstW / srcW);
            } else {
                dstH = Math.min(maxDim, srcH);
                dstW = Math.max(1, srcW * dstH / srcH);
            }
            JSImage out = new JSImage(dstW, dstH);
            // JSImage's constructor clamps to MAX_DIM too, so re-read the real
            // (possibly re-clamped) size back out rather than trust dstW/dstH.
            dstW = out.width;
            dstH = out.height;

            for (int dy = 0; dy < dstH; dy++) {
                int sy0 = dy * srcH / dstH;
                int sy1 = (dy + 1) * srcH / dstH;
                if (sy1 <= sy0) sy1 = sy0 + 1;
                if (sy1 > srcH) sy1 = srcH;
                int stripRows = sy1 - sy0;

                // One strip = every source row this destination row covers,
                // read once via a single getRGB() call rather than one call
                // per pixel - still tiny (srcW * stripRows ints) compared to
                // the full decoded image.
                int[] strip = new int[srcW * stripRows];
                full.getRGB(strip, 0, srcW, 0, sy0, srcW, stripRows);

                for (int dx = 0; dx < dstW; dx++) {
                    int sx0 = dx * srcW / dstW;
                    int sx1 = (dx + 1) * srcW / dstW;
                    if (sx1 <= sx0) sx1 = sx0 + 1;
                    if (sx1 > srcW) sx1 = srcW;

                    int rSum = 0, gSum = 0, bSum = 0, count = 0;
                    for (int ry = 0; ry < stripRows; ry++) {
                        int rowBase = ry * srcW;
                        for (int sx = sx0; sx < sx1; sx++) {
                            int px = strip[rowBase + sx];
                            rSum += (px >> 16) & 0xFF;
                            gSum += (px >> 8) & 0xFF;
                            bSum += px & 0xFF;
                            count++;
                        }
                    }
                    if (count == 0) count = 1;
                    out.setPixel(dx, dy, ((rSum / count) << 16) | ((gSum / count) << 8) | (bSum / count));
                }
            }
            return out;
        } catch (Exception e) {
            // not a decodable image format, or the platform ran out of room decoding it
            return null;
        }
    }

    private Object callBuiltinFunction(String name, Vector args, Environment env) {
        if (name.equals("get")) {
            String url = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            String result = HttpHelper.get(url);
            return result == null ? "" : result;
        }
        if (name.equals("post")) {
            String url = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            String body = args.size() > 1 ? toStr(args.elementAt(1)) : "";
            String result = HttpHelper.post(url, body);
            return result == null ? "" : result;
        }
        if (name.equals("search")) {
            String query = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return WebSearch.searchJson(query);
        }
        if (name.equals("scrape")) {
            String url = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return HtmlScraper.scrapeUrlToJson(url);
        }
        if (name.equals("remember")) {
            // Small persistent scratch space plugins can use to pass state to
            // each other across separate execute() calls (each plugin script
            // runs fresh, with no shared JS scope) - e.g. "search" stashing
            // its result list so a later "open <n>" command can read it back.
            String key = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            String value = args.size() > 1 ? toStr(args.elementAt(1)) : "";
            Storage.saveString(STORE_PLUGIN_KV, key, value);
            return null;
        }
        if (name.equals("recall")) {
            String key = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            String v = Storage.loadString(STORE_PLUGIN_KV, key);
            return v == null ? "" : v;
        }
        if (name.equals("fetchImage")) {
            String url = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return fetchImageThumbnail(url);
        }
        if (name.equals("newImage")) {
            int w = args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 8;
            int h = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : 8;
            return new JSImage(w, h);
        }
        if (name.equals("rgb")) {
            int r = clampByte(args.size() > 0 ? (int) toNumber(args.elementAt(0)) : 0);
            int g = clampByte(args.size() > 1 ? (int) toNumber(args.elementAt(1)) : 0);
            int b = clampByte(args.size() > 2 ? (int) toNumber(args.elementAt(2)) : 0);
            return new Double((r << 16) | (g << 8) | b);
        }
        if (name.equals("random")) {
            double min = args.size() > 0 ? toNumber(args.elementAt(0)) : 0;
            double max = args.size() > 1 ? toNumber(args.elementAt(1)) : 1;
            double r = min + rng.nextDouble() * (max - min);
            return new Double((double) (long) r);
        }
        if (name.equals("length")) {
            Object v = args.size() > 0 ? args.elementAt(0) : null;
            if (v instanceof String) return new Double(((String) v).length());
            if (v instanceof JSArray) return new Double(((JSArray) v).items.size());
            return new Double(0);
        }
        if (name.equals("parseFloat") || name.equals("Number")) {
            String s = args.size() > 0 ? toStr(args.elementAt(0)).trim() : "0";
            return new Double(parseLeadingNumber(s));
        }
        if (name.equals("parseInt")) {
            String s = args.size() > 0 ? toStr(args.elementAt(0)).trim() : "0";
            int radix = args.size() > 1 ? (int) toNumber(args.elementAt(1)) : 10;
            if (radix == 0) radix = 10;
            return new Double(parseIntRadix(s, radix));
        }
        if (name.equals("String")) {
            return args.size() > 0 ? toStr(args.elementAt(0)) : "";
        }
        if (name.equals("isNaN")) {
            double d = args.size() > 0 ? toNumber(args.elementAt(0)) : 0;
            return d != d ? Boolean.TRUE : Boolean.FALSE;
        }
        if (name.equals("eval")) {
            String src = args.size() > 0 ? toStr(args.elementAt(0)) : "";
            return evalSnippet(src, env);
        }
        if (name.equals("print") || name.equals("log")) {
            StringBuffer sb = new StringBuffer();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append(' ');
                sb.append(toStr(args.elementAt(i)));
            }
            consoleLog.addElement(sb.toString());
            System.out.println("[plugin] " + sb.toString());
            return null;
        }
        if (name.equals("setTimeout") || name.equals("setInterval")) {
            Object cb = args.size() > 0 ? args.elementAt(0) : null;
            double delay = args.size() > 1 ? toNumber(args.elementAt(1)) : 0;
            if (!(cb instanceof JSFunction)) {
                throw new RuntimeException(name + " requires a function as its first argument");
            }
            int id = nextTimerId++;
            timerQueue.addElement(new Object[]{
                new Integer(id), cb, new Double(delay), name.equals("setInterval") ? Boolean.TRUE : Boolean.FALSE
            });
            return new Double(id);
        }
        if (name.equals("clearTimeout") || name.equals("clearInterval")) {
            if (args.size() > 0) {
                clearedTimers.put(new Integer((int) toNumber(args.elementAt(0))), Boolean.TRUE);
            }
            return null;
        }
        throw new RuntimeException("Unknown function: " + name);
    }

    /** parseInt(s, radix) - manual digit-by-digit parse so any radix 2-36 works without
     *  depending on a Long.parseLong(String,int) overload CLDC may not carry. */
    private double parseIntRadix(String s, int radix) {
        int i = 0, n = s.length();
        boolean neg = false;
        if (i < n && (s.charAt(i) == '-' || s.charAt(i) == '+')) { neg = s.charAt(i) == '-'; i++; }
        // JS parseInt("0x1F") auto-detects hex when radix is 10/unspecified
        if (radix == 16 || radix == 10) {
            if (i + 1 < n && s.charAt(i) == '0' && (s.charAt(i + 1) == 'x' || s.charAt(i + 1) == 'X')) {
                radix = 16;
                i += 2;
            }
        }
        double result = 0;
        boolean any = false;
        for (; i < n; i++) {
            int digit = digitValue(s.charAt(i));
            if (digit < 0 || digit >= radix) break;
            result = result * radix + digit;
            any = true;
        }
        if (!any) return Double.NaN;
        return neg ? -result : result;
    }

    private int digitValue(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'z') return c - 'a' + 10;
        if (c >= 'A' && c <= 'Z') return c - 'A' + 10;
        return -1;
    }

    private double parseLeadingNumber(String s) {
        int i = 0, n = s.length();
        boolean neg = false;
        if (i < n && (s.charAt(i) == '-' || s.charAt(i) == '+')) { neg = s.charAt(i) == '-'; i++; }
        int start = i;
        while (i < n && isDigit(s.charAt(i))) i++;
        if (i < n && s.charAt(i) == '.') {
            i++;
            while (i < n && isDigit(s.charAt(i))) i++;
        }
        if (i == start) return Double.NaN;
        try {
            double v = Double.parseDouble(s.substring(start, i));
            return neg ? -v : v;
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private static int clampByte(int v) {
        if (v < 0) return 0;
        if (v > 255) return 255;
        return v;
    }

    // ============================ Value coercion helpers ============================

    static double toNumber(Object v) {
        if (v == null) return 0;
        if (v instanceof Double) return ((Double) v).doubleValue();
        if (v instanceof Boolean) return ((Boolean) v).booleanValue() ? 1 : 0;
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (s.length() == 0) return 0;
            try { return Double.parseDouble(s); } catch (Exception e) { return Double.NaN; }
        }
        return Double.NaN;
    }

    static boolean toBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof Double) {
            double d = ((Double) v).doubleValue();
            return d == d && d != 0; // not NaN and not zero
        }
        if (v instanceof String) return ((String) v).length() != 0;
        return true;
    }

    /**
     * Like toStr(), but for uncaught throws: if the thrown value is an Error-like
     * JSObject (has a "message" key - see evalNew's Error/TypeError/RangeError/
     * SyntaxError construction), surface just that message instead of a full
     * "{name: Error, message: ...}" object dump. Callers such as PluginManager
     * show this string directly to the user as "Script error: <this>".
     */
    static String errorToStr(Object v) {
        if (v instanceof JSObject) {
            JSObject o = (JSObject) v;
            if (o.hasKey("message")) {
                String msg = toStr(o.get("message"));
                Object name = o.get("name");
                return (name != null) ? toStr(name) + ": " + msg : msg;
            }
        }
        return toStr(v);
    }

    static String toStr(Object v) {
        if (v == null) return "null";
        if (v instanceof String) return (String) v;
        if (v instanceof Double) return numToStr(((Double) v).doubleValue());
        if (v instanceof Boolean) return v.toString();
        if (v instanceof JSArray) {
            JSArray arr = (JSArray) v;
            StringBuffer sb = new StringBuffer();
            for (int i = 0; i < arr.items.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(toStr(arr.items.elementAt(i)));
            }
            return sb.toString();
        }
        if (v instanceof JSFunction) return "function";
        if (v instanceof JSImage) return ((JSImage) v).toAscii();
        if (v instanceof JSObject) {
            JSObject o = (JSObject) v;
            StringBuffer sb = new StringBuffer("{");
            for (int i = 0; i < o.keys.size(); i++) {
                if (i > 0) sb.append(", ");
                String k = (String) o.keys.elementAt(i);
                sb.append(k).append(": ").append(toStr(o.get(k)));
            }
            sb.append("}");
            return sb.toString();
        }
        if (v instanceof JSDate) return "Date(" + ((JSDate) v).millis + ")";
        return v.toString();
    }

    static String numToStr(double d) {
        if (d != d) return "NaN";
        if (d == Double.POSITIVE_INFINITY) return "Infinity";
        if (d == Double.NEGATIVE_INFINITY) return "-Infinity";
        if (d == (double) (long) d && Math.abs(d) < 1.0e15) {
            return String.valueOf((long) d);
        }
        return String.valueOf(d);
    }

    /** CLDC 1.1 java.lang.String has no lastIndexOf(String) overload - implement manually. */
    private static int lastIndexOfStr(String s, String needle) {
        if (needle.length() == 0) {
            return s.length();
        }
        for (int i = s.length() - needle.length(); i >= 0; i--) {
            if (s.regionMatches(false, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    private static Vector splitString(String s, String delim) {
        Vector out = new Vector();
        if (delim.length() == 0) {
            for (int i = 0; i < s.length(); i++) out.addElement(String.valueOf(s.charAt(i)));
            return out;
        }
        int pos = 0;
        while (true) {
            int idx = s.indexOf(delim, pos);
            if (idx < 0) {
                out.addElement(s.substring(pos));
                break;
            }
            out.addElement(s.substring(pos, idx));
            pos = idx + delim.length();
        }
        return out;
    }

    private static String replaceFirst(String s, String find, String replacement) {
        if (find.length() == 0) return s;
        int idx = s.indexOf(find);
        if (idx < 0) return s;
        return s.substring(0, idx) + replacement + s.substring(idx + find.length());
    }

    // ============================ Mini regex (literal alternation + simple classes) ============================

    static final class RegexLite {
        // Returns true and sets matchLen[0] if any alternative of pattern matches text at pos.
        static boolean matchAt(String pattern, boolean ignoreCase, String text, int pos, int[] matchLen) {
            Vector alts = splitTopLevel(pattern, '|');
            int best = -1;
            for (int i = 0; i < alts.size(); i++) {
                int len = matchAlt((String) alts.elementAt(i), ignoreCase, text, pos);
                if (len >= 0 && len > best) best = len;
            }
            if (best >= 0) { matchLen[0] = best; return true; }
            return false;
        }

        // Matches a single literal/class sequence (no quantifiers, no groups) at pos.
        // Returns matched length, or -1 if no match.
        private static int matchAlt(String alt, boolean ignoreCase, String text, int pos) {
            int ti = pos, ai = 0;
            int alen = alt.length(), tlen = text.length();
            while (ai < alen) {
                char ac = alt.charAt(ai);
                if (ac == '\\' && ai + 1 < alen) {
                    char cls = alt.charAt(ai + 1);
                    if (ti >= tlen) return -1;
                    char tc = text.charAt(ti);
                    boolean ok;
                    if (cls == 's') ok = (tc == ' ' || tc == '\t' || tc == '\n' || tc == '\r');
                    else if (cls == 'd') ok = (tc >= '0' && tc <= '9');
                    else if (cls == 'w') ok = (tc >= 'a' && tc <= 'z') || (tc >= 'A' && tc <= 'Z') || (tc >= '0' && tc <= '9') || tc == '_';
                    else if (cls == 'n') ok = (tc == '\n');
                    else if (cls == 't') ok = (tc == '\t');
                    else ok = (tc == cls);
                    if (!ok) return -1;
                    ti++; ai += 2;
                    continue;
                }
                if (ac == '.') {
                    if (ti >= tlen) return -1;
                    ti++; ai++;
                    continue;
                }
                if (ti >= tlen) return -1;
                char tc = text.charAt(ti);
                boolean eq = ignoreCase ? Character.toLowerCase(ac) == Character.toLowerCase(tc) : ac == tc;
                if (!eq) return -1;
                ti++; ai++;
            }
            return ti - pos;
        }

        private static Vector splitTopLevel(String pattern, char delim) {
            Vector out = new Vector();
            StringBuffer cur = new StringBuffer();
            for (int i = 0; i < pattern.length(); i++) {
                char c = pattern.charAt(i);
                if (c == '\\' && i + 1 < pattern.length()) {
                    cur.append(c).append(pattern.charAt(i + 1));
                    i++;
                    continue;
                }
                if (c == delim) {
                    out.addElement(cur.toString());
                    cur = new StringBuffer();
                } else {
                    cur.append(c);
                }
            }
            out.addElement(cur.toString());
            return out;
        }

        static String replace(String text, JSRegex regex, String replacement) {
            StringBuffer out = new StringBuffer();
            int pos = 0;
            boolean ic = regex.isIgnoreCase();
            boolean global = regex.isGlobal();
            int[] lenHolder = new int[1];
            while (pos <= text.length()) {
                if (pos < text.length() && matchAt(regex.pattern, ic, text, pos, lenHolder) && lenHolder[0] > 0) {
                    out.append(replacement);
                    pos += lenHolder[0];
                    if (!global) {
                        out.append(text.substring(pos));
                        return out.toString();
                    }
                } else {
                    if (pos < text.length()) out.append(text.charAt(pos));
                    pos++;
                }
            }
            return out.toString();
        }
    }
}