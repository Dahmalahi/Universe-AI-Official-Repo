package com.universeai;

import javax.microedition.io.*;
import javax.microedition.io.file.*;
import java.io.*;
import java.util.*;

/**
 * Thin JSR-75 (FileConnection Optional Package) wrapper - the "fast road"
 * for offline storage.
 *
 * Storage.java / RMS is the "slow road": every call opens a whole record
 * store, each record is a separate small object, and both reading and
 * writing scale badly once a store holds more than a few hundred entries
 * on real feature-phone hardware. That's fine for chat history and small
 * key/value settings, but it rules RMS out as a home for a sizeable
 * offline knowledge corpus.
 *
 * A memory-card-backed file, where available, doesn't have that problem -
 * it can hold a corpus orders of magnitude larger, appends are a single
 * cheap write, and KnowledgeBase can stream it line-by-line without ever
 * holding the whole thing in RAM (same technique used to fix the
 * OutOfMemoryError in MarkovAI's training loader). Not every device
 * exposes JSR-75 though, so every caller here must check isAvailable()
 * (or just get null back from findWritableRoot()) and be ready to fall
 * back to Storage/RMS - see KnowledgeBase for that fallback.
 */
public class FileStore {

    public interface LineHandler {
        /** Return false to stop reading early (e.g. once a good-enough match is found). */
        boolean onLine(String line);
    }

    /** Standard JSR-75 runtime capability check - works even if the optional package is present but no card is mounted. */
    public static boolean isAvailable() {
        try {
            return System.getProperty("microedition.io.file.FileConnection.version") != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** One usable filesystem root plus display info, for the first-run storage picker. */
    public static final class RootInfo {
        public String url;          // "file:///root/" URL, ready to pass to ensureDir/streamLines/etc.
        public String label;        // raw root name as reported by the platform, e.g. "SDCard0/" or "root1/"
        public long availableBytes; // -1 if the platform couldn't report it
    }

    /**
     * Every writable filesystem root - unlike findWritableRoot() this doesn't stop at the
     * first one, so StoragePickerScreen can show the user all their options. Returns an
     * empty Vector (never null) if JSR-75 is unavailable or nothing writable was found.
     */
    public static Vector listWritableRoots() {
        Vector out = new Vector();
        if (!isAvailable()) {
            return out;
        }
        try {
            Enumeration roots = FileSystemRegistry.listRoots();
            if (roots == null) {
                return out;
            }
            while (roots.hasMoreElements()) {
                String root = (String) roots.nextElement();
                String url = "file:///" + root;
                FileConnection fc = null;
                try {
                    fc = (FileConnection) Connector.open(url, Connector.READ_WRITE);
                    if (fc.canWrite()) {
                        RootInfo info = new RootInfo();
                        info.url = url;
                        info.label = root;
                        try {
                            info.availableBytes = fc.availableSize();
                        } catch (Exception sizeErr) {
                            info.availableBytes = -1;
                        }
                        out.addElement(info);
                    }
                } catch (Exception inner) {
                    // this root isn't usable (e.g. read-only ROM root) - skip it, try the next one
                } finally {
                    if (fc != null) {
                        try {
                            fc.close();
                        } catch (Exception ignore) {
                        }
                    }
                }
            }
        } catch (Exception e) {
            // JSR-75 present but enumeration itself failed - return whatever was found (possibly empty)
        }
        return out;
    }

    /**
     * First writable filesystem root, as a "file:///root/" URL prefix, or null if none usable.
     * Honors the user's first-run storage choice (DeviceStorageChooser) when one was made: an
     * explicit "device only" skip forces null (RMS-only) even if a card is present, and a
     * previously chosen root is preferred as long as it's still around; otherwise this falls
     * back to the first writable root found, same behavior as before the picker existed.
     */
    public static String findWritableRoot() {
        if (!isAvailable() || DeviceStorageChooser.isSkipped()) {
            return null;
        }
        Vector roots = listWritableRoots();
        if (roots.size() == 0) {
            return null;
        }
        String chosen = DeviceStorageChooser.getChosenRoot();
        if (chosen != null) {
            for (int i = 0; i < roots.size(); i++) {
                if (((RootInfo) roots.elementAt(i)).url.equals(chosen)) {
                    return chosen;
                }
            }
            // previously chosen root isn't present this run (card removed/swapped) - fall through
        }
        return ((RootInfo) roots.elementAt(0)).url;
    }

    public static boolean exists(String fileUrl) {
        FileConnection fc = null;
        try {
            fc = (FileConnection) Connector.open(fileUrl, Connector.READ);
            return fc.exists();
        } catch (Exception e) {
            return false;
        } finally {
            if (fc != null) {
                try {
                    fc.close();
                } catch (Exception ignore) {
                }
            }
        }
    }

    public static void ensureDir(String dirUrl) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(dirUrl, Connector.READ_WRITE);
        try {
            if (!fc.exists()) {
                fc.mkdir();
            }
        } finally {
            fc.close();
        }
    }

    public static void ensureFile(String fileUrl) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ_WRITE);
        try {
            if (!fc.exists()) {
                fc.create();
            }
        } finally {
            fc.close();
        }
    }

    /** Streams a file line by line without ever holding the whole thing in RAM - safe for a large learned corpus. */
    public static void streamLines(String fileUrl, LineHandler handler) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ);
        InputStream is = null;
        try {
            if (!fc.exists()) {
                return;
            }
            is = fc.openInputStream();
            streamLines(is, handler);
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (Exception ignore) {
                }
            }
            fc.close();
        }
    }

    /** Same line-by-line streaming, but from any already-open InputStream (used for the bundled resource too). */
    public static void streamLines(InputStream is, LineHandler handler) throws IOException {
        StringBuffer line = new StringBuffer();
        int b;
        while ((b = is.read()) != -1) {
            char c = (char) b;
            if (c == '\n') {
                String s = line.toString();
                if (s.endsWith("\r")) {
                    s = s.substring(0, s.length() - 1);
                }
                if (!handler.onLine(s)) {
                    return; // caller found what it needed - stop reading early
                }
                line = new StringBuffer();
            } else {
                line.append(c);
            }
        }
        if (line.length() > 0) {
            handler.onLine(line.toString());
        }
    }

    /** Appends one line (with trailing \n) to a file, creating it first if needed. */
    public static void appendLine(String fileUrl, String line) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ_WRITE);
        OutputStream os = null;
        try {
            if (!fc.exists()) {
                fc.create();
            }
            long offset = fc.fileSize();
            os = fc.openOutputStream(offset);
            byte[] data = (line + "\n").getBytes();
            os.write(data);
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Exception ignore) {
                }
            }
            fc.close();
        }
    }

    /** Overwrites the full content of a file - used once, to seed a new corpus file from the bundled resource. */
    public static void writeAll(String fileUrl, String content) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ_WRITE);
        OutputStream os = null;
        try {
            if (!fc.exists()) {
                fc.create();
            } else {
                fc.truncate(0);
            }
            os = fc.openOutputStream();
            os.write(content.getBytes());
        } finally {
            if (os != null) {
                try {
                    os.close();
                } catch (Exception ignore) {
                }
            }
            fc.close();
        }
    }

    /**
     * Reads a whole file into a String in one shot. Only for content that's
     * expected to comfortably fit in RAM (e.g. a single plugin's JS source) -
     * anything that could grow unbounded (the knowledge corpus) must use
     * streamLines() instead, never this.
     */
    public static String readAll(String fileUrl) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ);
        InputStream is = null;
        try {
            if (!fc.exists()) {
                return null;
            }
            is = fc.openInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int len;
            while ((len = is.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            return new String(bos.toByteArray());
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (Exception ignore) {
                }
            }
            fc.close();
        }
    }

    /**
     * Opens fileUrl for writing raw/binary data - creates it if missing, truncates it first if
     * it already exists - and returns a plain OutputStream to write to (e.g. while streaming a
     * download in from HttpHelper.downloadToStream(), a chunk at a time, so the whole file is
     * never held in memory). JSR-75 requires the FileConnection to stay open for as long as the
     * stream is in use, so the returned stream's close() also closes that FileConnection - the
     * caller only has one thing to close, not two.
     */
    public static OutputStream openForOverwrite(String fileUrl) throws IOException {
        final FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ_WRITE);
        if (!fc.exists()) {
            fc.create();
        } else {
            fc.truncate(0);
        }
        final OutputStream raw = fc.openOutputStream();
        // Hand-written wrapper, not java.util.FilterOutputStream - CLDC 1.1's reduced java.io
        // doesn't include FilterOutputStream at all (it's a full-J2SE-only class), so this
        // exists purely to bundle "close the stream, then close the FileConnection" into the
        // one close() the caller already calls, without pulling in an unavailable base class.
        return new OutputStream() {
            public void write(int b) throws IOException {
                raw.write(b);
            }

            public void write(byte[] b, int off, int len) throws IOException {
                raw.write(b, off, len); // forward the whole chunk - far too slow otherwise for a multi-hundred-KB jar
            }

            public void write(byte[] b) throws IOException {
                raw.write(b);
            }

            public void flush() throws IOException {
                raw.flush();
            }

            public void close() throws IOException {
                try {
                    raw.close();
                } finally {
                    try {
                        fc.close();
                    } catch (Exception ignore) {
                    }
                }
            }
        };
    }

    /** Deletes a file if present. Silently returns if it's already gone. */
    public static void deleteFile(String fileUrl) throws IOException {
        FileConnection fc = (FileConnection) Connector.open(fileUrl, Connector.READ_WRITE);
        try {
            if (fc.exists()) {
                fc.delete();
            }
        } finally {
            fc.close();
        }
    }

    /** Plain filenames (no path) of every entry directly inside dirUrl, or an empty Vector if none/unreadable. */
    public static Vector listFiles(String dirUrl) throws IOException {
        Vector out = new Vector();
        FileConnection fc = (FileConnection) Connector.open(dirUrl, Connector.READ);
        try {
            if (!fc.exists() || !fc.isDirectory()) {
                return out;
            }
            Enumeration en = fc.list();
            while (en.hasMoreElements()) {
                out.addElement(en.nextElement());
            }
        } finally {
            fc.close();
        }
        return out;
    }
}

