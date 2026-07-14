package com.universeai;

import javax.microedition.io.*;
import java.io.*;

public class HttpHelper {

    public static final String PROXY = "http://cf-proxy.ndukadavid70.workers.dev/?url=";

    /**
     * Backup Cloudflare Worker proxy, tried only when PROXY comes back with a
     * failure (null). Kept as a separate deployment/URL rather than a retry
     * against the same host, since the primary going down is usually a
     * worker-level or DNS-level issue that a same-host retry wouldn't route
     * around anyway.
     */
    public static final String FALLBACK_PROXY = "http://newcf-proxy.ndukadavid70.workers.dev/?url=";

    /** GETs targetUrl through the Cloudflare CORS/CGI proxy. Returns null on failure. */
    public static String get(String targetUrl) {
        String result = fetch(PROXY + StringUtil.urlEncode(targetUrl), "GET", null);
        if (result == null) {
            result = fetch(FALLBACK_PROXY + StringUtil.urlEncode(targetUrl), "GET", null);
        }
        return result;
    }

    /**
     * POSTs targetUrl through the same Cloudflare proxy, body sent as-is in the
     * request body (caller is responsible for encoding it, e.g. urlencoded
     * form data or a raw JSON string). Relies on the worker forwarding the
     * original method/body through to the destination rather than always
     * issuing a GET - that's how these CORS-relay workers are conventionally
     * written, but if this proxy's implementation only ever fetches with GET,
     * POST will effectively degrade to a GET with no body reaching the target.
     * Falls back to FALLBACK_PROXY if the primary proxy fails outright.
     */
    public static String post(String targetUrl, String body) {
        String result = fetch(PROXY + StringUtil.urlEncode(targetUrl), "POST", body);
        if (result == null) {
            result = fetch(FALLBACK_PROXY + StringUtil.urlEncode(targetUrl), "POST", body);
        }
        return result;
    }

    /**
     * GETs a URL directly, with no proxy wrapping. Use this for endpoints that
     * are already their own public, J2ME-reachable worker/server (e.g. the
     * DSpark chat relay) rather than a generic site you need to tunnel through
     * the CORS proxy to reach.
     */
    public static String getDirect(String url) {
        return fetch(url, "GET", null);
    }

    /** POSTs directly to a J2ME-reachable endpoint, no proxy wrapping. See getDirect(). */
    public static String postDirect(String url, String body) {
        return fetch(url, "POST", body);
    }

    /**
     * GETs targetUrl through the proxy (with the same fallback as get()) and
     * returns the RAW bytes, not a String - get()/post() intentionally decode
     * the response as text via new String(bytes), which corrupts arbitrary
     * binary (e.g. a JPEG/PNG) since not every byte value round-trips through
     * a character encoding cleanly. Aborts and returns null if the response
     * grows past maxBytes, so a caller can bound memory use up front (an
     * image decoder call on a multi-megabyte response is a good way to run a
     * feature phone's heap out) rather than discovering it too late.
     */
    public static byte[] getBytes(String targetUrl, int maxBytes) {
        byte[] result = fetchBytes(PROXY + StringUtil.urlEncode(targetUrl), maxBytes);
        if (result == null) {
            result = fetchBytes(FALLBACK_PROXY + StringUtil.urlEncode(targetUrl), maxBytes);
        }
        return result;
    }

    private static byte[] fetchBytes(String fullUrl, int maxBytes) {
        HttpConnection conn = null;
        InputStream is = null;
        try {
            conn = (HttpConnection) Connector.open(fullUrl, Connector.READ_WRITE, true);
            conn.setRequestMethod("GET");
            int status = conn.getResponseCode();
            if (status != HttpConnection.HTTP_OK) {
                System.out.println("HttpHelper.getBytes: HTTP " + status + " for " + fullUrl);
                return null;
            }
            is = conn.openInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int len;
            int total = 0;
            while ((len = is.read(buf)) != -1) {
                total += len;
                if (total > maxBytes) {
                    System.out.println("HttpHelper.getBytes: response exceeded " + maxBytes + " bytes, aborting: " + fullUrl);
                    return null; // bail before we ever hand something this large to an image decoder
                }
                bos.write(buf, 0, len);
            }
            return bos.toByteArray();
        } catch (Exception e) {
            System.out.println("HttpHelper.getBytes: " + e + " for " + fullUrl);
            e.printStackTrace();
            return null;
        } finally {
            try {
                if (is != null) is.close();
            } catch (Exception e) {
                // ignore
            }
            try {
                if (conn != null) conn.close();
            } catch (Exception e) {
                // ignore
            }
        }
    }

    /** Reports bytes received as a stream download progresses. total is -1 if the server didn't send Content-Length. */
    public interface ProgressListener {
        void onProgress(long bytesSoFar, long total);
    }

    /** No bytes arriving for this long counts as stalled, not just slow - unlike fetch()'s flat
     * TIMEOUT_MS, a large file over a slow feature-phone connection can legitimately take far
     * longer than 15s in total, so downloads use an *idle* timeout instead of an overall one. */
    private static final int DOWNLOAD_IDLE_TIMEOUT_MS = 20000;

    /**
     * Streams targetUrl's response body straight into `out` in small chunks - unlike
     * get()/getBytes(), the whole response is never held in memory at once, which matters for
     * something the size of a full app .jar on a ~1.5MB heap. `out` is flushed but NOT closed
     * here - the caller opened it and should close it either way, since a failed download
     * leaving a partial file is the caller's call (e.g. delete it), not this method's.
     * Returns the number of bytes written, or -1 on failure (including exceeding maxBytes,
     * checked as it streams rather than after the whole thing has already downloaded).
     */
    public static long downloadToStream(String targetUrl, OutputStream out, long maxBytes, ProgressListener listener) {
        long result = downloadOnce(PROXY + StringUtil.urlEncode(targetUrl), out, maxBytes, listener);
        if (result < 0) {
            result = downloadOnce(FALLBACK_PROXY + StringUtil.urlEncode(targetUrl), out, maxBytes, listener);
        }
        return result;
    }

    private static long downloadOnce(String fullUrl, OutputStream out, long maxBytes, ProgressListener listener) {
        final HttpConnection[] connHolder = new HttpConnection[1];
        final boolean[] timedOut = { false };
        final long[] lastActivity = { System.currentTimeMillis() };
        HttpConnection conn = null;
        InputStream is = null;
        Thread watchdog = null;
        try {
            conn = (HttpConnection) Connector.open(fullUrl, Connector.READ_WRITE, true);
            connHolder[0] = conn;
            watchdog = startIdleWatchdog(connHolder, timedOut, lastActivity);

            conn.setRequestMethod("GET");
            int status = conn.getResponseCode();
            if (status != HttpConnection.HTTP_OK) {
                System.out.println("HttpHelper.downloadToStream: HTTP " + status + " for " + fullUrl);
                return -1;
            }
            long total = -1;
            try {
                total = conn.getLength();
            } catch (Exception ignore) {
                // some servers/proxies don't send Content-Length - total stays -1, "unknown"
            }

            is = conn.openInputStream();
            byte[] buf = new byte[1024];
            long written = 0;
            int len;
            while ((len = is.read(buf)) != -1) {
                written += len;
                if (written > maxBytes) {
                    System.out.println("HttpHelper.downloadToStream: exceeded " + maxBytes + " bytes, aborting: " + fullUrl);
                    return -1;
                }
                out.write(buf, 0, len);
                lastActivity[0] = System.currentTimeMillis();
                if (listener != null) {
                    listener.onProgress(written, total);
                }
            }
            out.flush();
            if (timedOut[0]) {
                // Watchdog closed the connection right as the read finished; the bytes we have
                // are not trustworthy (closed mid-stream), so treat as a failure.
                return -1;
            }
            return written;
        } catch (Exception e) {
            if (!timedOut[0]) {
                e.printStackTrace();
            } else {
                System.out.println("HttpHelper.downloadToStream: stalled (no data for " + DOWNLOAD_IDLE_TIMEOUT_MS + "ms) for " + fullUrl);
            }
            return -1;
        } finally {
            stopWatchdog(watchdog);
            try {
                if (is != null) is.close();
            } catch (Exception e) {
                // ignore
            }
            try {
                if (conn != null) conn.close();
            } catch (Exception e) {
                // ignore
            }
        }
    }

    /** Same close-on-stall idea as startWatchdog(), but idle-based: wakes periodically and only
     * closes the connection once lastActivity[0] hasn't moved in DOWNLOAD_IDLE_TIMEOUT_MS, so a
     * download that's still receiving bytes (just slowly) is never killed for taking "too long"
     * overall the way a flat timeout would. */
    private static Thread startIdleWatchdog(final HttpConnection[] connHolder, final boolean[] timedOut, final long[] lastActivity) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    while (true) {
                        Thread.sleep(2000);
                        if (System.currentTimeMillis() - lastActivity[0] > DOWNLOAD_IDLE_TIMEOUT_MS) {
                            timedOut[0] = true;
                            try {
                                if (connHolder[0] != null) {
                                    connHolder[0].close();
                                }
                            } catch (Exception e) {
                                // ignore - closing is just meant to unblock the stuck read
                            }
                            return;
                        }
                    }
                } catch (InterruptedException e) {
                    return; // download finished normally, stopWatchdog() interrupted us
                }
            }
        });
        t.start();
        return t;
    }

    /** Hard ceiling on a single attempt, in ms. CLDC's HttpConnection has no built-in
     * socket timeout, so a stalled carrier connection just blocks forever with no
     * exception thrown - from the plugin's point of view that looks exactly like a
     * generic "fetch failed", except it never even fails, it just hangs. A watchdog
     * thread force-closes the connection (which unblocks the read/write in progress
     * with an IOException) if this much time passes with no result. */
    private static final int TIMEOUT_MS = 15000;

    /** One retry after a stalled/failed attempt, since a single dropped packet on a
     * mobile network is common and often succeeds immediately on a second try. */
    private static String fetch(String fullUrl, String method, String body) {
        String result = fetchOnce(fullUrl, method, body);
        if (result == null) {
            result = fetchOnce(fullUrl, method, body);
        }
        return result;
    }

    private static String fetchOnce(String fullUrl, String method, String body) {
        final HttpConnection[] connHolder = new HttpConnection[1];
        final boolean[] timedOut = { false };
        HttpConnection conn = null;
        InputStream is = null;
        OutputStream os = null;
        Thread watchdog = null;
        try {
            conn = (HttpConnection) Connector.open(fullUrl, Connector.READ_WRITE, true);
            connHolder[0] = conn;
            watchdog = startWatchdog(connHolder, timedOut);

            conn.setRequestMethod(method);
            if (body != null) {
                byte[] data = toBytes(body);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                conn.setRequestProperty("Content-Length", String.valueOf(data.length));
                os = conn.openOutputStream();
                os.write(data);
                os.flush();
            }
            int status = conn.getResponseCode();
            if (status != HttpConnection.HTTP_OK) {
                System.out.println("HttpHelper.fetch: HTTP " + status + " for " + fullUrl);
                return null;
            }
            is = conn.openInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int len;
            while ((len = is.read(buf)) != -1) {
                bos.write(buf, 0, len);
            }
            if (timedOut[0]) {
                // Watchdog closed the connection right as the read finished; the bytes
                // we have are not trustworthy (closed mid-stream), so treat as a failure.
                return null;
            }
            return new String(bos.toByteArray());
        } catch (Exception e) {
            if (!timedOut[0]) {
                // Don't spam the log for the expected IOException a watchdog-triggered
                // close() raises - that's not a real error, it's the timeout working.
                e.printStackTrace();
            } else {
                System.out.println("HttpHelper.fetch: timed out after " + TIMEOUT_MS + "ms for " + fullUrl);
            }
            return null;
        } finally {
            stopWatchdog(watchdog);
            try {
                if (os != null) os.close();
            } catch (Exception e) {
                // ignore
            }
            try {
                if (is != null) is.close();
            } catch (Exception e) {
                // ignore
            }
            try {
                if (conn != null) conn.close();
            } catch (Exception e) {
                // ignore
            }
        }
    }

    /** Starts a daemon-style thread that force-closes the connection if it's still
     * open after TIMEOUT_MS. close() on an in-progress read/write unblocks it with
     * an IOException, which the caller above treats as a normal failed attempt. */
    private static Thread startWatchdog(final HttpConnection[] connHolder, final boolean[] timedOut) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(TIMEOUT_MS);
                } catch (InterruptedException e) {
                    return; // request finished in time, stopWatchdog() interrupted us
                }
                timedOut[0] = true;
                try {
                    if (connHolder[0] != null) connHolder[0].close();
                } catch (Exception e) {
                    // ignore - closing is just meant to unblock the stuck read/write
                }
            }
        });
        t.start();
        return t;
    }

    private static void stopWatchdog(Thread watchdog) {
        if (watchdog != null) {
            watchdog.interrupt();
        }
    }

    /** ASCII-safe byte conversion - avoids relying on String.getBytes(charset), which CLDC 1.1 doesn't have. */
    static byte[] toBytes(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            b[i] = (byte) s.charAt(i);
        }
        return b;
    }
}