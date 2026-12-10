package io.github.durd.nowplaying;

import android.app.Notification;
import android.content.ComponentName;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.net.Uri;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * The reported session's artwork, as a JPEG for Home Assistant. dumpsys has none, so it comes from the
 * session's MediaController: notification access lists active sessions, and a media notification carries
 * its session's token, the only way to a session its app never marks active; that notification's picture is
 * the fallback for a session without one. Links (http, content) are
 * fetched here, so Home Assistant never fetches a URL the TV sent it. Use on the poll thread only.
 */
final class Artwork {
    private static final int MAX_PX = 512;
    private static final int QUALITY = 80;
    private static final int MAX_DOWNLOAD = 8 * 1024 * 1024;
    private static final String[] BITMAPS = {
            MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON};
    private static final String[] URIS = {
            MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI};

    private final NotificationListenerService listener;
    // The last artwork made and what it was made from (a Bitmap or a link), so polls reuse it rather than
    // encode or download it every 5 s. A link that failed is kept too (with null), so it isn't retried.
    private Object lastSource;
    private byte[] lastJpeg;
    // What the last read found, logged only when it changes: why a title has artwork or not, per app.
    private String lastFound;
    private String found;

    Artwork(NotificationListenerService listener) {
        this.listener = listener;
    }

    /**
     * The artwork of the package's session whose metadata dumpsys described as `description`, or null.
     * Matching the description, not just the package, keeps another session's (or the last title's) picture
     * off this title.
     */
    byte[] read(String pkg, String description) {
        if (pkg == null || description == null) return null;
        found = pkg + ":";
        byte[] jpeg = find(pkg, description);
        found += jpeg == null ? " no artwork" : " " + jpeg.length + " B JPEG";
        if (!found.equals(lastFound)) Diag.i("artwork " + found);
        lastFound = found;
        return jpeg;
    }

    private byte[] find(String pkg, String description) {
        MediaController c = controller(pkg, description);
        if (c == null) return null;
        MediaMetadata m = c.getMetadata();
        for (String key : BITMAPS) {
            Bitmap b = m.getBitmap(key);
            if (b == null) continue;
            found += " " + key.substring(key.lastIndexOf('.') + 1) + " " + b.getWidth() + "x" + b.getHeight() + ",";
            if (lastSource instanceof Bitmap && b.sameAs((Bitmap) lastSource)) return lastJpeg;
            return remember(b, jpeg(b));
        }
        for (String key : URIS) {
            String uri = m.getString(key);
            if (uri == null || uri.isEmpty()) continue;
            // The scheme only: a link can carry tokens.
            found += " " + key.substring(key.lastIndexOf('.') + 1) + " " + Uri.parse(uri).getScheme() + ",";
            if (uri.equals(lastSource)) return lastJpeg;
            return remember(uri, jpeg(load(uri)));
        }
        found += " none in metadata,";
        // Some apps (Plex, for some titles) leave the picture out of the session but put it on the session's
        // media notification: its large icon, only taken from a notification that carries this session.
        Bitmap icon = notificationPicture(pkg, c.getSessionToken());
        if (icon == null) return null;
        found += " notification picture " + icon.getWidth() + "x" + icon.getHeight() + ",";
        if (lastSource instanceof Bitmap && icon.sameAs((Bitmap) lastSource)) return lastJpeg;
        return remember(icon, jpeg(icon));
    }

    @SuppressWarnings("deprecation")   // getParcelable(String, Class) needs API 33; the TV runs 30
    private Bitmap notificationPicture(String pkg, MediaSession.Token session) {
        try {
            StatusBarNotification[] posted = listener.getActiveNotifications();
            for (StatusBarNotification n : posted == null ? new StatusBarNotification[0] : posted) {
                if (!pkg.equals(n.getPackageName())) continue;
                Notification notification = n.getNotification();
                if (!session.equals(notification.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION))) continue;
                Icon icon = notification.getLargeIcon();
                if (icon != null) return bitmap(icon.loadDrawable(listener));
                Object legacy = notification.extras.get(Notification.EXTRA_LARGE_ICON);
                if (legacy instanceof Bitmap) return (Bitmap) legacy;
            }
        } catch (RuntimeException e) {
            Diag.w("notification picture: " + e);
        }
        return null;
    }

    private static Bitmap bitmap(Drawable d) {
        if (d == null) return null;
        if (d instanceof BitmapDrawable) return ((BitmapDrawable) d).getBitmap();
        int w = d.getIntrinsicWidth();
        int h = d.getIntrinsicHeight();
        if (w <= 0 || h <= 0) return null;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(b);
        d.setBounds(0, 0, w, h);
        d.draw(canvas);
        return b;
    }

    private byte[] remember(Object source, byte[] jpeg) {
        lastSource = source;
        lastJpeg = jpeg;
        return jpeg;
    }

    /** The package's session whose metadata dumpsys described as `description`, or null. */
    @SuppressWarnings("deprecation")   // getParcelable(String, Class) needs API 33; the TV runs 30
    private MediaController controller(String pkg, String description) {
        List<MediaController> controllers = new ArrayList<>();
        try {
            MediaSessionManager sessions = listener.getSystemService(MediaSessionManager.class);
            controllers.addAll(sessions.getActiveSessions(new ComponentName(listener, NowPlayingListener.class)));
        } catch (RuntimeException e) {
            Diag.w("active sessions: " + e);
        }
        int active = controllers.size();
        try {
            StatusBarNotification[] posted = listener.getActiveNotifications();
            for (StatusBarNotification n : posted == null ? new StatusBarNotification[0] : posted) {
                if (!pkg.equals(n.getPackageName())) continue;
                MediaSession.Token token =
                        n.getNotification().extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
                if (token != null) controllers.add(new MediaController(listener, token));
            }
        } catch (RuntimeException e) {
            Diag.w("notifications: " + e);
        }
        int fromActive = 0;
        int fromNotifications = 0;
        List<String> unmatched = new ArrayList<>();
        for (int i = 0; i < controllers.size(); i++) {
            MediaController c = controllers.get(i);
            if (!pkg.equals(c.getPackageName())) continue;
            if (i < active) fromActive++; else fromNotifications++;
            MediaMetadata m = c.getMetadata();
            if (m == null) continue;
            String d = m.getDescription().toString().trim();
            if (description.equals(d)) {
                found += " session " + (i < active ? "active" : "from notification") + ",";
                return c;
            }
            unmatched.add(d);
        }
        found += " sessions " + fromActive + " active, " + fromNotifications + " from notifications";
        // Both descriptions, to see why they differ (dumpsys prints a multi-line one over several lines).
        if (!unmatched.isEmpty()) found += ", no match for \"" + description + "\" in " + unmatched;
        found += ",";
        return null;
    }

    /** The image a link points at, or null. http(s) is downloaded; content: and others go to the resolver. */
    private Bitmap load(String uri) {
        try {
            byte[] data;
            if (uri.startsWith("http://") || uri.startsWith("https://")) {
                HttpURLConnection c = (HttpURLConnection) new URL(uri).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                try (InputStream in = c.getInputStream()) {
                    data = readAll(in);
                } finally {
                    c.disconnect();
                }
            } else {
                // Another app's content: link often isn't readable by this one (SecurityException).
                try (InputStream in = listener.getContentResolver().openInputStream(Uri.parse(uri))) {
                    data = in == null ? null : readAll(in);
                }
            }
            if (data == null) return null;
            // Decode at no more than twice the size sent: a 4K poster needn't be decoded at full size.
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            o.inSampleSize = 1;
            while (Math.max(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= MAX_PX) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Exception e) {
            // The link, not the exception's message, can carry tokens: log neither.
            Diag.w("artwork link unreadable: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) {
            if (out.size() + n > MAX_DOWNLOAD) throw new java.io.IOException("artwork too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** The bitmap at no more than MAX_PX a side, as a JPEG (transparency turns black), or null. */
    private static byte[] jpeg(Bitmap b) {
        if (b == null || b.getWidth() <= 0 || b.getHeight() <= 0) return null;
        try {
            if (b.getConfig() == Bitmap.Config.HARDWARE) b = b.copy(Bitmap.Config.ARGB_8888, false);
            float scale = Math.min(1f, (float) MAX_PX / Math.max(b.getWidth(), b.getHeight()));
            if (scale < 1f) {
                b = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * scale)),
                        Math.max(1, Math.round(b.getHeight() * scale)), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return b.compress(Bitmap.CompressFormat.JPEG, QUALITY, out) ? out.toByteArray() : null;
        } catch (RuntimeException e) {
            Diag.w("artwork not encoded: " + e);
            return null;
        }
    }
}
