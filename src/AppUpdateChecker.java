package com.universeai;

import java.util.Vector;
import javax.microedition.midlet.MIDlet;

/**
 * Checks the installed app's own version against the latest Universe AI
 * build published on the server, using the same dotted-version comparator
 * (VersionUtil) already trusted for plugin update checks - this is not a
 * chat-model guess, it's a real network call compared against a real number.
 *
 * Fails closed: if the network call doesn't come back with something we can
 * parse, checked=false is returned rather than reporting either "up to date"
 * or "update available" - callers should say "couldn't check" in that case,
 * never assume a status the app didn't actually verify.
 */
public class AppUpdateChecker {

    /** Same host/API the plugin system already uses - see PluginManager.API_URL. */
    private static final String API_URL = PluginManager.API_URL;

    /** Only used if the JAD/manifest doesn't expose MIDlet-Version (e.g. running unpackaged during dev). */
    private static final String FALLBACK_VERSION = "1.0.0";

    public static class UpdateResult {
        /** False if the network call itself failed or came back unparsable - see class doc. */
        public boolean checked;
        public boolean updateAvailable;
        public String currentVersion;
        public String latestVersion;
        public String downloadFilename;
        public long sizeBytes = -1;
        public String uploadedDate = "";
        public String changelog = "";
    }

    /**
     * This build's own version. MIDlet-Version from the JAD is the source of
     * truth once packaged/signed - it's set once at build time and can't be
     * spoofed by anything running inside the MIDlet itself.
     */
    public static String currentVersion(MIDlet m) {
        try {
            if (m != null) {
                String v = m.getAppProperty("MIDlet-Version");
                if (v != null && v.trim().length() > 0) {
                    return v.trim();
                }
            }
        } catch (Exception e) {
            // fall through to the dev-time fallback below
        }
        return FALLBACK_VERSION;
    }

    /**
     * Hits api.php?action=app_latest and compares the result against
     * currentVersion(m). Response format is deliberately changelog-last:
     * "version|filename|size|uploaded|changelog" - so a stray '|' typed into
     * a changelog can't shift the size/uploaded fields out of place; only the
     * changelog text itself would run on past where a strict split expects it,
     * which is why changelog is reassembled from index 4 onward rather than
     * taken as a single split segment.
     */
    public static UpdateResult check(MIDlet m) {
        UpdateResult r = new UpdateResult();
        r.currentVersion = currentVersion(m);

        String resp = HttpHelper.get(API_URL + "?action=app_latest");
        if (resp == null) {
            r.checked = false;
            return r;
        }
        resp = resp.trim();
        if (resp.length() == 0 || resp.startsWith("ERROR")) {
            r.checked = false;
            return r;
        }

        Vector parts = StringUtil.split(resp, '|');
        if (parts.size() < 2) {
            r.checked = false;
            return r;
        }

        r.checked = true;
        r.latestVersion = ((String) parts.elementAt(0)).trim();
        r.downloadFilename = ((String) parts.elementAt(1)).trim();
        if (parts.size() > 2) {
            try {
                r.sizeBytes = Long.parseLong(((String) parts.elementAt(2)).trim());
            } catch (Exception e) {
                r.sizeBytes = -1;
            }
        }
        if (parts.size() > 3) {
            r.uploadedDate = ((String) parts.elementAt(3)).trim();
        }
        if (parts.size() > 4) {
            StringBuffer cl = new StringBuffer();
            for (int i = 4; i < parts.size(); i++) {
                if (i > 4) {
                    cl.append('|');
                }
                cl.append((String) parts.elementAt(i));
            }
            r.changelog = cl.toString().trim();
        }

        r.updateAvailable = VersionUtil.isNewer(r.latestVersion, r.currentVersion);
        return r;
    }

    /**
     * Splits a raw changelog string into individual feature lines. Features are
     * ';'-separated by api.php (each newline in the admin upload form becomes a
     * ';'), so this is shared by UpdateScreen's on-device bullet list and the
     * chat-facing describe() text below - one place that knows the format.
     * Empty segments (blank lines, trailing ';') are dropped.
     */
    public static Vector featureList(String changelog) {
        Vector out = new Vector();
        if (changelog == null || changelog.trim().length() == 0) {
            return out;
        }
        Vector parts = StringUtil.split(changelog, ';');
        for (int i = 0; i < parts.size(); i++) {
            String s = ((String) parts.elementAt(i)).trim();
            if (s.length() > 0) {
                out.addElement(s);
            }
        }
        return out;
    }

    /** Builds the api.php?action=app_download URL for a given filename - shared by the chat-facing
     * describe() text and UpdateScreen's actual download, so both agree on exactly one place that
     * knows the URL shape. */
    public static String downloadUrl(String filename) {
        return API_URL + "?action=app_download&file=" + StringUtil.urlEncode(filename);
    }

    /**
     * Formats an UpdateResult into the chat-facing message the "update" command
     * shows. Deliberately upbeat rather than a flat technical changelog dump -
     * this is the moment to make updating sound worth doing, not a chore -
     * but every line is still a real fact (real version numbers, the admin's
     * own changelog text, a real size), never an invented reason to update.
     * ASCII only, no unicode bullets/emoji: this text also renders in
     * BubbleList's on-device Canvas font, which can't be assumed to have
     * glyph coverage beyond ASCII on older feature phones.
     */
    public static String describe(UpdateResult r) {
        if (!r.checked) {
            return "Couldn't reach the update server to check - try again when you have a connection.";
        }
        if (!r.updateAvailable) {
            return "You're already up to date, running " + r.currentVersion + ". Nice.";
        }
        StringBuffer sb = new StringBuffer();
        sb.append("There's a new build ready: ").append(r.currentVersion).append(" -> ").append(r.latestVersion).append("\n");
        Vector features = featureList(r.changelog);
        if (features.size() > 0) {
            sb.append("Here's what you'll get:\n");
            for (int i = 0; i < features.size(); i++) {
                sb.append("- ").append((String) features.elementAt(i)).append("\n");
            }
        }
        if (r.sizeBytes >= 0) {
            sb.append("Just ").append(r.sizeBytes / 1024).append("KB to grab.\n");
        }
        sb.append("Opening the download screen now - worth the minute it takes.");
        return sb.toString();
    }
}
