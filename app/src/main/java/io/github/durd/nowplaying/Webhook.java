package io.github.durd.nowplaying;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * POSTs reports to Home Assistant's webhook endpoint. HA is found over mDNS (_home-assistant._tcp) and
 * reached at the address and port it advertises rather than its internal_url, which may be a reverse proxy.
 * The webhook id, and optionally a Home Assistant URL that skips discovery, come from ConfigReceiver.
 */
final class Webhook {
    private static final String SERVICE = "_home-assistant._tcp";
    private static final long DISCOVER_S = 10;

    private final Context context;
    private volatile String base;   // e.g. http://192.0.2.10:8123, found again after a failed send

    Webhook(Context context) {
        this.context = context;
    }

    /** Finds Home Assistant if it is not known yet. Blocks for up to DISCOVER_S; call off the main thread. */
    boolean connect() {
        if (webhookId().isEmpty()) {
            Diag.w("no webhook id yet; see ConfigReceiver");
            return false;
        }
        String url = ConfigReceiver.prefs(context).getString(ConfigReceiver.HA_URL, "");
        if (base == null) base = url.isEmpty() ? discover() : url;
        return base != null;
    }

    /** Blocks; call off the main thread, after connect(). True when HA accepted it. */
    boolean send(NowPlayingListener.Report r) {
        if (base == null) return false;
        HttpURLConnection c = null;
        try {
            byte[] body = json(context, r, version(), Hdmi.inputs(context)).toString()
                    .getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) new URL(base + "/api/webhook/" + webhookId()).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            Diag.i("sent " + r.state + " " + r.app + " \"" + r.title + "\" at "
                    + r.positionMs + " ms" + (r.artwork == null ? "" : ", artwork " + r.artwork.length + " B")
                    + " -> " + code);
            // HA answers 200 for any webhook id, known or not, so this only proves HA is there.
            if (code == 200) return true;
        } catch (Exception e) {
            // An error's text can hold the request URL, and with it the webhook id.
            String error = String.valueOf(e);
            if (!webhookId().isEmpty()) error = error.replace(webhookId(), "<webhook id>");
            Diag.w("send to " + base + " failed: " + error);
        } finally {
            if (c != null) c.disconnect();
        }
        base = null;
        return false;
    }

    /**
     * Waits for Home Assistant's next commands: it answers as soon as one is queued, else after about 25 s
     * with none. Blocks; call off the main thread. Null when Home Assistant isn't there or doesn't take
     * commands (an integration before 0.7.0 answers a GET with an error).
     */
    JSONArray poll() {
        if (!connect()) return null;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/webhook/" + webhookId()).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(40_000);
            if (c.getResponseCode() != 200) return null;
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) body.write(buf, 0, n);
            }
            // An unknown webhook id also gets 200, with an empty body: not JSON, so null.
            return new JSONObject(body.toString("UTF-8")).optJSONArray("commands");
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Downloads the app Home Assistant bundles, from the same webhook, into `to`. Blocks. */
    boolean download(java.io.File to) {
        if (!connect()) return false;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/webhook/" + webhookId() + "?file=apk").openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(30_000);
            if (c.getResponseCode() != 200) return false;
            try (InputStream in = c.getInputStream(); OutputStream out = new java.io.FileOutputStream(to)) {
                byte[] buf = new byte[64 * 1024];
                long total = 0;
                for (int n; (n = in.read(buf)) > 0; ) {
                    total += n;
                    if (total > 64L * 1024 * 1024) return false;   // far beyond any build of this app
                    out.write(buf, 0, n);
                }
            }
            return true;
        } catch (Exception e) {
            // Not the exception's text: it can hold the request URL, and with it the webhook id.
            Diag.w("downloading the app failed: " + e.getClass().getSimpleName());
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String webhookId() {
        return ConfigReceiver.prefs(context).getString(ConfigReceiver.WEBHOOK_ID, "");
    }

    /** This app's version, so Home Assistant knows what is installed. */
    private String version() {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private static JSONObject json(Context context, NowPlayingListener.Report r, String version, List<String[]> inputs)
            throws JSONException {
        JSONObject j = new JSONObject();
        j.put("version", version == null ? JSONObject.NULL : version);
        j.put("state", r.state);
        j.put("app", r.app == null ? JSONObject.NULL : r.app);
        j.put("app_name", r.appName == null ? JSONObject.NULL : r.appName);
        j.put("title", r.title == null ? JSONObject.NULL : r.title);
        j.put("artist", r.artist == null ? JSONObject.NULL : r.artist);
        j.put("position", r.positionMs < 0 ? JSONObject.NULL : r.positionMs / 1000.0);
        j.put("position_updated_at", Instant.now().toString());
        j.put("artwork", r.artwork == null ? JSONObject.NULL : Base64.encodeToString(r.artwork, Base64.NO_WRAP));
        JSONArray ports = new JSONArray();
        for (String[] input : inputs) {
            ports.put(new JSONObject().put("id", input[0]).put("name", input[1]));
        }
        j.put("inputs", ports);
        JSONArray problems = new JSONArray();
        for (Map.Entry<String, String> p : r.problems.entrySet()) {
            problems.put(new JSONObject().put("code", p.getKey()).put("message", p.getValue()));
        }
        j.put("problems", problems);
        j.put("log", new JSONArray(Diag.lines()));
        j.put("commands", new JSONArray(Commands.supported(context)));
        j.put("remote", new JSONObject().put("state", new Remote(context).state())
                .put("error", Remote.error() == null ? JSONObject.NULL : Remote.error())
                .put("done", Remote.done()));
        j.put("update", new JSONObject()
                .put("error", Updater.error() == null ? JSONObject.NULL : Updater.error())
                .put("done", Updater.done()));
        JSONArray apps = new JSONArray();
        for (Commands.App app : Commands.apps(context)) {
            apps.put(new JSONObject().put("package", app.pkg).put("name", app.name));
        }
        j.put("apps", apps);
        return j;
    }

    /** The first Home Assistant on the network, as http://host:port, or null. */
    private String discover() {
        NsdManager nsd = context.getSystemService(NsdManager.class);
        AtomicReference<String> found = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        NsdManager.DiscoveryListener browse = new NsdManager.DiscoveryListener() {
            @Override
            public void onServiceFound(NsdServiceInfo info) {
                if (done.getCount() == 0) return;
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override
                    public void onServiceResolved(NsdServiceInfo s) {
                        String host = s.getHost().getHostAddress();
                        if (host.contains(":")) host = "[" + host.split("%")[0] + "]";   // IPv6 literal
                        found.compareAndSet(null, "http://" + host + ":" + s.getPort());
                        done.countDown();
                    }

                    @Override
                    public void onResolveFailed(NsdServiceInfo s, int error) {
                        Diag.w("resolve " + s.getServiceName() + " failed: " + error);
                    }
                });
            }

            @Override
            public void onStartDiscoveryFailed(String type, int error) {
                Diag.w("mDNS discovery failed: " + error);
                done.countDown();
            }

            @Override public void onDiscoveryStarted(String type) { }
            @Override public void onServiceLost(NsdServiceInfo info) { }
            @Override public void onDiscoveryStopped(String type) { }
            @Override public void onStopDiscoveryFailed(String type, int error) { }
        };
        nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, browse);
        try {
            done.await(DISCOVER_S, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            nsd.stopServiceDiscovery(browse);
        } catch (IllegalArgumentException ignored) {
            // discovery never started
        }
        Diag.i("Home Assistant: " + found.get());
        return found.get();
    }
}
