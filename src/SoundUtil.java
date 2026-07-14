package com.universeai;

import javax.microedition.media.Manager;

/**
 * Optional short notification tone played when a new AI reply arrives.
 *
 * There is no real text-to-speech available on stock CLDC 1.1 / MIDP feature
 * phone hardware - JSR-113 (or any TTS engine) essentially doesn't exist on
 * this class of device, and this project has no bundled speech data or
 * synthesis code to fall back on. What IS broadly supported since MIDP 2.0's
 * Mobile Media API is tone playback (Manager.playTone), so that's what
 * "audio feedback" realistically means here: a short two-note chime, not
 * spoken words.
 *
 * Every call is wrapped in try/catch and gated by isEnabled() so a phone
 * with no MMAPI support (or a user who just wants silence) never sees an
 * exception or an unwanted sound. Manager.playTone() itself is documented to
 * return without blocking, so this is safe to call straight from the UI
 * thread (ChatScreen already does, right when a reply is about to display).
 */
public class SoundUtil {

    private static final String STORE = "settings";
    private static final String KEY_SOUND = "sound_enabled";

    private static Boolean cachedEnabled; // lazy-loaded once, then kept in memory for the app's lifetime

    public static boolean isEnabled() {
        if (cachedEnabled == null) {
            String v = Storage.loadString(STORE, KEY_SOUND);
            cachedEnabled = new Boolean(v == null || "1".equals(v)); // default ON
        }
        return cachedEnabled.booleanValue();
    }

    public static void setEnabled(boolean enabled) {
        cachedEnabled = new Boolean(enabled);
        Storage.saveString(STORE, KEY_SOUND, enabled ? "1" : "0");
    }

    public static void toggle() {
        setEnabled(!isEnabled());
    }

    /** Short two-note "reply arrived" chime. Silently does nothing if disabled or unsupported on this device. */
    public static void playReplyAlert() {
        if (!isEnabled()) {
            return;
        }
        try {
            Manager.playTone(72, 90, 80); // ~C5, 90ms
            Manager.playTone(76, 90, 80); // ~E5, 90ms
        } catch (Throwable t) {
            // MMAPI missing/unsupported on this device, audio device busy, no ringer volume, etc. - never fatal
        }
    }
}
