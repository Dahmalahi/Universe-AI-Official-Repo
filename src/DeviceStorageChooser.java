package com.universeai;

/**
 * Persists the user's explicit choice of which JSR-75 filesystem root (if any)
 * Universe AI should use for its "fast road" storage (see FileStore's class
 * comment, and KnowledgeBase/PluginManager which are the actual consumers).
 *
 * Set once by StoragePickerScreen - shown automatically on first run from
 * UniverseAI.startApp() before AIManager/PluginManager are constructed, so
 * whatever gets picked is honored from their very first
 * FileStore.findWritableRoot() call. Also reachable later from MainCanvas'
 * "storage" menu item to change the choice (takes effect next launch).
 */
public class DeviceStorageChooser {

    private static final String STORE = "device_settings";
    private static final String KEY_ROOT = "storage_root";

    /** Sentinel meaning "user explicitly chose device-only, don't use any filesystem root". */
    public static final String SKIP = "SKIP";

    /** True once the user has been through the picker at least once (chosen a root or skipped). */
    public static boolean hasCompletedFirstRun() {
        return Storage.loadString(STORE, KEY_ROOT) != null;
    }

    /** Saves the chosen root URL, or null to force device-only (RMS) storage. Marks first-run complete either way. */
    public static void setChosenRoot(String rootUrl) {
        Storage.saveString(STORE, KEY_ROOT, rootUrl == null ? SKIP : rootUrl);
    }

    /** The saved root URL, or null if unset or explicitly skipped. */
    public static String getChosenRoot() {
        String v = Storage.loadString(STORE, KEY_ROOT);
        if (v == null || SKIP.equals(v)) {
            return null;
        }
        return v;
    }

    /** True if the user explicitly chose "device storage only" rather than a card path. */
    public static boolean isSkipped() {
        return SKIP.equals(Storage.loadString(STORE, KEY_ROOT));
    }
}
