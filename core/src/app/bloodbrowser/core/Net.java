package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Requests the app makes itself. */
final class Net {
    private Net() {}

    /** A file for the app itself. A server that is busy for a moment is asked again. */
    static byte[] get(String url, long limit) throws IOException {
        return get(url, limit, null);
    }

    /** A file for the app itself, with cookies that redirects do not take to another origin. */
    static byte[] get(String url, long limit, String cookie) throws IOException {
        JSONArray headers = cookie == null ? null : Json.arr(Json.arr("Cookie", cookie));
        for (int tries = 1; ; tries++) {
            try {
                return open(url, "GET", headers, null, u -> true, true, new HttpURLConnection[1], c -> Io.readAll(c.getInputStream(), limit));
            } catch (Busy e) {
                if (tries == 3) throw e;
                try {
                    Thread.sleep(1500L * tries);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** Streams a download straight to a file so it never fills memory. */
    static void download(String url, long limit, String cookie, File to, HttpURLConnection[] live) throws IOException {
        JSONArray headers = cookie == null ? null : Json.arr(Json.arr("Cookie", cookie));
        for (int tries = 1; ; tries++) {
            try {
                open(url, "GET", headers, null, u -> true, true, live, c -> {
                    try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
                        byte[] buffer = new byte[65536];
                        long total = 0;
                        for (int n; (n = in.read(buffer)) > 0; ) {
                            total += n;
                            if (total > limit) throw new IOException("That download is larger than " + (limit >> 20) + " MB");
                            out.write(buffer, 0, n);
                        }
                    }
                    return null;
                });
                return;
            } catch (Busy e) {
                if (tries == 3) throw e;
                try {
                    Thread.sleep(1500L * tries);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** The server said that it can't answer now: 502, 503 or 504. */
    static final class Busy extends IOException {
        Busy(String message) {
            super(message);
        }
    }

    interface Use<T> {
        T with(HttpURLConnection c) throws IOException;
    }

    /** Follows redirects itself: each address must pass the check, not only the first. */
    static <T> T open(String address, String method, JSONArray headers, byte[] body, Predicate<String> allowed, boolean strict, HttpURLConnection[] live, Use<T> use) throws IOException {
        String url = address;
        for (int hop = 0; hop < 20; hop++) {
            if (!url.matches("(?i)https?://.*") || !allowed.test(url)) throw new IOException("Not allowed: " + Extension.originOf(url));
            URLConnection any = new URL(url).openConnection();
            HttpURLConnection c = (HttpURLConnection) any;
            live[0] = c;
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(20000);
                c.setReadTimeout(strict ? 60000 : 0);
                c.setUseCaches(false);
                c.setRequestMethod(method);
                c.setRequestProperty("User-Agent", Browser.USER_AGENT);
                for (int i = 0; headers != null && i < headers.length(); i++) {
                    JSONArray h = headers.optJSONArray(i);
                    if (h != null) c.setRequestProperty(h.optString(0), h.optString(1));
                }
                if (body != null) {
                    c.setDoOutput(true);
                    c.setFixedLengthStreamingMode(body.length);
                    c.getOutputStream().write(body);
                }
                int status = c.getResponseCode();
                String to = c.getHeaderField("Location");
                if (to != null && (status == 301 || status == 302 || status == 303 || status == 307 || status == 308)) {
                    String next;
                    try {
                        next = URI.create(url).resolve(to).toString();
                    } catch (IllegalArgumentException e) {
                        next = new URL(new URL(url), to).toString();
                    }
                    if (!Extension.originOf(next).equals(Extension.originOf(url))) headers = without(headers, "authorization", "cookie");
                    if (status == 303 || status < 303 && method.equals("POST")) {
                        method = method.equals("HEAD") ? "HEAD" : "GET";
                        body = null;
                        headers = without(headers, "content-type");
                    }
                    url = next;
                    continue;
                }
                if (strict && (status == 502 || status == 503 || status == 504)) throw new Busy("The server answered " + status);
                if (strict && status >= 400) throw new IOException(status == 404 ? "There is nothing at " + address : "The server answered " + status);
                return use.with(c);
            } finally {
                c.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    private static JSONArray without(JSONArray headers, String... names) {
        JSONArray kept = new JSONArray();
        for (int i = 0; headers != null && i < headers.length(); i++) {
            JSONArray h = headers.optJSONArray(i);
            boolean drop = h == null;
            for (String n : names) drop |= h != null && h.optString(0).equalsIgnoreCase(n);
            if (!drop) kept.put(h);
        }
        return kept;
    }

    /** One fetch() of an extension page, told to it piece by piece. Blocks until it ends. */
    static void stream(JSONObject request, String cookie, Predicate<String> allowed, HttpURLConnection[] live, Consumer<JSONObject> tell) {
        try {
            JSONArray headers = request.optJSONArray("headers");
            if (cookie != null) headers.put(Json.arr("Cookie", cookie));
            String b = Json.str(request, "body");
            byte[] body = request.has("body") && !request.isNull("body") ? Base64.getDecoder().decode(b) : null;
            String mode = Json.str(request, "redirect");
            String first = Json.str(request, "url");
            Predicate<String> check = mode.equals("error") ? u -> u.equals(first) && allowed.test(u) : allowed;
            open(first, Json.str(request, "method"), headers, body, check, false, live, c -> {
                JSONArray h = new JSONArray();
                for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
                    if (e.getKey() == null || e.getKey().matches("(?i)set-cookie2?|x-android-.*|content-encoding|content-length")) continue;
                    for (String v : e.getValue()) h.put(Json.arr(e.getKey(), v));
                }
                int status = c.getResponseCode();
                tell.accept(Json.obj("status", status, "statusText", c.getResponseMessage() == null ? "" : c.getResponseMessage(), "headers", h, "url", c.getURL().toString()));
                InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                byte[] buffer = new byte[49152];
                for (int n; in != null && (n = in.read(buffer)) > 0; ) {
                    tell.accept(Json.obj("data", Base64.getEncoder().encodeToString(n == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, n))));
                }
                tell.accept(Json.obj("done", true));
                return null;
            });
        } catch (IOException | RuntimeException e) {
            tell.accept(Json.obj("error", String.valueOf(e.getMessage())));
        }
    }

    /** Whether a policy's connect-src lets a page reach an address. */
    static boolean connects(String csp, String own, String url) {
        String[] sources = null;
        for (String name : new String[] {"connect-src", "default-src"}) {
            for (String d : csp.split(";")) {
                String[] w = d.trim().split("\\s+");
                if (sources == null && w[0].equalsIgnoreCase(name)) sources = java.util.Arrays.copyOfRange(w, 1, w.length);
            }
        }
        if (sources == null) return true;
        String origin = Extension.originOf(url);
        String scheme = origin.replaceFirst("://.*", "");
        for (String s : sources) {
            if (s.equals("*") || s.equalsIgnoreCase("'self'") && origin.equals(own) || s.equalsIgnoreCase(scheme + ":")) return true;
            if (s.startsWith("'") || s.endsWith(":")) continue;
            String full = s.contains("://") ? s : scheme + "://" + s;
            String regex = Match.regex(full.matches("[^:]+://[^/]+/.*[^/]") ? full : full.replaceFirst("/$", "") + "/*");
            if (regex != null && (url.contains("/") && (url + (url.equals(origin) ? "/" : "")).matches(regex))) return true;
        }
        return false;
    }
}
