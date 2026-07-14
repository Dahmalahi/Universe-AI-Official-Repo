package com.universeai;

import javax.microedition.rms.*;
import java.util.*;

public class Storage {

    public static void saveString(String storeName, String key, String value) {
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            deleteRecordByKey(rs, key);
            byte[] data = ("K:" + key + "|V:" + value).getBytes();
            rs.addRecord(data, 0, data.length);
            rs.closeRecordStore();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void deleteRecordByKey(RecordStore rs, String key) {
        try {
            RecordEnumeration en = rs.enumerateRecords(null, null, false);
            while (en.hasNextElement()) {
                int id = en.nextRecordId();
                String s = new String(rs.getRecord(id));
                String existingKey = extractKey(s);
                if (existingKey != null && existingKey.equals(key)) {
                    rs.deleteRecord(id);
                }
            }
            en.destroy();
        } catch (Exception e) {
            // ignore
        }
    }

    private static String extractKey(String s) {
        if (s.startsWith("K:")) {
            int vIdx = s.indexOf("|V:");
            if (vIdx > 0) {
                return s.substring(2, vIdx);
            }
        }
        return null;
    }

    public static String loadString(String storeName, String key) {
        String result = null;
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            RecordEnumeration en = rs.enumerateRecords(null, null, false);
            while (en.hasNextElement()) {
                int id = en.nextRecordId();
                String s = new String(rs.getRecord(id));
                String existingKey = extractKey(s);
                if (existingKey != null && existingKey.equals(key)) {
                    int vIdx = s.indexOf("|V:");
                    result = s.substring(vIdx + 3);
                    break;
                }
            }
            en.destroy();
            rs.closeRecordStore();
        } catch (Exception e) {
            // ignore
        }
        return result;
    }

    /** Values only, in record order (used for append-only logs like chat history). */
    public static Vector loadAllValues(String storeName) {
        Vector v = new Vector();
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            RecordEnumeration en = rs.enumerateRecords(null, null, false);
            while (en.hasNextElement()) {
                int id = en.nextRecordId();
                String s = new String(rs.getRecord(id));
                int vIdx = s.indexOf("|V:");
                if (vIdx > 0) {
                    v.addElement(s.substring(vIdx + 3));
                } else {
                    v.addElement(s);
                }
            }
            en.destroy();
            rs.closeRecordStore();
        } catch (Exception e) {
            // ignore
        }
        return v;
    }

    /** Key/value pairs as String[2] (used to rebuild Hashtables like learned knowledge). */
    public static Vector loadAllPairs(String storeName) {
        Vector result = new Vector();
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            RecordEnumeration en = rs.enumerateRecords(null, null, false);
            while (en.hasNextElement()) {
                int id = en.nextRecordId();
                String s = new String(rs.getRecord(id));
                String key = extractKey(s);
                if (key != null) {
                    int vIdx = s.indexOf("|V:");
                    result.addElement(new String[]{key, s.substring(vIdx + 3)});
                }
            }
            en.destroy();
            rs.closeRecordStore();
        } catch (Exception e) {
            // ignore
        }
        return result;
    }

    /**
     * Lists every record ID currently in a store, oldest first - no record
     * bodies are read, just the IDs, so this is cheap even for a store with a
     * huge number of records. Pair with loadValuesByIds() to page through a
     * large append-only log (like chat history) without ever holding the
     * whole thing in memory at once.
     */
    public static int[] listRecordIds(String storeName) {
        Vector ids = new Vector();
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            RecordEnumeration en = rs.enumerateRecords(null, null, false);
            while (en.hasNextElement()) {
                ids.addElement(new Integer(en.nextRecordId()));
            }
            en.destroy();
            rs.closeRecordStore();
        } catch (Exception e) {
            // ignore
        }
        int[] out = new int[ids.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = ((Integer) ids.elementAt(i)).intValue();
        }
        return out;
    }

    /**
     * Loads just the values for a window [from, from+count) of an ID array
     * previously returned by listRecordIds(), in that order. Lets a caller
     * hold a full store's worth of record IDs (a few bytes each) while only
     * ever materializing one bounded page of actual message bodies in RAM -
     * this is what keeps chat history usable no matter how large the
     * on-device log has grown.
     */
    public static Vector loadValuesByIds(String storeName, int[] ids, int from, int count) {
        Vector v = new Vector();
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            int start = Math.max(0, from);
            int end = Math.min(ids.length, start + Math.max(0, count));
            for (int i = start; i < end; i++) {
                try {
                    String s = new String(rs.getRecord(ids[i]));
                    int vIdx = s.indexOf("|V:");
                    v.addElement(vIdx > 0 ? s.substring(vIdx + 3) : s);
                } catch (Exception recordGone) {
                    // record was deleted between listRecordIds() and now - just skip it
                }
            }
            rs.closeRecordStore();
        } catch (Exception e) {
            // ignore
        }
        return v;
    }

    public static void appendRecord(String storeName, String value) {
        try {
            RecordStore rs = RecordStore.openRecordStore(storeName, true);
            byte[] data = value.getBytes();
            rs.addRecord(data, 0, data.length);
            rs.closeRecordStore();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static void deleteAll(String storeName) {
        try {
            RecordStore.deleteRecordStore(storeName);
        } catch (Exception e) {
            // ignore - may not exist yet
        }
    }
}
