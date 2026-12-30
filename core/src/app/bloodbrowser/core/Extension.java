package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** One unpacked extension: what its manifest says and what it was given. */
public final class Extension {
    /** Names under .invalid never resolve, so a page can't be made to look like an extension's. */
    static final String HOST = ".blood.invalid";
    static final String BACKGROUND = "/_generated_background_page.html";
    static final String API = "/__blood_api.js";

    private static final Set<String> APIS = new HashSet<>(Arrays.asList(("activeTab alarms background clipboardRead clipboardWrite "
            + "contextMenus cookies downloads favicon menus notifications offscreen scripting sidePanel storage tabs "
            + "unlimitedStorage webNavigation").split(" ")));

    public final String id;
    public final String origin;
    final File root;
    final File files;
    final JSONObject manifest;
    final JSONObject messages;
    final JSONObject state;
    final String lang;

    // What runs, while it runs.
    int generation;
    ExtensionPage background;
    boolean ready;
    final List<Runnable> held = new ArrayList<>();
    final Map<Integer, String> grants = new HashMap<>();
    final JSONObject session = new JSONObject();
    final Map<String, JSONObject> menus = new java.util.LinkedHashMap<>();
    final Map<Integer, JSONObject> actions = new HashMap<>();
    final Map<Integer, JSONObject> panels = new HashMap<>();
    boolean sessionOpen;
    boolean localClosed;

    Extension(File root, String id, String lang) throws IOException {
        this.root = root;
        this.id = id;
        this.lang = lang;
        origin = "https://" + id + HOST;
        files = new File(root, "files");
        JSONObject raw = readManifest(new File(files, "manifest.json"));
        messages = readMessages(raw);
        manifest = (JSONObject) localized(raw);
        File s = new File(root, "state.json");
        state = s.isFile() ? Json.parse(Io.text(s)) : new JSONObject();
        if (Json.str(manifest, "name").isEmpty()) throw new IOException("Its manifest has no name");
        int version = manifest.optInt("manifest_version");
        if (version != 2 && version != 3) throw new IOException("It uses manifest version " + version + "; versions 2 and 3 work here");
    }

    /* What people read */

    public String name() { return Json.str(manifest, "name"); }
    public String version() { return manifest.optString("version"); }
    public String description() { return Json.str(manifest, "description"); }
    public String source() { return Json.str(state, "source"); }
    public boolean enabled() { return state.optBoolean("enabled", true); }
    /** A single JavaScript file rather than a packed extension. */
    public boolean isScript() { return manifest.has("user_script"); }

    /** Where a script runs, as match patterns; the person can change them. */
    public List<String> sites() {
        List<String> own = Json.strings(state.optJSONArray("sites"));
        own.removeIf(s -> s.trim().isEmpty());
        if (!own.isEmpty()) return own;
        JSONObject s = Json.at(manifest, "user_script");
        List<String> list = Json.strings(s.optJSONArray("matches"));
        for (String r : Json.strings(s.optJSONArray("regexes"))) list.add("/" + r + "/");
        return list;
    }

    public boolean hasOptions() { return optionsPage() != null; }
    public boolean hasAction() { return actionManifest() != null || panelPage(-1) != null; }
    public boolean hasPanel() { return panelPage(-1) != null; }

    /** The icon nearest above a size in pixels; null without one. */
    public File icon(int size) {
        JSONObject icons = manifest.optJSONObject("icons");
        if (icons == null || icons.length() == 0) {
            JSONObject a = actionManifest();
            Object d = a == null ? null : a.opt("default_icon");
            if (d instanceof String s) return file(s);
            icons = d instanceof JSONObject o ? o : new JSONObject();
        }
        String best = null;
        int bestSize = 0;
        for (String key : Json.names(icons)) {
            int n;
            try { n = Integer.parseInt(key); } catch (NumberFormatException e) { continue; }
            if (icons.optString(key).endsWith(".svg")) continue;
            if (best == null || (bestSize < size ? n > bestSize : n >= size && n < bestSize)) {
                best = icons.optString(key);
                bestSize = n;
            }
        }
        return best == null ? null : file(best);
    }

    private static final Map<String, String> GRANT_WORDS = Map.of(
            "tabs", "See the addresses and titles of your tabs",
            "activeTab", "Read the page you're on when you use it",
            "cookies", "Read and change cookies of the sites it may use",
            "downloads", "Save files to your device",
            "notifications", "Show notifications",
            "webNavigation", "See which pages you visit",
            "clipboardRead", "Read what you copy and paste",
            "clipboardWrite", "Change what you copy and paste",
            "bookmarks", "Read and change your bookmarks",
            "history", "Read and change your browsing history");

    /** What one permission lets an extension do, or its name when there are no words for it. */
    public static String grantInWords(String permission) {
        return GRANT_WORDS.getOrDefault(permission, permission);
    }

    /** One line for each thing it may do. */
    public List<String> grantsInWords() {
        List<String> list = new ArrayList<>();
        List<String> hosts = new ArrayList<>(hosts());
        for (JSONObject s : Json.objects(manifest.optJSONArray("content_scripts"))) hosts.addAll(Json.strings(s.optJSONArray("matches")));
        if (isScript()) hosts.addAll(sites());
        Set<String> names = new LinkedHashSet<>();
        boolean all = false;
        for (String h : hosts) {
            String r = Match.regex(h);
            if (r == null) continue;
            if (h.equals("<all_urls>") || h.matches("(\\*|https?)://\\*/.*")) all = true;
            else names.add(h.replaceFirst("^[^:]*://", "").replaceFirst("/.*", "").replaceFirst("^\\*\\.", ""));
        }
        if (all) list.add("Read and change your data on all websites");
        else if (!names.isEmpty()) list.add("Read and change your data on " + String.join(", ", names));
        for (String p : permissions()) if (GRANT_WORDS.containsKey(p) && !(all && p.equals("activeTab"))) list.add(grantInWords(p));
        return list;
    }

    /** Parts of the API it asks for that aren't here, by name. */
    public List<String> missing() {
        List<String> list = new ArrayList<>();
        if (isScript()) {
            String grants = String.valueOf(Json.at(manifest, "user_script").opt("grants"));
            for (String g : grants.replaceAll("[\\[\\]\"]", "").split(",")) {
                if (!g.isEmpty() && !g.startsWith("GM.") && !g.startsWith("window.") && !UserScript.NAMES.contains(g)) list.add(g);
            }
            if (grants.contains("\"unsafeWindow\"") && !Json.str(Json.at(manifest, "user_script"), "world").equals("MAIN")) list.add("unsafeWindow");
        }
        for (String p : permissions()) if (!APIS.contains(p)) list.add(p);
        if (manifest.has("chrome_url_overrides")) list.add("new tab page");
        if (manifest.has("devtools_page")) list.add("developer tools");
        return list;
    }

    /* Permissions */

    private static boolean isHost(String p) {
        return p.equals("<all_urls>") || p.contains("://");
    }

    List<String> permissions() {
        Set<String> set = new LinkedHashSet<>();
        for (String p : Json.strings(manifest.optJSONArray("permissions"))) if (!isHost(p)) set.add(p);
        for (String p : Json.strings(state.optJSONArray("granted"))) if (!isHost(p)) set.add(p);
        return new ArrayList<>(set);
    }

    List<String> hosts() {
        Set<String> set = new LinkedHashSet<>(Json.strings(manifest.optJSONArray("host_permissions")));
        for (String p : Json.strings(manifest.optJSONArray("permissions"))) if (isHost(p)) set.add(p);
        for (String p : Json.strings(state.optJSONArray("granted"))) if (isHost(p)) set.add(p);
        return new ArrayList<>(set);
    }

    List<String> optional() {
        List<String> list = Json.strings(manifest.optJSONArray("optional_permissions"));
        list.addAll(Json.strings(manifest.optJSONArray("optional_host_permissions")));
        return list;
    }

    boolean may(String permission) {
        return permissions().contains(permission);
    }

    boolean mayReach(String url) {
        return Match.any(hosts(), url);
    }

    /** Whether it may touch a document in a tab. */
    boolean mayTouch(int tab, String url) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        if (originOf(url).endsWith(HOST)) return false;
        return mayReach(url) || originOf(url).equals(grants.get(tab));
    }

    /* Pages */

    JSONObject actionManifest() {
        for (String k : new String[] {"action", "browser_action", "page_action"}) {
            JSONObject a = manifest.optJSONObject(k);
            if (a != null) return a;
        }
        return null;
    }

    String optionsPage() {
        String page = Json.str(Json.at(manifest, "options_ui"), "page");
        if (page.isEmpty()) page = Json.str(manifest, "options_page");
        return page.isEmpty() ? null : page;
    }

    /** The side panel for a tab, or the general one; null when it has none or turned it off. */
    String panelPage(int tab) {
        JSONObject own = panels.get(tab);
        JSONObject general = panels.get(-1);
        JSONObject o = own != null ? own : general;
        if (o != null && !o.optBoolean("enabled", true)) return null;
        String path = own == null ? "" : Json.str(own, "path");
        if (path.isEmpty() && general != null) path = Json.str(general, "path");
        if (path.isEmpty()) path = Json.str(Json.at(manifest, "side_panel"), "default_path");
        if (path.isEmpty()) path = Json.str(Json.at(manifest, "sidebar_action"), "default_panel");
        return path.isEmpty() ? null : path;
    }

    /** A detail of its button: what was set for the tab, else for all tabs, else the manifest's. */
    Object actionDetail(int tab, String name, Object otherwise) {
        for (int t : new int[] {tab, -1}) {
            JSONObject o = actions.get(t);
            if (o != null && o.has(name)) return o.opt(name);
        }
        return otherwise;
    }

    String popup(int tab) {
        JSONObject a = actionManifest();
        String page = String.valueOf(actionDetail(tab, "popup", a == null ? "" : Json.str(a, "default_popup")));
        return page.isEmpty() ? null : page;
    }

    public String badge(int tab) {
        return String.valueOf(actionDetail(tab, "text", ""));
    }

    public String title(int tab) {
        JSONObject a = actionManifest();
        String t = String.valueOf(actionDetail(tab, "title", a == null ? "" : Json.str(a, "default_title")));
        return t.isEmpty() ? name() : t;
    }

    boolean hasBackground() {
        return manifest.optJSONObject("background") != null;
    }

    /** Where the background runs: its own page, or one made around its scripts. */
    String backgroundPage() {
        String page = Json.str(Json.at(manifest, "background"), "page");
        return page.isEmpty() ? BACKGROUND : page;
    }

    private static final java.util.regex.Pattern IMPORT = java.util.regex.Pattern.compile("importScripts\\s*\\(([^)]*)\\)");
    private static final java.util.regex.Pattern LITERAL = java.util.regex.Pattern.compile("[\"'`]([^\"'`$]+)[\"'`]");

    String generatedBackground() throws IOException {
        JSONObject b = Json.at(manifest, "background");
        Set<String> scripts = new LinkedHashSet<>();
        String worker = Json.str(b, "service_worker");
        boolean module = Json.str(b, "type").equals("module");
        if (worker.isEmpty()) scripts.addAll(Json.strings(b.optJSONArray("scripts")));
        else if (module) scripts.add(worker);
        else imports("/" + worker.replaceFirst("^/", ""), scripts, 0);
        StringBuilder html = new StringBuilder("<!DOCTYPE html><meta charset=\"utf-8\"><title>Background</title>");
        for (String s : scripts) {
            html.append("<script").append(module ? " type=\"module\"" : "").append(" src=\"/")
                    .append(attribute(s.replaceFirst("^/", ""))).append("\"></script>");
        }
        return html.toString();
    }

    /** A worker's importScripts() is synchronous; a page loads the same files before the worker's own. */
    private void imports(String script, Set<String> into, int depth) throws IOException {
        File f = file(script);
        if (into.contains(script) || f == null || depth > 8) return;
        java.util.regex.Matcher m = IMPORT.matcher(Io.text(f));
        while (m.find()) {
            java.util.regex.Matcher l = LITERAL.matcher(m.group(1));
            while (l.find()) {
                try {
                    imports(URI.create(origin + script).resolve(l.group(1)).getPath(), into, depth + 1);
                } catch (IllegalArgumentException e) {
                    // Not a path.
                }
            }
        }
        into.add(script);
    }

    static String attribute(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    String csp() {
        Object c = manifest.opt("content_security_policy");
        String s = c instanceof String t ? t : c instanceof JSONObject o ? Json.str(o, "extension_pages") : "";
        return s.isEmpty() ? "script-src 'self'; object-src 'self'" : s;
    }

    /** Whether pages of a site may load a file of this extension. */
    boolean accessible(String path, String page) {
        JSONArray list = manifest.optJSONArray("web_accessible_resources");
        for (int i = 0; list != null && i < list.length(); i++) {
            Object x = list.opt(i);
            List<String> resources = x instanceof String s ? List.of(s) : x instanceof JSONObject o ? Json.strings(o.optJSONArray("resources")) : List.of();
            boolean site = x instanceof String || x instanceof JSONObject o && Match.any(Json.strings(o.optJSONArray("matches")), page);
            if (!site) continue;
            for (String r : resources) if (path.substring(1).matches(Match.glob(r.replaceFirst("^/", "")))) return true;
        }
        return false;
    }

    /** A file inside the extension; null for anything else. */
    File file(String path) {
        String p = path.replaceFirst("[?#].*", "").replaceFirst("^/+", "");
        if (p.isEmpty() || p.contains("\\") || p.contains("\0") || Arrays.asList(p.split("/")).contains("..")) return null;
        File f = new File(files, p);
        return f.isFile() ? f : null;
    }

    /* Reading */

    static JSONObject readManifest(File f) throws IOException {
        try {
            return Json.parse(withoutComments(Io.text(f)));
        } catch (IllegalArgumentException e) {
            throw new IOException("Its manifest can't be read: " + e.getMessage());
        }
    }

    static String withoutComments(String s) {
        StringBuilder b = new StringBuilder();
        boolean quoted = false;
        for (int i = s.startsWith("\uFEFF") ? 1 : 0; i < s.length(); i++) {
            char c = s.charAt(i);
            char n = i + 1 < s.length() ? s.charAt(i + 1) : 0;
            if (quoted) {
                b.append(c);
                if (c == '\\' && n != 0) { b.append(n); i++; }
                else if (c == '"') quoted = false;
            } else if (c == '/' && n == '/') {
                while (i < s.length() && s.charAt(i) != '\n') i++;
                b.append('\n');
            } else if (c == '/' && n == '*') {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? s.length() : end + 1;
            } else {
                if (c == '"') quoted = true;
                b.append(c);
            }
        }
        return b.toString();
    }

    private JSONObject readMessages(JSONObject raw) {
        JSONObject all = new JSONObject();
        String fallback = Json.str(raw, "default_locale");
        if (fallback.isEmpty()) return all;
        String l = lang.replace('-', '_');
        for (String locale : new String[] {fallback, l.replaceFirst("_.*", ""), l}) {
            File f = file("_locales/" + locale + "/messages.json");
            if (f == null) continue;
            try {
                JSONObject m = Json.parse(withoutComments(Io.text(f)));
                for (String key : Json.names(m)) {
                    JSONObject x = m.optJSONObject(key);
                    if (x == null) continue;
                    JSONObject places = x.optJSONObject("placeholders");
                    JSONObject lower = new JSONObject();
                    if (places != null) for (String p : Json.names(places)) Json.put(lower, p.toLowerCase(Locale.ROOT), places.opt(p));
                    Json.put(all, key.toLowerCase(Locale.ROOT), Json.obj("message", Json.str(x, "message"), "placeholders", lower));
                }
            } catch (IOException | IllegalArgumentException e) {
                // The other languages remain.
            }
        }
        return all;
    }

    private static final java.util.regex.Pattern MSG = java.util.regex.Pattern.compile("__MSG_([A-Za-z0-9_@]+)__");

    private Object localized(Object v) {
        if (v instanceof String s) {
            java.util.regex.Matcher m = MSG.matcher(s);
            StringBuffer b = new StringBuffer();
            while (m.find()) {
                m.appendReplacement(b, java.util.regex.Matcher.quoteReplacement(Json.str(messages.optJSONObject(m.group(1).toLowerCase(Locale.ROOT)), "message")));
            }
            return m.appendTail(b).toString();
        }
        if (v instanceof JSONObject o) {
            JSONObject n = new JSONObject();
            for (String k : Json.names(o)) Json.put(n, k, localized(o.opt(k)));
            return n;
        }
        if (v instanceof JSONArray a) {
            JSONArray n = new JSONArray();
            for (int i = 0; i < a.length(); i++) n.put(localized(a.opt(i)));
            return n;
        }
        return v;
    }

    boolean firefox() {
        return (manifest.has("browser_specific_settings") || manifest.has("applications"))
                && Json.str(Json.at(manifest, "background"), "service_worker").isEmpty() && !manifest.has("minimum_chrome_version");
    }

    void save() {
        try {
            Io.write(new File(root, "state.json"), state.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // Out of space: what is set lasts until the app ends.
        }
    }

    JSONObject area(String name) {
        if (name.equals("session")) return session;
        return areas.computeIfAbsent(name, n -> {
            try {
                return Json.parse(Io.text(new File(root, n + ".json")));
            } catch (IOException | IllegalArgumentException e) {
                return new JSONObject();
            }
        });
    }

    private final Map<String, JSONObject> areas = new HashMap<>();

    void saveArea(String name) throws IOException {
        if (!name.equals("session")) Io.write(new File(root, name + ".json"), area(name).toString().getBytes(StandardCharsets.UTF_8));
    }

    /** As Chrome names one: from its key when the manifest has one. */
    static String idOf(JSONObject manifest) {
        String key = Json.str(manifest, "key").replaceAll("\\s", "");
        if (!key.isEmpty()) {
            try {
                return idOf(Base64.getDecoder().decode(key));
            } catch (IllegalArgumentException e) {
                // Not a key.
            }
        }
        JSONObject own = manifest.has("browser_specific_settings") ? Json.at(manifest, "browser_specific_settings") : Json.at(manifest, "applications");
        String gecko = Json.str(Json.at(own, "gecko"), "id");
        return idOf((gecko.isEmpty() ? "name:" + Json.str(manifest, "name") : "gecko:" + gecko).getBytes(StandardCharsets.UTF_8));
    }

    static String idOf(byte[] key) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(key);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 16; i++) b.append((char) ('a' + (h[i] >> 4 & 15))).append((char) ('a' + (h[i] & 15)));
            return b.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String originOf(String url) {
        java.util.regex.Matcher m = ORIGIN.matcher(url);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : "null";
    }

    private static final java.util.regex.Pattern ORIGIN = java.util.regex.Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*://[^/?#]+)");
}
