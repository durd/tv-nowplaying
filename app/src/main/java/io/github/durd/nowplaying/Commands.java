package io.github.durd.nowplaying;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.net.Uri;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Commands from Home Assistant: switch to an HDMI port, open an app, control playback, step the volume.
 * The app asks for them (a long-poll on its webhook, answered the moment one is queued), so nothing listens
 * on the TV. Only while the screen is on: otherwise Home Assistant sends commands to the TV's own
 * integration instead. Only these fixed commands run, with ports and apps checked against what is on the TV.
 */
final class Commands implements Runnable {
    /**
     * What the app can do, sent with each report so Home Assistant knows to ask it. Opening ports and apps
     * needs the display-over-other-apps grant: without it Home Assistant uses the TV's own integration.
     */
    static List<String> supported(Context context) {
        List<String> kinds = new ArrayList<>(Arrays.asList("media", "volume", "pair"));
        if (Settings.canDrawOverlays(context)) kinds.addAll(Arrays.asList("input", "launch"));
        // The install prompt is a screen too: shown from the background only with the overlay grant.
        if (Settings.canDrawOverlays(context) && Updater.allowed(context)) kinds.add("update");
        return kinds;
    }
    private static final long MAX_BACKOFF_MS = 60_000;

    private final NowPlayingListener listener;
    private final Remote remote;
    private final Object wake = new Object();
    private volatile boolean running = true;
    private final Thread thread = new Thread(this, "nowplaying-commands");

    Commands(NowPlayingListener listener) {
        this.listener = listener;
        this.remote = new Remote(listener);
    }

    void start() {
        thread.start();
    }

    void stop() {
        running = false;
        thread.interrupt();
    }

    /** The screen came on, or Home Assistant may be back: ask again now. */
    void wake() {
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    @Override
    public void run() {
        long delay = 0;   // after a failure; grows while it keeps failing, so an old Home Assistant isn't hammered
        while (running) {
            try {
                if (!listener.getSystemService(PowerManager.class).isInteractive()) {
                    synchronized (wake) {
                        wake.wait();
                    }
                    continue;
                }
                JSONArray commands = listener.webhook().poll();
                if (commands == null) {
                    if (delay == 0) Diag.w("waiting for commands failed; retrying");
                    delay = Math.min(MAX_BACKOFF_MS, Math.max(5_000, delay * 2));
                    synchronized (wake) {
                        wake.wait(delay);
                    }
                    continue;
                }
                if (delay > 0) {
                    // Home Assistant may have restarted and forgotten what plays: tell it again.
                    Diag.i("waiting for commands again");
                    listener.resend();
                    delay = 0;
                }
                if (commands.length() > 0 && !listener.getSystemService(PowerManager.class).isInteractive()) {
                    // Sent while the screen was going off: not to be run on a TV in standby.
                    Diag.w("screen off: dropped " + commands.length() + " command(s)");
                    continue;
                }
                for (int i = 0; i < commands.length(); i++) run(commands.optJSONObject(i));
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                Diag.w("command loop", e);
                delay = Math.max(delay, 5_000);
                try {
                    synchronized (wake) {
                        wake.wait(delay);
                    }
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void run(JSONObject command) {
        if (command == null) return;
        String type = command.optString("type");
        Diag.i("command " + type + " " + command.optString("action", command.optString("id",
                command.optString("package"))));
        switch (type) {
            case "input": input(command.optString("id")); break;
            case "launch": launch(command.optString("package")); break;
            case "media": media(command.optString("action")); break;
            case "volume": volume(command.optString("action")); break;
            case "pair": pair(command); break;
            case "update":
                Updater.update(listener, command.optString("sha256"), command.optLong("id", -1));
                listener.resend();
                break;
            default: Diag.w("unknown command " + type);
        }
    }

    /** What the TV's own source menu does: view the input's passthrough channel, opened by the TV app. */
    private void input(String id) {
        boolean known = false;
        for (String[] port : Hdmi.inputs(listener)) known |= port[0].equals(id);
        if (!known) {
            Diag.w("no such HDMI port");
            return;
        }
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("content://android.media.tv/passthrough/" + Uri.encode(id)),
                        "vnd.android.cursor.item/channel");
        start(view);
    }

    private void launch(String pkg) {
        for (App app : apps(listener)) {
            if (app.pkg.equals(pkg)) {
                start(app.intent);
                return;
            }
        }
        Diag.w("no such app: " + pkg);
    }

    private void start(Intent intent) {
        // Android blocks screens opened from the background unless the app may display over other apps.
        if (!Settings.canDrawOverlays(listener)) {
            Diag.w("can't open it: display over other apps isn't allowed");
            return;
        }
        try {
            listener.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Diag.w("opening it failed", e);
        }
    }

    /** Pairing with the TV's own API: "start" makes the TV show a PIN, "grant" comes with it. */
    private void pair(JSONObject command) {
        if ("start".equals(command.optString("action"))) remote.start();
        else if ("grant".equals(command.optString("action"))) remote.grant(command.optString("pin"));
        else Diag.w("unknown pair action");
        // Home Assistant's pairing form waits for a report that says this command was handled.
        Remote.done(command.optLong("id", -1));
        listener.resend();
    }

    /**
     * As the remote's key through the TV's own API once paired: it reaches every app. Else to the reported
     * app's own session where it is active, else as a media key to whatever plays; some apps (SVT Play,
     * Plex) ignore both.
     */
    private void media(String action) {
        String remoteKey;
        switch (action) {
            case "play": remoteKey = "Play"; break;
            case "pause": remoteKey = "Pause"; break;
            case "stop": remoteKey = "Stop"; break;
            case "next": remoteKey = "Next"; break;
            case "previous": remoteKey = "Previous"; break;
            default: Diag.w("unknown media action " + action); return;
        }
        if (remote.key(remoteKey)) return;
        MediaController c = controller(listener.lastApp());
        if (c != null) {
            MediaController.TransportControls t = c.getTransportControls();
            switch (action) {
                case "play": t.play(); return;
                case "pause": t.pause(); return;
                case "stop": t.stop(); return;
                case "next": t.skipToNext(); return;
                case "previous": t.skipToPrevious(); return;
                default: break;
            }
        }
        int key;
        switch (action) {
            case "play": key = KeyEvent.KEYCODE_MEDIA_PLAY; break;
            case "pause": key = KeyEvent.KEYCODE_MEDIA_PAUSE; break;
            case "stop": key = KeyEvent.KEYCODE_MEDIA_STOP; break;
            case "next": key = KeyEvent.KEYCODE_MEDIA_NEXT; break;
            case "previous": key = KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;
            default: Diag.w("unknown media action " + action); return;
        }
        AudioManager audio = listener.getSystemService(AudioManager.class);
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0));
    }

    private MediaController controller(String pkg) {
        if (pkg == null) return null;
        try {
            MediaSessionManager m = listener.getSystemService(MediaSessionManager.class);
            for (MediaController c : m.getActiveSessions(new ComponentName(listener, NowPlayingListener.class))) {
                if (pkg.equals(c.getPackageName())) return c;
            }
        } catch (RuntimeException e) {
            Diag.w("active sessions: " + e);
        }
        return null;
    }

    /** As the remote's volume keys: the TV passes them on to a sound bar on ARC itself. */
    private void volume(String action) {
        int direction;
        switch (action) {
            case "up": direction = AudioManager.ADJUST_RAISE; break;
            case "down": direction = AudioManager.ADJUST_LOWER; break;
            case "mute": direction = AudioManager.ADJUST_MUTE; break;
            case "unmute": direction = AudioManager.ADJUST_UNMUTE; break;
            default: Diag.w("unknown volume action " + action); return;
        }
        listener.getSystemService(AudioManager.class)
                .adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
    }

    /** The apps on the TV's home screen, sorted by name, without this one. */
    static List<App> apps(Context context) {
        PackageManager pm = context.getPackageManager();
        List<App> apps = new ArrayList<>();
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        for (ResolveInfo r : pm.queryIntentActivities(home, 0)) {
            String pkg = r.activityInfo.packageName;
            if (pkg.equals(context.getPackageName())) continue;
            Intent open = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                    .setClassName(pkg, r.activityInfo.name);
            apps.add(new App(pkg, r.loadLabel(pm).toString(), open));
        }
        apps.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return apps;
    }

    static final class App {
        final String pkg;
        final String name;
        final Intent intent;

        App(String pkg, String name, Intent intent) {
            this.pkg = pkg;
            this.name = name;
            this.intent = intent;
        }
    }
}
