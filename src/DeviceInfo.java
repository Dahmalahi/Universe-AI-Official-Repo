package com.universeai;

import java.util.Vector;
import javax.microedition.rms.RecordStore;

/**
 * Real, on-device system information - straight from CLDC/MIDP system
 * properties, the JVM heap, and this app's own storage. This class exists
 * specifically so the AI stops *guessing* device facts: before this existed,
 * an open-ended "what OS does my phone run?" fell all the way through to
 * DSpark (the online LLM), which has no way to see the actual hardware and
 * confidently invented "Series 30" for a phone that's really running
 * Nucleus OS. Every value returned here comes from an actual API call, never
 * from chat text.
 *
 * Honesty limits, spelled out because they read like bugs otherwise:
 *  - MIDP/CLDC has NO API that names the underlying OS/RTOS (Nucleus, KaiOS,
 *    Series 30, etc). "microedition.platform" is just a vendor-chosen ID
 *    string - often a model/browser-UA fragment - not an OS name. If a
 *    vendor didn't bother setting it, it can be blank or generic. This app
 *    reports that string as-is rather than mapping it to a guessed OS name.
 *  - Runtime.totalMemory()/freeMemory() report the JVM heap this MIDlet
 *    suite was given (commonly under ~1-2MB on feature phones), NOT the
 *    phone's total physical RAM - there is no MIDP API for that.
 *  - RecordStore sizes are only this app's own saved data, not total phone
 *    storage. JSR-75 file system roots (memory card / phone storage
 *    partition) are the closest thing to real device storage, but only
 *    exist where JSR-75 is supported and something is mounted.
 */
public class DeviceInfo {

    private static String prop(String key, String fallback) {
        try {
            String v = System.getProperty(key);
            return (v == null || v.trim().length() == 0) ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }

    public static String platform() {
        return prop("microedition.platform", "not reported by this device");
    }

    public static String configuration() {
        return prop("microedition.configuration", "unknown");
    }

    public static String profile() {
        return prop("microedition.profiles", "unknown");
    }

    public static String locale() {
        return prop("microedition.locale", "unknown");
    }

    /** JVM heap in use by this app - NOT the phone's total RAM (MIDP can't see that). */
    public static String heapSummary() {
        Runtime rt = Runtime.getRuntime();
        long total = rt.totalMemory();
        long free = rt.freeMemory();
        long used = total - free;
        return (used / 1024) + "KB used / " + (total / 1024) + "KB JVM heap ("
                + (free / 1024) + "KB free)";
    }

    /** This app's own saved data across all its RecordStores (RMS) - not total phone storage. */
    public static String appStorageSummary() {
        try {
            String[] names = RecordStore.listRecordStores();
            if (names == null || names.length == 0) {
                return "no local data saved yet";
            }
            long totalSize = 0;
            int opened = 0;
            for (int i = 0; i < names.length; i++) {
                try {
                    RecordStore rs = RecordStore.openRecordStore(names[i], false);
                    totalSize += rs.getSize();
                    rs.closeRecordStore();
                    opened++;
                } catch (Exception ignore) {
                    // one unreadable store shouldn't blank out the rest of the report
                }
            }
            return opened + " store(s), " + (totalSize / 1024) + "KB used by this app";
        } catch (Exception e) {
            return "unavailable on this device";
        }
    }

    /** Real device/card storage via JSR-75, where the phone exposes it - closest thing to "phone storage". */
    public static String deviceStorageSummary() {
        if (!FileStore.isAvailable()) {
            return "not exposed on this device (no JSR-75 file access)";
        }
        Vector roots = FileStore.listWritableRoots();
        if (roots.isEmpty()) {
            return "no writable storage roots found";
        }
        StringBuffer sb = new StringBuffer();
        for (int i = 0; i < roots.size(); i++) {
            FileStore.RootInfo r = (FileStore.RootInfo) roots.elementAt(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(r.label).append(": ");
            if (r.availableBytes >= 0) {
                sb.append(r.availableBytes / 1024).append("KB free");
            } else {
                sb.append("size unknown");
            }
        }
        return sb.toString();
    }

    /**
     * Full deterministic report shown by the "device"/"phone" command and by
     * natural-language device questions. Never touches the network or the LLM.
     */
    public static String fullReport() {
        StringBuffer sb = new StringBuffer();
        sb.append("Here's what I can actually read from the phone's Java layer (not a guess):\n");
        sb.append("Platform ID: ").append(platform()).append("\n");
        sb.append("Java config/profile: ").append(configuration()).append(" / ").append(profile()).append("\n");
        sb.append("Locale: ").append(locale()).append("\n");
        sb.append("App memory (JVM heap): ").append(heapSummary()).append("\n");
        sb.append("App storage (this app's data): ").append(appStorageSummary()).append("\n");
        sb.append("Device/card storage: ").append(deviceStorageSummary()).append("\n");
        sb.append("Note: Java ME has no API to name the phone's real OS (e.g. Nucleus, KaiOS) or report ")
          .append("total physical RAM - 'Platform ID' above is whatever string the phone's vendor chose to ")
          .append("expose, and the memory figure is just this app's own JVM heap, not the whole device. ")
          .append("I won't invent an OS name beyond what's shown here.");
        return sb.toString();
    }
}
