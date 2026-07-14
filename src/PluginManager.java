package com.universeai;

import java.util.*;

/**
 * Plugin Manager - discovery, install/uninstall, persistence, and execution.
 *
 * The execution model: a plugin is not "a command we already wrote in Java
 * and merely toggle on/off". Installing a plugin downloads a .txt file whose
 * Code: section is real JavaScript; execute() runs that JavaScript through
 * JSEngine every time. Adding a brand-new ability to Universe AI is just
 * uploading a new .txt to the server - no client update, no new Java class,
 * exactly like dropping a mod file into a loader.
 *
 * Storage is now two-tier, same fast/slow split as KnowledgeBase:
 *  - "fast road" (see FileStore): if JSR-75 exposes a writable filesystem
 *    root, each installed plugin is its own small file under
 *    UniverseAI/Plugins/ on the memory card. Plugin JS source can be
 *    sizeable and RMS both writes slower per-record and caps total store
 *    size on real hardware, so a card-backed file is strictly better once
 *    one is available - install/uninstall touch only that one plugin's
 *    file rather than rewriting an entire store.
 *  - "slow road" (RMS, via Storage): used whenever JSR-75 isn't available.
 *    Unchanged from before - the whole store is rewritten on every
 *    install/uninstall, which is fine at the handful-of-plugins scale this
 *    tier is meant for.
 * If a device gains card storage after already having plugins installed via
 * the slow road, those records are migrated onto the fast road once, the
 * first time PluginManager starts up with JSR-75 available.
 */
public class PluginManager {

    static final String API_URL = "http://plugin.kesug.com/api.php"; // package-private: DSparkClient reuses this host
    private static final String STORE_PLUGINS = "plugins_db";
    private static final String FAST_DIR = "UniverseAI/Plugins/";
    private static final String FAST_EXT = ".txt";

    private Vector availablePlugins;        // last list fetched from server
    private Hashtable installedCommands;    // command(lowercase) -> Plugin
    private JSEngine jsEngine;

    private String pluginsDirUrl;           // non-null only if the fast road (JSR-75) is usable

    public PluginManager() {
        availablePlugins = new Vector();
        installedCommands = new Hashtable();
        jsEngine = new JSEngine();
        setupStorage();
        seedBuiltinPlugins();
    }

    /** Human-readable diagnostic, surfaced via AIManager's "status" built-in. */
    public String describeBackend() {
        if (pluginsDirUrl != null) {
            return "Plugins: " + installedCommands.size() + " installed, stored on memory card (JSR-75, fast road) at "
                    + pluginsDirUrl + ".";
        }
        return "Plugins: " + installedCommands.size() + " installed, stored in RMS (slow road - no memory card / "
                + "JSR-75 filesystem found).";
    }

    // ---- Built-in plugins (v1.2) ----
    //
    // AIManager's own helpText() has always told users "convert" and "fact"
    // are available "from the Plugins menu" - but every real plugin comes
    // from a network download (install()'s API_URL fetch), so on a phone
    // that has never been online (or whose server is unreachable), those
    // promised commands never actually existed. These two are pure
    // computation with no network dependency, so they're seeded straight
    // into storage the same way a server download would install them -
    // just without needing the server. If the user later uninstalls one, the
    // record (and its "builtin:" file tag) is gone entirely, so it silently
    // comes back next launch - same as any other seed-if-missing command; there
    // is no separate "stay uninstalled forever" tombstone.
    //
    // Self-healing: seedBuiltinIfMissing() also refreshes an *already*
    // installed builtin in place if its stored jsCode has drifted from the
    // current source constant below. Without this, a builtin whose JS was
    // buggy in some earlier build stays buggy forever afterward, even once
    // the source is fixed - seed-once only writes storage the very first
    // time a command name is seen, so every later launch found the command
    // "already installed" and skipped it, silently running the stale broken
    // copy no matter how many times the constant below got fixed. Only ever
    // touches records this method itself created (file == "builtin:<command>"),
    // so a user-installed third-party plugin sharing a command name is never
    // overwritten.
    private void seedBuiltinPlugins() {
        seedBuiltinIfMissing("convert", "Unit Converter", "1.0",
                "Converts length/weight/temperature - e.g. convert 10 km to miles", CONVERT_JS, "tool");
        seedBuiltinIfMissing("fact", "Random Fact", "1.0",
                "Tells a random fun fact", FACT_JS, "tool");
        seedBuiltinIfMissing("imagegen", "Image Generator", "1.0",
                "Draws a procedural offline image - imagegen <width> <height> [rings|grid|bars]",
                IMAGEGEN_JS, "tool");
        seedBuiltinIfMissing("videogen", "Video Frame Generator", "1.0",
                "Type: media - videogen <frame> <totalFrames> [width] [height] [orbit|bounce|wave]",
                VIDEOGEN_JS, "media");
        seedBuiltinIfMissing("get", "HTTP GET", "1.0",
                "Fetches a URL through the CF proxy - get <url>", GET_JS, "tool");
        seedBuiltinIfMissing("post", "HTTP POST", "1.0",
                "POSTs a body to a URL through the CF proxy - post <url> <body>", POST_JS, "tool");
        seedBuiltinIfMissing("search", "Web Search", "1.0",
                "Searches the web (DuckDuckGo lite, via the CF proxy) - search <query>", SEARCH_JS, "tool");
        seedBuiltinIfMissing("scrape", "HTML to JSON Scraper", "1.0",
                "Fetches a page and summarizes it as JSON (title/headings/paragraphs/links) - scrape <url>",
                SCRAPE_JS, "tool");
        seedBuiltinIfMissing("open", "Open Search Result", "1.0",
                "Reads the full page for a numbered result from the last search/news - open <result number>",
                OPEN_JS, "tool");
        seedBuiltinIfMissing("photo", "Photo Viewer", "1.0",
                "Downloads a real image from a URL and shows it as a small in-chat thumbnail - photo <image url>",
                PHOTO_JS, "tool");
        // joke/define/wiki/quote/ip/news/summarize/shorten are deliberately NOT
        // seeded here. get/post/search/scrape above are primitives the app
        // itself depends on, so they're always present with no install step.
        // The eight commands below are real-world use cases built ON TOP of
        // those primitives - ordinary downloadable plugins, shipped as .txt
        // files for the optional plugin server (see joke.txt, define.txt,
        // wiki.txt, quote.txt, ip.txt, news.txt, summarize.txt, shorten.txt),
        // installed the same way as any third-party plugin via the Plugins
        // menu. Keeping them off this seed list is what keeps that distinction
        // real instead of just a comment.
    }

    private void seedBuiltinIfMissing(String command, String name, String version, String description, String jsCode, String type) {
        String key = command.toLowerCase();
        Plugin existing = (Plugin) installedCommands.get(key);
        if (existing != null) {
            boolean isOurs = existing.file != null && existing.file.equals("builtin:" + command);
            boolean changed = existing.jsCode == null || !existing.jsCode.equals(jsCode);
            if (!isOurs || !changed) {
                return; // not ours to touch, or already up to date - leave it alone
            }
            // fall through: it's our own builtin record and its code has drifted
            // from source (e.g. a bug fixed here since it was first seeded) -
            // refresh it in place rather than silently keep running the old copy.
        }
        Plugin p = existing != null ? existing : new Plugin();
        p.command = command;
        p.name = name;
        p.file = "builtin:" + command; // never fetched from the network, just an identifying label
        p.version = version;
        p.author = "Universe AI Team";
        p.description = description;
        p.jsCode = jsCode;
        p.type = type;
        p.installed = true;
        installedCommands.put(key, p);
        if (!saveInstalled(p)) {
            if (existing == null) {
                installedCommands.remove(key);
            }
            return;
        }
        saveType(command, p.type);
    }

    private static final String CONVERT_JS =
        "function execute(input) {\n" +
        "    var s = input.trim();\n" +
        "    if (s.length === 0) {\n" +
        "        return 'Usage: convert <amount> <unit> to <unit>  (e.g. convert 10 km to miles)';\n" +
        "    }\n" +
        "    var i = 0;\n" +
        "    while (i < s.length && ((s.charAt(i) >= '0' && s.charAt(i) <= '9') || s.charAt(i) === '.' || s.charAt(i) === '-')) {\n" +
        "        i = i + 1;\n" +
        "    }\n" +
        "    if (i === 0) {\n" +
        "        return 'Usage: convert <amount> <unit> to <unit>  (e.g. convert 10 km to miles)';\n" +
        "    }\n" +
        "    var amount = parseFloat(s.substring(0, i));\n" +
        "    var rest = s.substring(i).trim();\n" +
        "    var toIdx = rest.indexOf(' to ');\n" +
        "    if (toIdx < 0) {\n" +
        "        return 'Usage: convert <amount> <unit> to <unit>  (e.g. convert 10 km to miles)';\n" +
        "    }\n" +
        "    var fromUnit = rest.substring(0, toIdx).trim().toLowerCase();\n" +
        "    var toUnit = rest.substring(toIdx + 4).trim().toLowerCase();\n" +
        "\n" +
        "    if (isTempUnit(fromUnit) || isTempUnit(toUnit)) {\n" +
        "        return convertTemp(amount, fromUnit, toUnit);\n" +
        "    }\n" +
        "\n" +
        "    var length = {\n" +
        "        m: 1, meter: 1, meters: 1, metre: 1, metres: 1,\n" +
        "        km: 1000, kilometer: 1000, kilometers: 1000,\n" +
        "        cm: 0.01, centimeter: 0.01, centimeters: 0.01,\n" +
        "        mm: 0.001, millimeter: 0.001, millimeters: 0.001,\n" +
        "        mi: 1609.34, mile: 1609.34, miles: 1609.34,\n" +
        "        yd: 0.9144, yard: 0.9144, yards: 0.9144,\n" +
        "        ft: 0.3048, foot: 0.3048, feet: 0.3048,\n" +
        "        'in': 0.0254, inch: 0.0254, inches: 0.0254\n" +
        "    };\n" +
        "    var weight = {\n" +
        "        g: 1, gram: 1, grams: 1,\n" +
        "        kg: 1000, kilogram: 1000, kilograms: 1000,\n" +
        "        mg: 0.001, milligram: 0.001, milligrams: 0.001,\n" +
        "        lb: 453.592, lbs: 453.592, pound: 453.592, pounds: 453.592,\n" +
        "        oz: 28.3495, ounce: 28.3495, ounces: 28.3495\n" +
        "    };\n" +
        "\n" +
        "    var result = tryLinear(length, amount, fromUnit, toUnit);\n" +
        "    if (result !== null) return result;\n" +
        "    result = tryLinear(weight, amount, fromUnit, toUnit);\n" +
        "    if (result !== null) return result;\n" +
        "\n" +
        "    return 'Unknown unit \\'' + fromUnit + '\\' or \\'' + toUnit + '\\'. Try length (km/mi/m/ft/in), weight (kg/lb/g/oz), or temperature (c/f/k).';\n" +
        "}\n" +
        "\n" +
        "function tryLinear(table, amount, fromUnit, toUnit) {\n" +
        "    if (!table[fromUnit] || !table[toUnit]) {\n" +
        "        return null;\n" +
        "    }\n" +
        "    var base = amount * table[fromUnit];\n" +
        "    var out = base / table[toUnit];\n" +
        "    return formatNum(amount) + ' ' + fromUnit + ' = ' + formatNum(out) + ' ' + toUnit;\n" +
        "}\n" +
        "\n" +
        "function isTempUnit(u) {\n" +
        "    return u === 'c' || u === 'celsius' || u === 'f' || u === 'fahrenheit' || u === 'k' || u === 'kelvin';\n" +
        "}\n" +
        "\n" +
        "function convertTemp(amount, fromUnit, toUnit) {\n" +
        "    var f = normalizeTemp(fromUnit);\n" +
        "    var t = normalizeTemp(toUnit);\n" +
        "    if (f === null || t === null) {\n" +
        "        return 'Unrecognized temperature unit - use c, f, or k.';\n" +
        "    }\n" +
        "    var celsius;\n" +
        "    if (f === 'c') { celsius = amount; }\n" +
        "    else if (f === 'f') { celsius = (amount - 32) * 5 / 9; }\n" +
        "    else { celsius = amount - 273.15; }\n" +
        "\n" +
        "    var out;\n" +
        "    if (t === 'c') { out = celsius; }\n" +
        "    else if (t === 'f') { out = celsius * 9 / 5 + 32; }\n" +
        "    else { out = celsius + 273.15; }\n" +
        "\n" +
        "    return formatNum(amount) + ' ' + fromUnit + ' = ' + formatNum(out) + ' ' + toUnit;\n" +
        "}\n" +
        "\n" +
        "function normalizeTemp(u) {\n" +
        "    if (u === 'c' || u === 'celsius') return 'c';\n" +
        "    if (u === 'f' || u === 'fahrenheit') return 'f';\n" +
        "    if (u === 'k' || u === 'kelvin') return 'k';\n" +
        "    return null;\n" +
        "}\n" +
        "\n" +
        "function formatNum(n) {\n" +
        "    var rounded = Math.round(n * 100) / 100;\n" +
        "    return String(rounded);\n" +
        "}\n";

    private static final String FACT_JS =
        "function execute(input) {\n" +
        "    var facts = [\n" +
        "        'Honey never spoils - archaeologists have found 3000-year-old honey in Egyptian tombs that was still edible.',\n" +
        "        'Octopuses have three hearts and blue blood.',\n" +
        "        'A bolt of lightning is hotter than the surface of the sun.',\n" +
        "        'Bananas are berries, but strawberries are not.',\n" +
        "        'The Eiffel Tower can grow taller in summer - metal expands in heat.',\n" +
        "        'A day on Venus is longer than a year on Venus.',\n" +
        "        'Sharks are older than trees - they predate them by tens of millions of years.',\n" +
        "        'Wombats produce cube-shaped droppings.',\n" +
        "        'There are more stars in the observable universe than grains of sand on every beach on Earth.',\n" +
        "        'The shortest war on record lasted about 38 minutes - Britain vs Zanzibar, 1896.',\n" +
        "        'A group of flamingos is called a flamboyance.',\n" +
        "        'Your stomach gets an entirely new lining every three to four days.'\n" +
        "    ];\n" +
        "    var idx = random(0, facts.length);\n" +
        "    return 'Did you know? ' + facts[idx];\n" +
        "}\n";

    // ---- Built-in image/video generator plugins (added on request) ----
    //
    // Both are ordinary JS plugins run through JSEngine like any other -
    // width/height come straight from what the user types, clamped to
    // JSEngine.JSImage's own MAX_DIM (96px) since that cap is a hard CLDC
    // memory/ASCII-sanity limit, not something a plugin script can bypass.
    // videogen follows the project's existing "Type: media" convention
    // (execute reads "<frame> <totalFrames> ...") so ChatScreen's live
    // animation loop (see startAnimation) drives it exactly like any other
    // media plugin - it just also accepts width/height/style as extra
    // tokens after the two it's always called with.

    private static final String IMAGEGEN_JS =
        "function execute(input) {\n" +
        "    var t = input.trim();\n" +
        "    var parts = [];\n" +
        "    if (t.length > 0) parts = t.split(' ');\n" +
        "    var w = 24;\n" +
        "    var h = 24;\n" +
        "    var style = 'rings';\n" +
        "    if (parts.length > 0) w = parseInt(parts[0]);\n" +
        "    if (parts.length > 1) h = parseInt(parts[1]);\n" +
        "    if (parts.length > 2) style = parts[2].toLowerCase();\n" +
        "    if (isNaN(w) || w < 1) w = 24;\n" +
        "    if (isNaN(h) || h < 1) h = 24;\n" +
        "\n" +
        "    var img = newImage(w, h);\n" +
        "    var cx = Math.floor(w / 2);\n" +
        "    var cy = Math.floor(h / 2);\n" +
        "    var maxR = Math.min(cx, cy);\n" +
        "\n" +
        "    if (style === 'grid') {\n" +
        "        img.clear(rgb(18, 18, 20));\n" +
        "        var step = Math.max(2, Math.floor(w / 8));\n" +
        "        var i = 0;\n" +
        "        for (i = 0; i <= w - 1; i = i + step) img.drawLine(i, 0, i, h - 1, rgb(201, 100, 66));\n" +
        "        for (i = 0; i <= h - 1; i = i + step) img.drawLine(0, i, w - 1, i, rgb(201, 100, 66));\n" +
        "    } else if (style === 'bars') {\n" +
        "        img.clear(rgb(14, 14, 16));\n" +
        "        var bars = Math.max(4, Math.floor(w / 4));\n" +
        "        var bw = Math.floor(w / bars);\n" +
        "        var b = 0;\n" +
        "        for (b = 0; b < bars; b = b + 1) {\n" +
        "            var bh = 2 + random(0, h - 2);\n" +
        "            var shade = 60 + random(0, 160);\n" +
        "            var g2 = Math.floor(shade * 0.5);\n" +
        "            var b2 = shade - 40;\n" +
        "            if (b2 < 0) b2 = 0;\n" +
        "            img.fillRect(b * bw, h - bh, bw - 1, bh, rgb(shade, g2, b2));\n" +
        "        }\n" +
        "    } else {\n" +
        "        img.clear(rgb(10, 10, 12));\n" +
        "        var r = maxR;\n" +
        "        for (r = maxR; r > 0; r = r - 3) {\n" +
        "            var frac = r / maxR;\n" +
        "            var cr = Math.floor(201 * frac + 20 * (1 - frac));\n" +
        "            var cg = Math.floor(100 * frac + 20 * (1 - frac));\n" +
        "            var cb = Math.floor(66 * frac + 30 * (1 - frac));\n" +
        "            img.fillCircle(cx, cy, r, rgb(cr, cg, cb));\n" +
        "        }\n" +
        "    }\n" +
        "    return img;\n" +
        "}\n";

    private static final String VIDEOGEN_JS =
        "function execute(input) {\n" +
        "    var t = input.trim();\n" +
        "    var parts = [];\n" +
        "    if (t.length > 0) parts = t.split(' ');\n" +
        "    var frame = 0;\n" +
        "    var total = 30;\n" +
        "    var w = 24;\n" +
        "    var h = 24;\n" +
        "    var style = 'orbit';\n" +
        "    if (parts.length > 0) frame = parseInt(parts[0]);\n" +
        "    if (parts.length > 1) total = parseInt(parts[1]);\n" +
        "    if (parts.length > 2) w = parseInt(parts[2]);\n" +
        "    if (parts.length > 3) h = parseInt(parts[3]);\n" +
        "    if (parts.length > 4) style = parts[4].toLowerCase();\n" +
        "    if (isNaN(frame) || frame < 0) frame = 0;\n" +
        "    if (isNaN(total) || total < 1) total = 30;\n" +
        "    if (isNaN(w) || w < 4) w = 24;\n" +
        "    if (isNaN(h) || h < 4) h = 24;\n" +
        "\n" +
        "    var img = newImage(w, h);\n" +
        "    img.clear(rgb(10, 10, 12));\n" +
        "    var cx = Math.floor(w / 2);\n" +
        "    var cy = Math.floor(h / 2);\n" +
        "    var progress = frame / total;\n" +
        "    var angle = progress * (Math.PI * 2);\n" +
        "\n" +
        "    if (style === 'bounce') {\n" +
        "        var bt = progress * 2;\n" +
        "        if (bt > 1) bt = 2 - bt;\n" +
        "        var by = Math.floor(2 + bt * (h - 4));\n" +
        "        img.drawLine(0, h - 2, w - 1, h - 2, rgb(60, 60, 64));\n" +
        "        img.fillCircle(cx, by, 2, rgb(201, 100, 66));\n" +
        "    } else if (style === 'wave') {\n" +
        "        var x = 0;\n" +
        "        for (x = 0; x < w; x = x + 1) {\n" +
        "            var phase = (x / w) * (Math.PI * 2) + angle;\n" +
        "            var wy = Math.floor(cy + Math.sin(phase) * (cy - 2));\n" +
        "            img.setPixel(x, wy, rgb(201, 100, 66));\n" +
        "        }\n" +
        "    } else {\n" +
        "        var r = Math.min(cx, cy) - 2;\n" +
        "        if (r < 1) r = 1;\n" +
        "        var px = Math.floor(cx + Math.cos(angle) * r);\n" +
        "        var py = Math.floor(cy + Math.sin(angle) * r);\n" +
        "        img.drawLine(cx, cy, px, py, rgb(80, 40, 30));\n" +
        "        img.fillCircle(px, py, 2, rgb(201, 100, 66));\n" +
        "        img.fillCircle(cx, cy, 1, rgb(150, 150, 150));\n" +
        "    }\n" +
        "    return img;\n" +
        "}\n";

    // ---- Built-in networking plugins (added on request) ----
    //
    // All four are thin JS wrappers around JSEngine's own get()/post()/
    // search()/scrape() globals (see JSEngine.callBuiltinFunction), which in
    // turn go through HttpHelper - and therefore always through the CF proxy
    // (cf-proxy.ndukadavid70.workers.dev) for get/post/scrape, and through
    // that same proxy for the DuckDuckGo lite fetch inside search(). Output
    // is capped so a huge response can't flood the chat bubble or the heap.

    private static final String GET_JS =
        "function execute(input) {\n" +
        "    var url = input.trim();\n" +
        "    if (url.length === 0) return 'Usage: get <url>';\n" +
        "    var body = get(url);\n" +
        "    if (body.length === 0) return 'GET failed or empty response.';\n" +
        "    var max = 600;\n" +
        "    if (body.length > max) return body.substring(0, max) + '\\n...[truncated, ' + body.length + ' bytes total]';\n" +
        "    return body;\n" +
        "}\n";

    private static final String POST_JS =
        "function execute(input) {\n" +
        "    var t = input.trim();\n" +
        "    if (t.length === 0) return 'Usage: post <url> <body>';\n" +
        "    var sp = t.indexOf(' ');\n" +
        "    var url = t;\n" +
        "    var body = '';\n" +
        "    if (sp >= 0) {\n" +
        "        url = t.substring(0, sp);\n" +
        "        body = t.substring(sp + 1);\n" +
        "    }\n" +
        "    var resp = post(url, body);\n" +
        "    if (resp.length === 0) return 'POST failed or empty response.';\n" +
        "    var max = 600;\n" +
        "    if (resp.length > max) return resp.substring(0, max) + '\\n...[truncated, ' + resp.length + ' bytes total]';\n" +
        "    return resp;\n" +
        "}\n";

    private static final String SEARCH_JS =
        "function execute(input) {\n" +
        "    var q = input.trim();\n" +
        "    if (q.length === 0) return 'Usage: search <query>';\n" +
        "    var data = JSON.parse(search(q));\n" +
        "    if (data.error) return 'Search failed: ' + data.error;\n" +
        "    if (!data.results || data.results.length === 0) return 'No results for \"' + q + '\".';\n" +
        "    remember('last_results', JSON.stringify(data.results));\n" +
        "    var out = 'Results for \"' + q + '\":\\n';\n" +
        "    var i = 0;\n" +
        "    var n = data.results.length;\n" +
        "    for (i = 0; i < n; i = i + 1) {\n" +
        "        var r = data.results[i];\n" +
        "        out = out + (i + 1) + '. ' + r.title + '\\n   ' + r.url + '\\n';\n" +
        "    }\n" +
        "    out = out + '\\nType \\'open <n>\\' to read the full page.';\n" +
        "    return out;\n" +
        "}\n";

    private static final String SCRAPE_JS =
        "function execute(input) {\n" +
        "    var url = input.trim();\n" +
        "    if (url.length === 0) return 'Usage: scrape <url>';\n" +
        "    var data = JSON.parse(scrape(url));\n" +
        "    if (data.error) return 'Scrape failed: ' + data.error;\n" +
        "    var out = 'Title: ' + data.title + '\\n';\n" +
        "    var hCount = data.headings ? data.headings.length : 0;\n" +
        "    var pCount = data.paragraphs ? data.paragraphs.length : 0;\n" +
        "    var lCount = data.links ? data.links.length : 0;\n" +
        "    out = out + hCount + ' heading(s), ' + pCount + ' paragraph(s), ' + lCount + ' link(s)\\n';\n" +
        "    var shown = pCount;\n" +
        "    if (shown > 2) shown = 2;\n" +
        "    var i = 0;\n" +
        "    for (i = 0; i < shown; i = i + 1) {\n" +
        "        out = out + '- ' + data.paragraphs[i] + '\\n';\n" +
        "    }\n" +
        "    return out;\n" +
        "}\n";

    private static final String OPEN_JS =
        "function execute(input) {\n" +
        "    var n = parseInt(input.trim(), 10);\n" +
        "    if (!n || n < 1) return 'Usage: open <result number> - run search or news first, then open 2';\n" +
        "    var raw = recall('last_results');\n" +
        "    if (!raw || raw.length === 0) return 'No recent search results to open - run search or news first.';\n" +
        "    var results = JSON.parse(raw);\n" +
        "    if (n > results.length) return 'Only ' + results.length + ' result(s) available - try a lower number.';\n" +
        "    var r = results[n - 1];\n" +
        "    var data = JSON.parse(scrape(r.url));\n" +
        "    if (data.error) return 'Could not read that page: ' + data.error;\n" +
        "    var out = (data.title && data.title.length > 0 ? data.title : r.title) + '\\n' + r.url + '\\n';\n" +
        "    var pCount = data.paragraphs ? data.paragraphs.length : 0;\n" +
        "    if (pCount === 0) return out + '(no readable paragraph text found on this page)';\n" +
        "    var shown = pCount;\n" +
        "    if (shown > 4) shown = 4;\n" +
        "    var i = 0;\n" +
        "    for (i = 0; i < shown; i = i + 1) {\n" +
        "        out = out + '\\n' + data.paragraphs[i];\n" +
        "    }\n" +
        "    return out;\n" +
        "}\n";

    private static final String PHOTO_JS =
        "function execute(input) {\n" +
        "    var url = input.trim();\n" +
        "    if (url.length === 0) return 'Usage: photo <image url>';\n" +
        "    var img = fetchImage(url);\n" +
        "    if (!img) return 'Could not load that image - fetch failed, it was too large, or the format is not supported.';\n" +
        "    return img;\n" +
        "}\n";
    // joke/define/wiki/quote/ip/news/summarize/shorten no longer have JS
    // constants here - their source now lives only in the standalone .txt
    // plugin files (joke.txt, define.txt, wiki.txt, quote.txt, ip.txt,
    // news.txt, summarize.txt, shorten.txt) meant for the optional plugin
    // server, uploaded and installed exactly like weather.txt already was.

    private void setupStorage() {
        String root = FileStore.findWritableRoot();
        if (root == null) {
            pluginsDirUrl = null;
            loadInstalledFromRMS();
            return;
        }
        try {
            String parentUrl = root + "UniverseAI/";
            FileStore.ensureDir(parentUrl); // parent must exist before its "Plugins" subdirectory can
            String dirUrl = root + FAST_DIR;
            FileStore.ensureDir(dirUrl);
            pluginsDirUrl = dirUrl;
            loadInstalledFromFast();
            migrateRmsIntoFastIfNeeded();
        } catch (Exception e) {
            // JSR-75 looked available but failed in practice - degrade to RMS
            pluginsDirUrl = null;
            loadInstalledFromRMS();
        }
    }

    /** One-time move of any plugins previously stored via the slow road onto the fast road, then clears RMS. */
    private void migrateRmsIntoFastIfNeeded() {
        Vector rmsRecords = Storage.loadAllValues(STORE_PLUGINS);
        if (rmsRecords.size() == 0) {
            return; // nothing to migrate
        }
        boolean migratedAny = false;
        for (int i = 0; i < rmsRecords.size(); i++) {
            String rec = (String) rmsRecords.elementAt(i);
            Plugin p = parseRecord(rec);
            if (p == null) {
                continue;
            }
            if (!installedCommands.containsKey(p.command.toLowerCase())) {
                try {
                    writeFastRoadFile(p);
                    installedCommands.put(p.command.toLowerCase(), p);
                    migratedAny = true;
                } catch (Exception e) {
                    // leave this one in RMS rather than lose it - don't clear the store below
                    return;
                }
            }
        }
        if (migratedAny) {
            Storage.deleteAll(STORE_PLUGINS);
        }
    }

    public boolean refresh() {
        // api.php?action=list returns plain text, one plugin per line:
        // filename|name|type|command|description
        String listText = HttpHelper.get(API_URL + "?action=list");
        if (listText == null) {
            return false;
        }
        availablePlugins = parsePluginList(listText);
        return true;
    }

    public Vector getAvailablePlugins() {
        return availablePlugins;
    }

    public Vector getInstalledPlugins() {
        Vector v = new Vector();
        Enumeration en = installedCommands.elements();
        while (en.hasMoreElements()) {
            v.addElement(en.nextElement());
        }
        return v;
    }

    public boolean isInstalled(String command) {
        return installedCommands.containsKey(command.toLowerCase());
    }

    public Plugin getPlugin(String command) {
        return (Plugin) installedCommands.get(command.toLowerCase());
    }

    /**
     * True for any installed "Type: media" plugin - the shared convention (see
     * Plugin.type's javadoc) that lets ChatScreen drive it as a live animation
     * by calling it repeatedly with "<frame> <totalFrames>", instead of it only
     * ever showing a single static frame. Works for any plugin declaring this
     * type, present or future - not special-cased to any one command name.
     *
     * type comes from the side-table (see getType()/saveType()), which is only
     * populated on install(). A plugin installed before that existed - or one
     * whose reinstall silently failed offline - would have type == null forever
     * and never animate even though its Type: header genuinely says "media".
     * So as a fallback with no reinstall/network required, also recognize the
     * documented calling convention itself straight from the already-persisted
     * description ("Usage: <command> <frame> [totalFrames]") - the exact
     * convention this project's own Video Frame Generator plugin declares.
     */
    public boolean isAnimatable(String command) {
        Plugin p = getPlugin(command);
        if (p == null) {
            return false;
        }
        if (p.type != null && p.type.equalsIgnoreCase("media")) {
            return true;
        }
        if (p.description != null) {
            String d = p.description.toLowerCase();
            if (d.indexOf("<frame>") >= 0 && d.indexOf("totalframes") >= 0) {
                return true;
            }
        }
        return false;
    }

    // ---- Version checking ----

    /**
     * Looks up the current server-side version of an installed plugin and stashes
     * it on p.latestVersion for display, returning it too for convenience. This
     * deliberately does NOT ride along with refresh()/parsePluginList(): the list
     * endpoint's line format (filename|name|type|command|description) is
     * pipe-delimited and description is free text that can itself contain '|'
     * (see the record-format note above toRecord()) - adding a 6th positional
     * field there would be ambiguous without a server-side change this project
     * doesn't control. Reusing the existing download endpoint instead costs one
     * HTTP round trip per installed plugin, which is why this is a separate,
     * user-triggered action ("check for updates") rather than automatic on every
     * plugin list refresh.
     */
    public String checkForUpdate(Plugin installed) {
        if (installed.file == null || installed.file.length() == 0) {
            return null;
        }
        String content = HttpHelper.get(API_URL + "?action=download&file=" + StringUtil.urlEncode(installed.file));
        if (content == null) {
            return null;
        }
        Hashtable meta = parsePluginFile(content);
        String v = (String) meta.get("version");
        installed.latestVersion = v;
        return v;
    }

    /** Checks every installed plugin; returns how many have a newer version available. */
    public int checkAllForUpdates() {
        int count = 0;
        Enumeration en = installedCommands.elements();
        while (en.hasMoreElements()) {
            Plugin p = (Plugin) en.nextElement();
            checkForUpdate(p);
            if (p.updateAvailable()) {
                count++;
            }
        }
        return count;
    }

    /** Re-downloads and reinstalls a plugin in place - same mechanics as a fresh
     * install(), just called out separately so callers (PluginScreen) can use
     * upgrade-specific wording/UI rather than reusing the toggle-install flow. */
    public boolean upgrade(Plugin p) {
        boolean ok = install(p);
        if (ok) {
            p.latestVersion = null; // consumed - re-check later if needed
        }
        return ok;
    }

    // ---- Install / uninstall ----

    public boolean install(Plugin p) {
        String content = HttpHelper.get(API_URL + "?action=download&file=" + StringUtil.urlEncode(p.file));
        if (content == null) {
            return false;
        }
        Hashtable meta = parsePluginFile(content);
        String cmd = (String) meta.get("command");
        if (cmd == null) {
            cmd = p.command;
        }
        String code = (String) meta.get("__code__");
        if (code == null || code.trim().length() == 0) {
            return false; // not a valid JS plugin - refuse to install something we can't run
        }

        p.command = cmd;
        p.jsCode = code;
        if (meta.get("pluginname") != null) {
            p.name = (String) meta.get("pluginname");
        }
        if (meta.get("version") != null) {
            p.version = (String) meta.get("version");
        }
        if (meta.get("author") != null) {
            p.author = (String) meta.get("author");
        }
        if (meta.get("description") != null) {
            p.description = (String) meta.get("description");
        }
        if (meta.get("type") != null) {
            p.type = (String) meta.get("type");
        }
        if (meta.get("depends") != null) {
            p.depends = (String) meta.get("depends");
        }
        p.installed = true;
        // Add to the in-memory map *before* persisting: saveInstalled()'s RMS
        // fallback path rewrites the whole store from installedCommands, so if
        // p isn't in there yet, a fast-road failure would silently drop this
        // plugin instead of falling back to RMS for it.
        installedCommands.put(cmd.toLowerCase(), p);
        if (!saveInstalled(p)) {
            installedCommands.remove(cmd.toLowerCase()); // roll back - genuinely failed on both roads
            return false;
        }
        saveType(cmd, p.type); // side-table, see the "type" side-table section below
        return true;
    }

    /** Depth guard against a dependency cycle (A depends on B depends on A) - five
     * levels is far more than any real plugin chain should ever need. */
    private static final int MAX_DEPENDS_DEPTH = 5;

    /**
     * Installs p, then recursively installs anything it declares via a "Depends:"
     * header (see Plugin.depends) that isn't already installed - so dropping a new
     * plugin .txt on the server with "Depends: wiki, quote" is enough for the
     * installer to pull those in automatically instead of the user hitting a
     * runtime "command not found" the first time the plugin's code calls them.
     * A dependency that can't be found on the server doesn't fail the whole
     * install - the requesting plugin was still downloaded successfully, it just
     * might not work correctly until that dependency exists; the returned message
     * says so explicitly rather than silently leaving it broken.
     */
    public String installWithDependencies(Plugin p) {
        return installWithDependencies(p, new Vector(), 0);
    }

    private String installWithDependencies(Plugin p, Vector installingNow, int depth) {
        if (depth > MAX_DEPENDS_DEPTH) {
            return p.name + ": dependency chain too deep (possible cycle) - stopped resolving further.";
        }
        boolean ok = install(p);
        if (!ok) {
            return p.name + " failed to install - check connection.";
        }
        installingNow.addElement(p.command.toLowerCase());

        StringBuffer msg = new StringBuffer(p.name + " installed.");
        if (p.depends != null && p.depends.trim().length() > 0) {
            Vector depCmds = StringUtil.split(p.depends, ',');
            for (int i = 0; i < depCmds.size(); i++) {
                String depCmd = ((String) depCmds.elementAt(i)).trim().toLowerCase();
                if (depCmd.length() == 0 || isInstalled(depCmd) || installingNow.contains(depCmd)) {
                    continue; // already have it, or already being installed earlier in this same chain
                }
                Plugin depPlugin = findAvailable(depCmd);
                if (depPlugin == null) {
                    msg.append(" Warning: dependency \"" + depCmd + "\" not found on server - " + p.name + " may not work correctly.");
                    continue;
                }
                msg.append(' ').append(installWithDependencies(depPlugin, installingNow, depth + 1));
            }
        }
        return msg.toString();
    }

    /** Looks up a Plugin by command name from the last-fetched server list,
     * fetching that list first if it hasn't been loaded yet this session. */
    private Plugin findAvailable(String command) {
        if (availablePlugins == null) {
            refresh();
        }
        if (availablePlugins != null) {
            for (int i = 0; i < availablePlugins.size(); i++) {
                Plugin cand = (Plugin) availablePlugins.elementAt(i);
                if (cand.command.equalsIgnoreCase(command)) {
                    return cand;
                }
            }
        }
        return null;
    }

    public void uninstall(Plugin p) {
        installedCommands.remove(p.command.toLowerCase());
        p.installed = false;
        removeInstalled(p);
    }

    /** Writes one plugin to whichever road is active. Returns false only if a genuine storage failure occurred. */
    private boolean saveInstalled(Plugin p) {
        if (pluginsDirUrl != null) {
            try {
                writeFastRoadFile(p);
                return true;
            } catch (Exception e) {
                // fast road failed at the moment of writing (e.g. card removed mid-session) -
                // fall back to RMS for this plugin rather than losing the install entirely
                pluginsDirUrl = null;
            }
        }
        saveAllInstalledToRMS();
        return true;
    }

    private void removeInstalled(Plugin p) {
        if (pluginsDirUrl != null) {
            try {
                FileStore.deleteFile(pluginsDirUrl + fastFileName(p.command));
                return;
            } catch (Exception e) {
                // fall through to RMS cleanup below just in case this command was ever persisted there
            }
        }
        saveAllInstalledToRMS();
    }

    // ---- Plugin .txt parsing: metadata lines + a Code: section that is real JS ----

    private Hashtable parsePluginFile(String content) {
        Hashtable map = new Hashtable();
        Vector lines = StringUtil.split(content, '\n');
        StringBuffer code = new StringBuffer();
        boolean inCode = false;

        for (int i = 0; i < lines.size(); i++) {
            String rawLine = (String) lines.elementAt(i);
            // strip a single trailing \r left over from CRLF-style files
            if (rawLine.endsWith("\r")) {
                rawLine = rawLine.substring(0, rawLine.length() - 1);
            }

            if (!inCode) {
                String trimmed = rawLine.trim();
                if (trimmed.length() == 0) {
                    continue;
                }
                if (StringUtil.startsWithIgnoreCase(trimmed, "Code:")) {
                    inCode = true;
                    // allow code on the same line as "Code:" (rare, but be safe)
                    String rest = trimmed.substring(5).trim();
                    if (rest.length() > 0) {
                        code.append(rest).append('\n');
                    }
                    continue;
                }
                int colon = trimmed.indexOf(':');
                if (colon > 0) {
                    String key = trimmed.substring(0, colon).trim().toLowerCase();
                    String value = trimmed.substring(colon + 1).trim();
                    map.put(key, value);
                }
            } else {
                code.append(rawLine).append('\n');
            }
        }

        if (code.length() > 0) {
            map.put("__code__", code.toString());
        }
        return map;
    }

    // ---- api.php?action=list parsing: "filename|name|type|command|description" per line ----

    private Vector parsePluginList(String listText) {
        Vector result = new Vector();
        Vector lines = StringUtil.split(listText.trim(), '\n');
        for (int i = 0; i < lines.size(); i++) {
            String line = ((String) lines.elementAt(i)).trim();
            if (line.length() == 0 || StringUtil.startsWithIgnoreCase(line, "ERROR")) {
                continue;
            }
            Vector parts = StringUtil.split(line, '|');
            if (parts.size() < 5) {
                continue;
            }
            Plugin p = new Plugin();
            p.file = (String) parts.elementAt(0);
            p.name = (String) parts.elementAt(1);
            p.type = (String) parts.elementAt(2); // "tool"/"media"/"smart" - drives category filter in PluginScreen
            p.command = (String) parts.elementAt(3);
            p.description = (String) parts.elementAt(4);
            p.installed = installedCommands.containsKey(p.command.toLowerCase());
            if (p.installed) {
                Plugin already = (Plugin) installedCommands.get(p.command.toLowerCase());
                p.jsCode = already.jsCode;
            }
            result.addElement(p);
        }
        return result;
    }

    // ---- Record format shared by both roads ----
    // command|name|file|version|author|description|jsCode
    // jsCode is always the LAST field and is read as "everything after the 6th pipe" so
    // that '|' characters inside the JavaScript itself (very common: a||b, regex
    // alternation like /calculate|math|solve/, or logical-OR "||" as in this very
    // project's own Video Frame Generator plugin) never corrupt parsing. On the
    // fast road jsCode may also contain raw newlines (each plugin has its own
    // file, so there's no risk of one plugin's newline swallowing the next
    // plugin's record, unlike the RMS tier where one line == one record).
    //
    // "type" (media/tool/etc) is deliberately NOT a field in this record. An
    // earlier version of this file tried adding an 8th field for it and detected
    // old-vs-new format by field count - that's unsafe: jsCode containing '|'
    // (exactly what this project's own plugin does, via "||") makes field count
    // ambiguous, and a wrong guess truncates jsCode mid-token. See getType()/
    // saveType() below for where "type" actually lives instead.

    private String toRecord(Plugin p) {
        return p.command + "|" + p.name + "|" + p.file + "|" + p.version + "|" + p.author + "|"
                + p.description + "|" + (p.jsCode != null ? p.jsCode : "");
    }

    private Plugin parseRecord(String rec) {
        Vector parts = splitLimited(rec, '|', 7);
        if (parts.size() < 7) {
            return null;
        }
        Plugin p = new Plugin();
        p.command = (String) parts.elementAt(0);
        p.name = (String) parts.elementAt(1);
        p.file = (String) parts.elementAt(2);
        p.version = (String) parts.elementAt(3);
        p.author = (String) parts.elementAt(4);
        p.description = (String) parts.elementAt(5);
        p.jsCode = (String) parts.elementAt(6);
        p.installed = true;
        p.type = getType(p.command);
        return p;
    }

    // ---- "type" side-table: independent of the jsCode record, so it can never
    // interact with '|' characters inside plugin JavaScript. Tiny (one short
    // string per installed plugin) so plain RMS is fine here regardless of which
    // road (fast/slow) the jsCode itself is stored on. ----

    private static final String STORE_PLUGIN_TYPES = "plugin_types";

    private String getType(String command) {
        return Storage.loadString(STORE_PLUGIN_TYPES, command.toLowerCase());
    }

    private void saveType(String command, String type) {
        if (type != null && type.length() > 0) {
            Storage.saveString(STORE_PLUGIN_TYPES, command.toLowerCase(), type);
        }
    }

    /** Splits s by delim into at most maxParts pieces; the final piece keeps any remaining delimiters intact. */
    private static Vector splitLimited(String s, char delim, int maxParts) {
        Vector out = new Vector();
        int start = 0;
        for (int i = 0; i < maxParts - 1; i++) {
            int idx = s.indexOf(delim, start);
            if (idx < 0) {
                out.addElement(s.substring(start));
                return out;
            }
            out.addElement(s.substring(start, idx));
            start = idx + 1;
        }
        out.addElement(s.substring(start));
        return out;
    }

    // ---- Fast road (JSR-75): one file per installed plugin ----

    private void writeFastRoadFile(Plugin p) throws Exception {
        FileStore.writeAll(pluginsDirUrl + fastFileName(p.command), toRecord(p));
    }

    private void loadInstalledFromFast() {
        try {
            Vector files = FileStore.listFiles(pluginsDirUrl);
            for (int i = 0; i < files.size(); i++) {
                String filename = (String) files.elementAt(i);
                if (!StringUtil.endsWithIgnoreCase(filename, FAST_EXT)) {
                    continue;
                }
                try {
                    String content = FileStore.readAll(pluginsDirUrl + filename);
                    if (content == null) {
                        continue;
                    }
                    Plugin p = parseRecord(content);
                    if (p != null) {
                        installedCommands.put(p.command.toLowerCase(), p);
                    }
                } catch (Exception inner) {
                    // one corrupt/unreadable plugin file shouldn't block loading the rest
                }
            }
        } catch (Exception e) {
            // listing failed (card pulled mid-scan, etc.) - whatever loaded before this stands
        }
    }

    /** Sanitizes a command name into a safe filename - letters/digits only, everything else dropped. */
    private String fastFileName(String command) {
        StringBuffer sb = new StringBuffer();
        String lower = command.toLowerCase();
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            }
        }
        if (sb.length() == 0) {
            sb.append("plugin");
        }
        return sb.toString() + FAST_EXT;
    }

    // ---- Slow road (RMS): whole-store rewrite, unchanged behavior from before ----

    private void saveAllInstalledToRMS() {
        Storage.deleteAll(STORE_PLUGINS);
        Enumeration en = installedCommands.elements();
        while (en.hasMoreElements()) {
            Plugin p = (Plugin) en.nextElement();
            Storage.appendRecord(STORE_PLUGINS, toRecord(p));
        }
    }

    private void loadInstalledFromRMS() {
        Vector records = Storage.loadAllValues(STORE_PLUGINS);
        for (int i = 0; i < records.size(); i++) {
            Plugin p = parseRecord((String) records.elementAt(i));
            if (p != null) {
                installedCommands.put(p.command.toLowerCase(), p);
            }
        }
    }

    // ---- Execution: run the plugin's real JavaScript through JSEngine ----

    public AIResult execute(String command, String args) {
        command = command.toLowerCase();
        Plugin p = (Plugin) installedCommands.get(command);
        if (p == null) {
            return null;
        }
        String source = "plugin:" + command;
        if (p.jsCode == null || p.jsCode.trim().length() == 0) {
            return new AIResult("[" + p.name + "] This plugin has no executable code installed.", source);
        }
        try {
            Object result = jsEngine.run(p.jsCode, args == null ? "" : args);
            if (result instanceof JSEngine.JSImage) {
                JSEngine.JSImage img = (JSEngine.JSImage) result;
                String encoded = ImageCodec.encode(img);
                // A plugin can set img.caption to attach real text (e.g. an article
                // summary) alongside the image; otherwise fall back to the old
                // hardcoded "[pluginName]" bubble label.
                String caption = (img.caption != null && img.caption.length() > 0)
                        ? img.caption : "[" + p.name + "]";
                return new AIResult(caption, ImageCodec.toImage(img), encoded, source);
            }
            return new AIResult("[" + p.name + "] " + JSEngine.toStr(result), source);
        } catch (JSEngine.JSError je) {
            return new AIResult("[" + p.name + "] Script error: " + je.getMessage(), source);
        } catch (RuntimeException re) {
            return new AIResult("[" + p.name + "] Script error: " + (re.getMessage() != null ? re.getMessage() : re.toString()), source);
        }
    }
}