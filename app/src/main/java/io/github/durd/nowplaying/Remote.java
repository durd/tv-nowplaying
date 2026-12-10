package io.github.durd.nowplaying;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Remote-control keys through the TV's own API (Philips JointSpace, the one Home Assistant's Philips TV
 * integration uses), called on the TV itself. A key sent this way reaches the app on screen as the remote's
 * does: SVT Play and Plex ignore pause through their media sessions, but obey this.
 *
 * Needs pairing once: the TV shows a PIN, which is typed into Home Assistant and comes back as a command.
 * The credentials pairing gives stay in this app's own preferences: never sent, never logged.
 */
final class Remote {
    // Every port and address: the app reaches it on the TV itself, without the network.
    private static final String HOST = "127.0.0.1";
    private static final String PATH = "/6/";
    // Philips' key for signing the pairing PIN: the same in every TV's firmware, and published in open-source
    // clients (ha-philipsjs, pylips). A public constant, not a secret of this TV or its owner.
    private static final byte[] SHARED_KEY = Base64.decode(
            "ZmVay1EQVFOaZhwQ4Kv81ypLAZNczV9sG4KkseXWn1NEk6cXmPKO/MCa9sryslvLCFMnNe4Z4CPXzToowvhHvA==", Base64.DEFAULT);
    private static final Pattern PIN = Pattern.compile("\\d{4,8}");

    private static final String USER = "user";
    private static final String PASSWORD = "password";
    private static final String PENDING_DEVICE = "pending_device";   // the device as pair/request sent it
    private static final String PENDING_KEY = "pending_key";
    private static final String PENDING_TIMESTAMP = "pending_timestamp";

    /** Why the last pairing step failed, for Home Assistant's pairing form; null after one succeeds. */
    private static volatile String error;
    /** The id of the last pairing command handled, so Home Assistant knows a report answers it. */
    private static volatile long done = -1;

    private final Context context;

    Remote(Context context) {
        this.context = context;
    }

    /** "paired", "pin" (waiting for the PIN the TV shows) or "unpaired". */
    String state() {
        SharedPreferences p = prefs();
        if (!p.getString(USER, "").isEmpty()) return "paired";
        return p.getString(PENDING_KEY, "").isEmpty() ? "unpaired" : "pin";
    }

    static String error() {
        return error;
    }

    static long done() {
        return done;
    }

    /** Marks a pairing command handled; its outcome is in the next report. */
    static void done(long id) {
        done = id;
    }

    /** Asks the TV to pair: it shows a PIN on screen. Blocks; call off the main thread. */
    void start() {
        error = null;
        clearPending();
        try {
            JSONObject device = new JSONObject()
                    .put("device_name", "TV Now Playing")
                    .put("device_os", "Android")
                    .put("type", "native")
                    .put("id", hex(16))
                    .put("app_id", context.getPackageName())
                    .put("app_name", "TV Now Playing");
            JSONObject body = new JSONObject()
                    .put("access", new JSONObject().put("scope", new org.json.JSONArray().put("read").put("write").put("control")))
                    .put("device", device);
            JSONObject answer = json(post("pair/request", body, null, null));
            if (!"SUCCESS".equals(answer.optString("error_id"))) {
                fail("the TV refused to pair: " + answer.optString("error_id", "no answer"));
                return;
            }
            prefs().edit()
                    .putString(PENDING_DEVICE, device.toString())
                    .putString(PENDING_KEY, answer.getString("auth_key"))
                    .putString(PENDING_TIMESTAMP, String.valueOf(answer.get("timestamp")))
                    .commit();
            error = null;
            Diag.i("remote: pairing started, the TV shows a PIN");
        } catch (IOException | JSONException | RuntimeException e) {
            fail("pairing could not start: " + e);
        }
    }

    /** Finishes pairing with the PIN the TV showed. Blocks; call off the main thread. */
    void grant(String pin) {
        error = null;
        SharedPreferences p = prefs();
        if (pin == null || !PIN.matcher(pin).matches()) {
            fail("the PIN must be 4 to 8 digits");
            return;
        }
        if (p.getString(PENDING_KEY, "").isEmpty()) {
            fail("no pairing to finish: start again");
            return;
        }
        try {
            JSONObject device = new JSONObject(p.getString(PENDING_DEVICE, "{}"));
            String user = device.getString("id");
            String key = p.getString(PENDING_KEY, "");
            String timestamp = p.getString(PENDING_TIMESTAMP, "");
            JSONObject auth = new JSONObject()
                    .put("auth_appId", "1")
                    .put("auth_timestamp", number(timestamp))
                    .put("auth_signature", sign(timestamp + pin))
                    .put("pin", pin);
            Response r = post("pair/grant", new JSONObject().put("auth", auth).put("device", device), user, key);
            String result = json(r).optString("error_id", "HTTP " + r.code);
            if (!"SUCCESS".equals(result)) {
                // A wrong PIN ends this pairing on the TV too: it has to start again.
                clearPending();
                fail("the TV refused the PIN (" + result + "): start again");
                return;
            }
            p.edit().putString(USER, user).putString(PASSWORD, key).commit();
            clearPending();
            error = null;
            Diag.problem("remote", null);
            Diag.i("remote: paired");
        } catch (IOException | JSONException | GeneralSecurityException | RuntimeException e) {
            fail("pairing could not finish: " + e);
        }
    }

    /**
     * Sends a remote-control key ("Play", "Pause", "Stop", "Next", "Previous", ...). False when not paired
     * or it didn't go through: the caller then tries Android's own ways.
     */
    boolean key(String name) {
        SharedPreferences p = prefs();
        String user = p.getString(USER, "");
        if (user.isEmpty()) return false;
        try {
            Response r = post("input/key", new JSONObject().put("key", name), user, p.getString(PASSWORD, ""));
            if (r.code == 401) {
                Diag.problem("remote", "the TV no longer accepts the app's pairing: pair it again from the "
                        + "integration's options in Home Assistant");
                return false;
            }
            if (r.code / 100 != 2) {
                Diag.w("remote: key " + name + " -> HTTP " + r.code);
                return false;
            }
            Diag.problem("remote", null);
            return true;
        } catch (IOException | JSONException | RuntimeException e) {
            Diag.w("remote: key " + name + " failed: " + e);
            return false;
        }
    }

    private void fail(String message) {
        error = message;
        Diag.w("remote: " + message);
    }

    private void clearPending() {
        prefs().edit().remove(PENDING_DEVICE).remove(PENDING_KEY).remove(PENDING_TIMESTAMP).commit();
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences("remote", Context.MODE_PRIVATE);
    }

    // HTTP --------------------------------------------------------------------------------------------

    private static final class Response {
        final int code;
        final String body;
        final String challenge;   // WWW-Authenticate

        Response(int code, String body, String challenge) {
            this.code = code;
            this.body = body;
            this.challenge = challenge;
        }
    }

    /** A POST, answering the TV's Digest challenge when there are credentials (HttpURLConnection has no Digest). */
    private static Response post(String path, JSONObject body, String user, String password) throws IOException {
        Response r = request(path, body, null);
        if (r.code == 401 && user != null && r.challenge != null && r.challenge.startsWith("Digest")) {
            r = request(path, body, digest(r.challenge, user, password, PATH + path));
        }
        return r;
    }

    private static Response request(String path, JSONObject body, String authorization) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL("https://" + HOST + ":1926" + PATH + path).openConnection();
        try {
            // Only for this connection: the TV's API has a self-signed certificate, and it is reached on
            // 127.0.0.1, where only the TV's own server can listen on that port.
            c.setSSLSocketFactory(tls());
            c.setHostnameVerifier((host, session) -> HOST.equals(host));
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            if (authorization != null) c.setRequestProperty("Authorization", authorization);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream s = in) {
                    byte[] buf = new byte[4096];
                    for (int n; (n = s.read(buf)) > 0; ) text.write(buf, 0, n);
                }
            }
            return new Response(code, text.toString("UTF-8"), c.getHeaderField("WWW-Authenticate"));
        } finally {
            c.disconnect();
        }
    }

    private static JSONObject json(Response r) {
        try {
            return new JSONObject(r.body);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static SSLSocketFactory tls;

    @SuppressLint({"TrustAllX509TrustManager", "CustomX509TrustManager"})
    private static synchronized SSLSocketFactory tls() throws IOException {
        if (tls != null) return tls;
        TrustManager any = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String type) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String type) { }
            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        try {
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, new TrustManager[] {any}, new SecureRandom());
            tls = ssl.getSocketFactory();
            return tls;
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    /** RFC 7616 Digest with MD5, as the TV asks for it. */
    private static String digest(String challenge, String user, String password, String uri) {
        Map<String, String> c = new HashMap<>();
        Matcher m = Pattern.compile("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))").matcher(challenge);
        while (m.find()) c.put(m.group(1).toLowerCase(), m.group(2) != null ? m.group(2) : m.group(3));
        String realm = c.getOrDefault("realm", "");
        String nonce = c.getOrDefault("nonce", "");
        String ha1 = md5(user + ":" + realm + ":" + password);
        String ha2 = md5("POST:" + uri);
        StringBuilder h = new StringBuilder("Digest username=\"").append(user)
                .append("\", realm=\"").append(realm)
                .append("\", nonce=\"").append(nonce)
                .append("\", uri=\"").append(uri).append('"');
        String qop = c.get("qop");
        if (qop != null && qop.contains("auth")) {
            String nc = "00000001";
            String cnonce = hex(8);
            h.append(", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce)
                    .append("\", response=\"")
                    .append(md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2)).append('"');
        } else {
            h.append(", response=\"").append(md5(ha1 + ":" + nonce + ":" + ha2)).append('"');
        }
        if (c.containsKey("opaque")) h.append(", opaque=\"").append(c.get("opaque")).append('"');
        if (c.containsKey("algorithm")) h.append(", algorithm=").append(c.get("algorithm"));
        return h.toString();
    }

    private static String md5(String s) {
        try {
            return toHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sign(String data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(SHARED_KEY, "HmacSHA1"));
        return Base64.encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    }

    /** The TV's timestamp as it sent it: a number, kept as a string in between. */
    private static Object number(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return s;
        }
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return toHex(b);
    }

    private static String toHex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }
}
