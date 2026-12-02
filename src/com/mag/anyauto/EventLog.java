package com.mag.anyauto;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * The car screen's event log: what Android Auto sent (taps, drags, flings, pinches), what Rico
 * Auto made of them (the touches it injected, into which pane) and the main steps (apps opened,
 * split, Back). The last {@value #MAX} lines, kept in memory and written to
 * {@code Android/data/<package>/files/events.txt} a moment after they change, so a drive can be
 * looked at afterwards (phone: menu, Car screen log, Share).
 */
public final class EventLog {
    private static final int MAX = 3000;
    private static final long FLUSH_MS = 2000;
    private static final String FILE = "events.txt";
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);
    private static volatile Context context;
    private static Handler writer;
    private static boolean dirty;
    private static long lastFlush;

    private EventLog() {
    }

    /** Once per process, before the first {@link #add}. */
    public static synchronized void init(Context c) {
        if (context != null) return;
        context = c.getApplicationContext();
        HandlerThread t = new HandlerThread("rico-log");
        t.start();
        writer = new Handler(t.getLooper());
    }

    /** One line, stamped with the time of day. Cheap: nothing is written right away. */
    public static void add(String line) {
        if (context == null) return;
        String l;
        synchronized (TIME) {
            l = TIME.format(new Date()) + " " + line;
        }
        synchronized (EventLog.class) {
            lines.addLast(l);
            while (lines.size() > MAX) lines.removeFirst();
            if (!dirty) {
                dirty = true;
                long wait = Math.max(0, FLUSH_MS - (SystemClock.uptimeMillis() - lastFlush));
                writer.postDelayed(EventLog::flush, wait);
            }
        }
    }

    private static void flush() {
        String text;
        synchronized (EventLog.class) {
            dirty = false;
            lastFlush = SystemClock.uptimeMillis();
            StringBuilder sb = new StringBuilder(lines.size() * 60);
            for (String l : lines) sb.append(l).append('\n');
            text = sb.toString();
        }
        File f = file(context);
        if (f == null) return;
        try (FileWriter w = new FileWriter(f)) {
            w.write(text);
        } catch (Exception ignore) {
            // no storage: the log stays in memory
        }
    }

    /** The log file (in this process the newest lines may still be in memory only). */
    public static File file(Context c) {
        File dir = c.getExternalFilesDir(null);
        return dir == null ? null : new File(dir, FILE);
    }

    /** The log as text: the file, which the car's process writes. */
    public static String read(Context c) {
        File f = file(c);
        try {
            if (f == null || !f.exists()) return "";
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** Empties the log (memory and file). */
    public static void clear(Context c) {
        synchronized (EventLog.class) {
            lines.clear();
        }
        File f = file(c);
        if (f != null) f.delete();
    }
}
