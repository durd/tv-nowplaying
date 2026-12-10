package io.github.durd.nowplaying;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reports what the TV is playing to a Home Assistant webhook.
 *
 * A notification listener only because the system binds it at boot and keeps it bound; its own
 * session API (getActiveSessions) is used only for artwork, since it leaves out sessions an app never
 * marks active (SmartTube's, while its "Disable playback notifications" setting is on). The sessions come from `dumpsys media_session` instead, which needs
 * android.permission.DUMP granted over ADB (install.sh does both grants).
 *
 * Polls every POLL_MS while the screen is on, plus right after any audio player starts or stops, and
 * sends only when something changed. Screen off sends a final "off".
 */
public class NowPlayingListener extends NotificationListenerService {
    static final String TAG = "NowPlaying";
    private static final long POLL_MS = 5000;
    // A position further than this from where the last report says it should be is a seek: report it.
    private static final long SEEK_MS = 3000;
    // Unchanged reports are sent again this often, so Home Assistant can tell a quiet app from a dead one.
    private static final long HEARTBEAT_MS = 15 * 60 * 1000;

    // Written on the main thread, read on the poll thread.
    private volatile HandlerThread thread;
    private volatile Handler handler;
    private volatile Webhook webhook;   // read by the command thread too
    private Artwork artwork;
    private Commands commands;
    private volatile String lastApp;    // the package last reported, for playback commands
    private Report last;
    private long lastSentAt;   // elapsedRealtime of the last send

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            // A poll left over from before a disconnect (it may have been blocked in discovery) stops here.
            if (!current()) return;
            handler.removeCallbacks(this);
            if (getSystemService(PowerManager.class).isInteractive()) {
                // Granted over ADB, so only ADB brings it back; without it every dumpsys comes back empty.
                Diag.problem("dump", checkSelfPermission(Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED
                        ? null : "the DUMP permission is not granted: no sessions or HDMI sources can be read");
                Diag.problem("overlay", Settings.canDrawOverlays(NowPlayingListener.this) ? null
                        : "display over other apps isn't allowed: HDMI ports and apps can't be opened");
                check(read());
                handler.postDelayed(this, POLL_MS);
            } else {
                check(Report.off());
            }
        }
    };

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handler.post(poll);
            commands.wake();
        }
    };

    // Fires for other apps' players too (their details are redacted, which is fine: it is only a nudge).
    private final AudioManager.AudioPlaybackCallback audio = new AudioManager.AudioPlaybackCallback() {
        @Override
        public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            Log.d(TAG, "audio players changed: " + configs.size());
            // Give the app a moment to update its session after its player changes.
            handler.removeCallbacks(poll);
            handler.postDelayed(poll, 500);
        }
    };

    // Regranting access binds a new instance without disconnecting the old one, so which instance
    // polls is decided process-wide: the last one connected.
    private static volatile NowPlayingListener owner;

    @Override
    public void onListenerConnected() {
        // The system can connect a listener more than once (a rebind after access is regranted).
        if (thread != null) return;
        Diag.i("listener connected");
        NowPlayingListener previous = owner;
        owner = this;
        if (previous != null && previous != this) previous.onListenerDisconnected();
        thread = new HandlerThread("nowplaying");
        thread.start();
        handler = new Handler(thread.getLooper());
        webhook = new Webhook(this);
        artwork = new Artwork(this);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        commands = new Commands(this);
        commands.start();
        registerReceiver(screen, f, null, handler);
        getSystemService(AudioManager.class).registerAudioPlaybackCallback(audio, handler);
        handler.post(poll);
    }

    @Override
    public void onListenerDisconnected() {
        if (thread == null) return;
        Diag.i("listener disconnected");
        unregisterReceiver(screen);
        commands.stop();
        getSystemService(AudioManager.class).unregisterAudioPlaybackCallback(audio);
        thread.quitSafely();
        thread = null;
        last = null;
    }

    /** New settings from ConfigReceiver: find Home Assistant again and report afresh. */
    static void reconfigure() {
        NowPlayingListener l = owner;
        Handler h = l == null ? null : l.handler;
        if (h == null) return;   // not connected yet; the first poll reads the settings anyway
        h.post(() -> {
            l.webhook = new Webhook(l);
            l.last = null;
            h.post(l.poll);
            l.commands.wake();
        });
    }

    /** resend() on the current instance, for receivers outside it. */
    static void resendCurrent() {
        NowPlayingListener l = owner;
        if (l != null) l.resend();
    }

    /** Sends the current report even if unchanged, e.g. to a Home Assistant that has just restarted. */
    void resend() {
        Handler h = handler;
        if (h == null) return;
        h.post(() -> {
            last = null;
            h.post(poll);
        });
    }

    Webhook webhook() {
        return webhook;
    }

    String lastApp() {
        return lastApp;
    }

    @Override
    public void onDestroy() {
        onListenerDisconnected();
        if (owner == this) owner = null;
        super.onDestroy();
    }

    /**
     * A playing or buffering app first, then an HDMI source on screen, then a paused app (one left paused
     * in the background should not outrank what is on screen), then idle.
     */
    private Report read() {
        Report session = Sessions.read();
        if (session == null || "playing".equals(session.state) || "buffering".equals(session.state)) {
            return withArtwork(session);
        }
        Report hdmi = Hdmi.read(this);
        return hdmi != null ? hdmi : withArtwork(session);
    }

    private Report withArtwork(Report r) {
        if (r != null) r.artwork = artwork.read(r.app, r.description);
        return r;
    }

    private void check(Report now) {
        if (now == null) return;   // dumpsys failed; already logged, try again next poll
        now.problems = Diag.problems();
        boolean due = SystemClock.elapsedRealtime() - lastSentAt >= HEARTBEAT_MS;
        if (last != null && now.sameAs(last) && !seeked(now) && !due) return;
        if (now.appName == null) now.appName = label(now.app);
        // Discovery can block for seconds; a disconnect meanwhile hands the job to a new poll thread.
        if (!webhook.connect() || !current()) return;
        if (webhook.send(now)) {
            last = now;
            lastApp = now.app;
            lastSentAt = SystemClock.elapsedRealtime();
        }
    }

    /** Whether the calling thread is the poll thread of the current connection. */
    private boolean current() {
        Handler h = handler;
        return owner == this && thread != null && h != null && h.getLooper() == android.os.Looper.myLooper();
    }

    private boolean seeked(Report now) {
        if (now.positionMs < 0 || last.positionMs < 0) return false;
        long expected = last.positionMs;
        if ("playing".equals(last.state)) expected += SystemClock.elapsedRealtime() - lastSentAt;
        return Math.abs(now.positionMs - expected) > SEEK_MS;
    }

    private String label(String pkg) {
        if (pkg == null) return null;
        PackageManager pm = getPackageManager();
        try {
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    /** What is sent to Home Assistant. */
    static class Report {
        String state;        // playing, buffering, paused, idle, on, off
        String app;          // package name
        String appName;
        String title;
        String artist;       // channel for YouTube, show or artist where the app gives one
        long positionMs = -1;
        byte[] artwork;      // JPEG
        String description;  // the session's metadata as dumpsys printed it, to find its artwork; not sent
        Map<String, String> problems = Collections.emptyMap();   // code -> what it means

        static Report off() {
            Report r = new Report();
            r.state = "off";
            return r;
        }

        boolean sameAs(Report o) {
            return state.equals(o.state) && Objects.equals(app, o.app)
                    && Objects.equals(title, o.title) && Objects.equals(artist, o.artist)
                    // Apps often set the picture a moment after the title: that is a change to send too.
                    && Arrays.equals(artwork, o.artwork) && problems.equals(o.problems);
        }
    }
}
