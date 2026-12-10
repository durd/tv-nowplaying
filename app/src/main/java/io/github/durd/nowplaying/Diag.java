package io.github.durd.nowplaying;

import android.util.Log;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What Home Assistant gets instead of logcat, which is out of reach with USB debugging off: the app's last
 * log lines and its current problems, sent with every report. Lines also go to logcat as before.
 * Debug lines stay in logcat only. Never put the webhook id in a line.
 */
final class Diag {
    private static final int LINES = 30;
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    // Problem code -> what it means, for as long as it lasts.
    private static final Map<String, String> problems = new TreeMap<>();
    private static String lastMessage;
    private static int repeats;

    private Diag() {
    }

    static void i(String message) {
        Log.i(NowPlayingListener.TAG, message);
        add("I", message);
    }

    static void w(String message) {
        Log.w(NowPlayingListener.TAG, message);
        add("W", message);
    }

    static void w(String message, Throwable e) {
        Log.w(NowPlayingListener.TAG, message, e);
        add("W", message + ": " + e);
    }

    /** Sets a problem, or clears it with a null message. Logs when it starts, changes or ends. */
    static synchronized void problem(String code, String message) {
        String before = message == null ? problems.remove(code) : problems.put(code, message);
        if (message != null && !message.equals(before)) w("problem " + code + ": " + message);
        if (message == null && before != null) i("problem " + code + " gone");
    }

    static synchronized Map<String, String> problems() {
        return new TreeMap<>(problems);
    }

    static synchronized List<String> lines() {
        List<String> out = new ArrayList<>(lines);
        if (repeats > 0) out.add("(last line repeated " + repeats + " more times)");
        return out;
    }

    private static synchronized void add(String level, String message) {
        // A warning repeated every poll would push everything else out.
        if (message.equals(lastMessage)) {
            repeats++;
            return;
        }
        if (repeats > 0) lines.add("(last line repeated " + repeats + " more times)");
        lastMessage = message;
        repeats = 0;
        lines.add(Instant.now().truncatedTo(ChronoUnit.SECONDS) + " " + level + " " + message);
        while (lines.size() > LINES) lines.removeFirst();
    }
}
