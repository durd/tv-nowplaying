package io.github.durd.nowplaying;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Updates the app from Home Assistant, which bundles the matching app with its integration: the app
 * downloads it from its own webhook, checks it against the SHA-256 Home Assistant sent, and hands it to
 * Android's package installer. On Android 11 the TV then asks "Install?", answered with the remote; the
 * app may show that prompt from the background because it may display over other apps.
 *
 * Needs "install unknown apps" (the REQUEST_INSTALL_PACKAGES appop), granted once over ADB. An update in
 * place keeps it, and DUMP, notification access and the pairing with the TV too. Android only installs an
 * update signed with the same key as the installed app.
 */
final class Updater {
    /** Why the last update failed, for Home Assistant's update entity; null after one starts well. */
    private static volatile String error;
    /** The id of the last update command handled, so Home Assistant knows a report answers it. */
    private static volatile long done = -1;

    private Updater() {
    }

    static boolean allowed(Context context) {
        return context.getPackageManager().canRequestPackageInstalls();
    }

    static String error() {
        return error;
    }

    static long done() {
        return done;
    }

    /** Downloads, checks and installs the app Home Assistant offers. Blocks; call off the main thread. */
    static void update(NowPlayingListener listener, String sha256, long id) {
        error = null;
        try {
            if (!allowed(listener)) {
                fail("installing apps isn't allowed: run install.sh once to grant it");
                return;
            }
            if (sha256 == null || !sha256.matches("[0-9a-f]{64}")) {
                fail("no checksum to check the app against");
                return;
            }
            File apk = new File(listener.getCacheDir(), "update.apk");
            if (!listener.webhook().download(apk)) {
                fail("downloading the app from Home Assistant failed");
                return;
            }
            if (!sha256.equals(sha256(apk))) {
                apk.delete();
                fail("the downloaded app doesn't match its checksum");
                return;
            }
            PackageManager pm = listener.getPackageManager();
            PackageInfo offered = pm.getPackageArchiveInfo(apk.getPath(), 0);
            PackageInfo installed = pm.getPackageInfo(listener.getPackageName(), 0);
            if (offered == null || !listener.getPackageName().equals(offered.packageName)) {
                apk.delete();
                fail("the download isn't this app");
                return;
            }
            if (offered.getLongVersionCode() <= installed.getLongVersionCode()) {
                apk.delete();
                fail("Home Assistant's app (" + offered.versionName + ") isn't newer than this one ("
                        + installed.versionName + ")");
                return;
            }
            install(listener, apk);
            Diag.i("update: installing " + offered.versionName + ", the TV asks to confirm");
        } catch (IOException | PackageManager.NameNotFoundException | RuntimeException e) {
            fail("the update failed: " + e);
        } finally {
            done = id;
        }
    }

    private static void install(Context context, File apk) throws IOException {
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        params.setSize(apk.length());
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("app.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                session.fsync(out);
            }
            // Mutable: the installer adds its status to the intent.
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent status = PendingIntent.getBroadcast(
                    context, 0, new Intent(context, Status.class), flags);
            session.commit(status.getIntentSender());
        } finally {
            apk.delete();
        }
    }

    private static void fail(String message) {
        error = message;
        Diag.w("update: " + message);
    }

    private static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) d.update(buf, 0, n);
            StringBuilder s = new StringBuilder();
            for (byte b : d.digest()) s.append(String.format("%02x", b));
            return s.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The package installer's answers: the "Install?" prompt to show, or how it ended. */
    public static class Status extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                @SuppressWarnings("deprecation")   // getParcelableExtra(String, Class) needs API 33; the TV runs 30
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) {
                    fail("the installer gave no prompt to show");
                } else {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return;
                    } catch (RuntimeException e) {
                        fail("the install prompt couldn't be shown: " + e);
                    }
                }
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                return;   // this process ends with the old version: the new one reports its version
            } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                fail("the install was cancelled on the TV");
            } else {
                fail("the install failed: " + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            }
            NowPlayingListener.resendCurrent();
        }
    }
}
