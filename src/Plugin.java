package com.universeai;

/**
 * Plugin - metadata + JavaScript source for one downloadable command.
 *
 * jsCode is the literal text of the Code: section from the plugin's .txt file.
 * It is interpreted at runtime by JSEngine - nothing here is hardcoded Java logic.
 * This is the "modding" model: dropping in a new .txt file on the server (with its
 * own execute(input) function) adds a real new command with zero app updates.
 */
public class Plugin {
    public String name;
    public String command;
    public String file;
    public String version;
    public String author;
    public String description;
    public String jsCode;      // raw JavaScript from the Code: section
    public boolean installed;

    /**
     * Version string most recently seen on the server for this (installed) plugin -
     * null until checkForUpdate()/checkAllForUpdates() has actually looked. Not
     * persisted: it's a point-in-time answer to "is there something newer right
     * now", not a fact about the plugin itself, so it's re-derived each session.
     */
    public String latestVersion;

    /** True once latestVersion has been fetched and is a newer version than `version`. */
    public boolean updateAvailable() {
        return latestVersion != null && VersionUtil.isNewer(latestVersion, version);
    }

    /**
     * From the plugin file's "Type:" header (e.g. "media", "tool", "smart").
     * Plugins of type "media" follow a shared calling convention -
     * execute(input) reads "<frame> <totalFrames>" and returns one JSImage -
     * which lets ChatScreen auto-animate them (see PluginManager.isAnimatable).
     * Any future "Type: media" plugin gets animation for free, no app changes.
     */
    public String type;

    /** From an optional "Depends: cmd1, cmd2" header line - comma-separated command
     * names this plugin needs to actually work. Resolved and auto-installed by
     * PluginManager.installWithDependencies() before/around installing this plugin
     * itself. Null/empty means no declared dependencies. */
    public String depends;
}
