package app.reborn.iptv;

import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Pause for live TV.
 *
 * The live channel is downloaded into a file on the box by a background thread, and the player
 * plays from that file. Pausing just stops the player reading - the download carries on - so
 * pressing Play continues exactly where you stopped instead of jumping to "now".
 * One connection to the provider, same as before. "Back to live" starts a fresh recording.
 *
 * The recording is a rolling one: it keeps the last [maxBytes] and never stops, so live TV
 * carries on however long you watch, even on boxes with little free space.
 * When the connection drops and comes back, the provider usually resends its last few seconds;
 * those packets are recognised by their stream clock (PCR) and skipped, so nothing repeats.
 */
public final class Timeshift {
    private final String url;
    private final File file;
    private final long maxBytes;
    private volatile long written = 0;
    private volatile boolean stop = false;
    private volatile boolean failed = false;
    private volatile int httpCode = 0;
    private volatile long startedAt = 0;
    private final Object lock = new Object();
    private Thread thread;
    private RandomAccessFile out;

    private final java.util.concurrent.atomic.AtomicLong counter;

    public Timeshift(String url, File dir, long maxBytes, java.util.concurrent.atomic.AtomicLong counter) {
        this.url = url;
        this.counter = counter;
        this.file = new File(dir, "timeshift.ts");
        this.maxBytes = maxBytes;
    }

    public void start() throws IOException {
        if (file.exists()) file.delete();
        out = new RandomAccessFile(file, "rw");
        startedAt = System.currentTimeMillis();
        thread = new Thread(this::run, "timeshift");
        thread.start();
    }

    private void run() {
        int attempts = 0;
        byte[] buf = new byte[64 * 1024];
        while (!stop) {
            HttpURLConnection c = null;
            long before = written;
            try {
                // Follow redirects ourselves: providers often bounce http -> https or to another server,
                // which Android won't follow on its own
                String u = url;
                for (int hop = 0; ; hop++) {
                    c = (HttpURLConnection) new URL(u).openConnection();
                    c.setRequestProperty("User-Agent", ProviderProxy.UA);
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    c.setInstanceFollowRedirects(false);
                    httpCode = c.getResponseCode();
                    if (httpCode >= 300 && httpCode < 400 && hop < 6) {
                        String loc = c.getHeaderField("Location");
                        c.disconnect();
                        if (loc == null) throw new IOException("Redirect without address");
                        u = new URL(new URL(u), loc).toString();
                        continue;
                    }
                    break;
                }
                if (httpCode >= 400) throw new IOException("HTTP " + httpCode);
                try (InputStream in = c.getInputStream()) {
                    // a new connection: find packet boundaries again, and after a drop skip what we already have
                    pendLen = 0; synced = false; connBytes = 0;
                    skipping = written > 0 && lastPcr >= 0 && !rawMode;
                    skipped = 0;
                    int n;
                    while (!stop && (n = in.read(buf)) > 0) {
                        if (counter != null) counter.addAndGet(n);
                        feed(buf, n);
                        if (written > before) attempts = 0; // it's flowing
                    }
                }
                if (written == before && !stop) throw new IOException("No data"); // connected but nothing came
            } catch (Exception e) {
                // dropped: reconnect (the stream picks up from "now"); a refusal is retried briefly too,
                // since the provider may still be closing the preview window's connection
                if (++attempts >= (written == 0 ? 3 : 6)) {
                    failed = true;
                    break;
                }
                try { Thread.sleep(1000L * attempts); } catch (InterruptedException ie) { break; }
            } finally {
                if (c != null) c.disconnect();
            }
        }
        synchronized (lock) {
            stop = true;
            lock.notifyAll();
        }
    }

    // ---------- writing: packet alignment, skipping resent packets, rolling file ----------

    private static final int PKT = 188;
    private static final long MASK33 = (1L << 33) - 1;
    private static final long PCR_60S = 60L * 90000;
    private static final long MAX_SKIP = 24L * 1024 * 1024;   // never skip more than this after a reconnect

    private long lastPcr = -1;          // last stream clock written (90 kHz), -1 = none seen yet
    private boolean rawMode = false;    // not MPEG-TS: just write bytes as they come
    private boolean synced = false;     // packet boundaries found on this connection
    private boolean skipping = false;   // dropping packets the provider resent after a reconnect
    private long skipped = 0;
    private long connBytes = 0;
    private byte[] work = new byte[0];
    private final byte[] pend = new byte[PKT * 3];
    private int pendLen = 0;

    private void feed(byte[] b, int n) throws IOException {
        connBytes += n;
        if (rawMode) { writeOut(b, 0, n); return; }
        int len = pendLen + n;
        if (work.length < len) work = new byte[len + PKT * 4];
        System.arraycopy(pend, 0, work, 0, pendLen);
        System.arraycopy(b, 0, work, pendLen, n);
        pendLen = 0;
        int i = 0;
        int runStart = -1;  // start of a run of packets to write
        while (i + PKT <= len) {
            if (!synced || work[i] != 0x47) {
                if (runStart >= 0) { writeOut(work, runStart, i - runStart); runStart = -1; }
                int f = findSync(work, i, len);
                if (f < 0) {
                    if (connBytes > 2L * 1024 * 1024 && written == 0) { rawMode = true; writeOut(work, i, len - i); return; }
                    i = Math.max(i, len - PKT * 3); // keep the tail; a packet start may be in it
                    break;
                }
                i = f; synced = true;
                continue;
            }
            long pcr = readPcr(work, i);
            if (skipping) {
                boolean resume = false;
                if (pcr >= 0) {
                    long ahead = (pcr - lastPcr) & MASK33;
                    long behind = (lastPcr - pcr) & MASK33;
                    if (ahead > 0 && ahead < (1L << 32)) resume = true;        // past what we have: carry on
                    else if (behind > PCR_60S) resume = true;                  // clock jumped (new stream): carry on
                }
                if (skipped > MAX_SKIP) resume = true;
                if (!resume) { skipped += PKT; i += PKT; continue; }
                skipping = false;
            }
            if (pcr >= 0) lastPcr = pcr;
            if (runStart < 0) runStart = i;
            i += PKT;
        }
        if (runStart >= 0) writeOut(work, runStart, i - runStart);
        pendLen = Math.min(len - i, pend.length);
        if (pendLen > 0) System.arraycopy(work, len - pendLen, pend, 0, pendLen);
    }

    /** First offset from [from] where three packet starts line up, or -1. */
    private static int findSync(byte[] d, int from, int len) {
        for (int k = from; k + PKT * 2 < len; k++) {
            if (d[k] == 0x47 && d[k + PKT] == 0x47 && d[k + PKT * 2] == 0x47) return k;
        }
        return -1;
    }

    /** The packet's PCR (33-bit, 90 kHz) if it carries one, else -1. */
    private static long readPcr(byte[] d, int i) {
        int afc = (d[i + 3] >> 4) & 0x3;
        if (afc != 2 && afc != 3) return -1;
        int afLen = d[i + 4] & 0xFF;
        if (afLen < 7) return -1;
        if ((d[i + 5] & 0x10) == 0) return -1;
        return ((d[i + 6] & 0xFFL) << 25) | ((d[i + 7] & 0xFFL) << 17) | ((d[i + 8] & 0xFFL) << 9)
                | ((d[i + 9] & 0xFFL) << 1) | ((d[i + 10] & 0xFFL) >> 7);
    }

    /** Appends to the rolling file: position p lives at p % maxBytes. */
    private void writeOut(byte[] b, int off, int n) throws IOException {
        if (n <= 0) return;
        synchronized (lock) {
            int done = 0;
            while (done < n) {
                long at = (written + done) % maxBytes;
                int chunk = (int) Math.min(n - done, maxBytes - at);
                out.seek(at);
                out.write(b, off + done, chunk);
                done += chunk;
            }
            written += n;
            lock.notifyAll();
        }
    }

    /** Bytes kept back from the writer so it never overwrites what the player is about to read. */
    private long safety() { return Math.min(16L * 1024 * 1024, maxBytes / 8); }

    public void release() {
        stop = true;
        if (thread != null) thread.interrupt();
        synchronized (lock) {
            try { if (out != null) out.close(); } catch (IOException ignored) { }
            lock.notifyAll();
        }
        file.delete();
    }

    public long written() { return written; }
    public boolean failed() { return failed; }
    public int httpCode() { return httpCode; }
    public boolean recording() { return !stop; }

    /** Average bytes per second since the recording started (for "x minutes behind live"). */
    public double bytesPerSecond() {
        long ms = System.currentTimeMillis() - startedAt;
        return ms < 2000 ? 0 : written * 1000.0 / ms;
    }

    /** How far behind live the given read position is, in seconds (approximate). */
    public long secondsBehind(long readPos) {
        double r = bytesPerSecond();
        return r <= 0 ? 0 : (long) ((written - readPos) / r);
    }

    // ---------- the player reads the recording through this ----------

    volatile long lastReadPos = 0;

    public DataSource.Factory factory() {
        return () -> new Reader();
    }

    private final class Reader extends BaseDataSource {
        private RandomAccessFile in;
        private long pos;
        private Uri uri;

        Reader() { super(false); }

        @Override
        public long open(DataSpec spec) throws IOException {
            uri = spec.uri;
            pos = spec.position;
            in = new RandomAccessFile(file, "r");
            transferInitializing(spec);
            transferStarted(spec);
            return C.LENGTH_UNSET; // keeps growing
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            long deadline = System.currentTimeMillis() + 15000;
            synchronized (lock) {
                while (written <= pos) {
                    if (failed) throw new IOException("The channel couldn't be recorded");
                    if (stop) return C.RESULT_END_OF_INPUT; // recording finished
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) throw new IOException("No data from the channel");
                    try { lock.wait(Math.min(wait, 500)); } catch (InterruptedException e) { throw new IOException(e); }
                }
            }
            // paused longer than the rolling recording holds: jump forward to the oldest part still kept
            long oldest = written - (maxBytes - safety());
            if (pos < oldest) pos = Math.max(oldest, written - maxBytes / 2);
            long at = pos % maxBytes;
            int n = (int) Math.min(Math.min(length, written - pos), maxBytes - at);
            in.seek(at);
            int r = in.read(buffer, offset, n);
            if (r > 0) {
                pos += r;
                lastReadPos = pos;
                bytesTransferred(r);
            }
            return r;
        }

        
        @Override
        public Uri getUri() { return uri; }

        @Override
        public void close() throws IOException {
            if (in != null) { in.close(); in = null; }
            transferEnded();
        }
    }
}
