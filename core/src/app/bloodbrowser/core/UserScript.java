package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A single JavaScript file as an extension of its own: it gets the same switch, permissions,
 * storage and updates. A header in the userscript format says where it runs; without one it runs
 * on every page, as if typed into the console.
 */
final class UserScript {
    private UserScript() {}

    private static final Pattern HEADER = Pattern.compile("//\\s*==UserScript==\\s*\\n(.*?)//\\s*==/UserScript==", Pattern.DOTALL);
    private static final Pattern LINE = Pattern.compile("^\\s*//\\s*@([\\w:-]+)(?:[ \\t]+(.*?))?\\s*$");
    private static final int MOST = 32 << 20;

    static boolean hasHeader(String text) {
        return HEADER.matcher(text).find();
    }

    /** Writes the script's folder, with what it requires, and gives its id. */
    static String write(File files, String name, String text, String source) throws IOException {
        Map<String, List<String>> h = new LinkedHashMap<>();
        Matcher m = HEADER.matcher(text.replace("\r\n", "\n"));
        boolean header = m.find();
        if (header) {
            for (String line : m.group(1).split("\n")) {
                Matcher l = LINE.matcher(line);
                if (l.matches()) h.computeIfAbsent(l.group(1), k -> new ArrayList<>()).add(l.group(2) == null ? "" : l.group(2));
            }
        }
        String title = first(h, "name", name.replaceFirst("(?i)(\\.user)?\\.js$", ""));
        List<String> grants = new ArrayList<>(h.getOrDefault("grant", List.of()));
        grants.removeIf(g -> g.isEmpty() || g.equals("none"));
        String into = first(h, "inject-into", "");
        boolean page = !into.equals("content") && (into.equals("page") || grants.isEmpty() || grants.equals(List.of("unsafeWindow")));

        List<String> code = new ArrayList<>();
        int n = 0;
        for (String r : h.getOrDefault("require", List.of())) {
            String file = "require" + ++n + ".js";
            Io.write(new File(files, file), Net.get(resolve(source, r), MOST));
            code.add(file);
        }
        Io.write(new File(files, "script.js"), text.getBytes(StandardCharsets.UTF_8));
        code.add("script.js");
        JSONObject resources = new JSONObject();
        for (String r : h.getOrDefault("resource", List.of())) {
            String[] w = r.trim().split("\\s+", 2);
            if (w.length < 2) continue;
            String file = "resource" + ++n + w[1].replaceFirst("[?#].*", "").replaceFirst(".*/", "").replaceFirst("^[^.]*", "").replaceAll("[^\\w.]", "");
            Io.write(new File(files, file), Net.get(resolve(source, w[1]), MOST));
            Json.put(resources, w[0], file);
        }

        List<String> matches = new ArrayList<>(), bad = new ArrayList<>();
        List<String> regexes = new ArrayList<>(), not = new ArrayList<>();
        for (String x : h.getOrDefault("match", List.of())) (Match.regex(x) == null ? bad : matches).add(x);
        for (String x : h.getOrDefault("include", List.of())) add(x, matches, regexes);
        List<String> none = new ArrayList<>();
        for (String x : h.getOrDefault("exclude", List.of())) add(x, none, not);
        for (String x : h.getOrDefault("exclude-match", List.of())) none.add(x);
        not.addAll(Match.regexes(none));
        if (matches.isEmpty() && regexes.isEmpty()) {
            if (!bad.isEmpty()) throw new IOException("Its @match isn't a pattern: " + bad.get(0));
            matches.add("*://*/*");
        }

        List<String> hosts = new ArrayList<>();
        for (String c : h.getOrDefault("connect", List.of())) {
            if (c.equals("*")) hosts.add("*://*/*");
            else if (c.matches("[\\w.-]+") && !c.equals("self")) hosts.add("*://*." + c + "/*");
        }
        String at = first(h, "run-at", "document-idle").replace('-', '_');
        JSONObject script = Json.obj("matches", matches, "regexes", regexes, "exclude", not, "js", code, "resources", resources,
                "world", page ? "MAIN" : "ISOLATED", "at", at.equals("document_body") ? "document_end" : at, "frames", !h.containsKey("noframes") && header,
                "grants", grants, "header", header ? m.group(0) : "", "namespace", first(h, "namespace", ""));
        JSONObject manifest = Json.obj("manifest_version", 3, "name", title, "version", first(h, "version", "1.0"), "description", first(h, "description", ""),
                "host_permissions", hosts, "permissions", new JSONArray(), "user_script", script);
        Io.write(new File(files, "manifest.json"), manifest.toString().getBytes(StandardCharsets.UTF_8));
        return Extension.idOf(("script:" + first(h, "namespace", "") + "\n" + title).getBytes(StandardCharsets.UTF_8));
    }

    /** Where to look for a newer one. */
    static String home(String text, String source) {
        Matcher m = Pattern.compile("(?m)^\\s*//\\s*@(?:downloadURL|updateURL)\\s+(https?://\\S+)").matcher(text);
        return source.startsWith("http") || !m.find() ? source : m.group(1).replaceFirst("\\.meta\\.js$", ".user.js");
    }

    private static void add(String x, List<String> patterns, List<String> regexes) {
        if (x.length() > 2 && x.startsWith("/") && x.endsWith("/")) regexes.add(x.substring(1, x.length() - 1));
        else if (x.equals("*")) patterns.add("*://*/*");
        else if (Match.regex(x) != null) patterns.add(x);
        else if (!x.isEmpty()) regexes.add("^" + Match.glob(x) + "$");
    }

    private static String first(Map<String, List<String>> h, String key, String otherwise) {
        List<String> l = h.get(key);
        return l == null || l.get(0).isEmpty() ? otherwise : l.get(0);
    }

    private static String resolve(String source, String to) throws IOException {
        if (to.matches("(?i)https?://.*")) return to;
        if (!source.startsWith("http")) throw new IOException("It needs " + to + ", which can only be found from its web address");
        return URI.create(source).resolve(to).toString();
    }

    /** The script and what it requires as one function body, with GM_ functions when it asked for them. */
    static String body(Extension e) throws IOException {
        JSONObject s = Json.at(e.manifest, "user_script");
        StringBuilder b = new StringBuilder();
        for (String f : Json.strings(s.optJSONArray("js"))) {
            File file = e.file(f);
            if (file != null) b.append(Io.text(file)).append("\n;\n");
        }
        if (Json.str(s, "world").equals("MAIN")) return "const unsafeWindow = window;\n" + b;
        JSONObject resources = new JSONObject();
        JSONObject named = Json.at(s, "resources");
        for (String n : Json.names(named)) {
            File file = e.file(named.optString(n));
            if (file != null) Json.put(resources, n, Json.obj("type", Session.mime(file.getName()), "data", java.util.Base64.getEncoder().encodeToString(Io.read(file))));
        }
        JSONObject info = Json.obj("name", e.name(), "version", e.version(), "description", e.description(), "namespace", Json.str(s, "namespace"),
                "header", Json.str(s, "header"), "grant", s.opt("grants"), "resources", resources);
        return "(" + Io.resource("gm.js") + ")(" + Json.js(info) + ", function (" + NAMES + ") {\n" + b + "\n});";
    }

    static final String NAMES = "GM, GM_info, GM_getValue, GM_setValue, GM_deleteValue, GM_listValues, GM_addValueChangeListener, GM_removeValueChangeListener, "
            + "GM_xmlhttpRequest, GM_addStyle, GM_addElement, GM_openInTab, GM_setClipboard, GM_registerMenuCommand, GM_unregisterMenuCommand, "
            + "GM_notification, GM_getResourceText, GM_getResourceURL, GM_download, GM_log, unsafeWindow";
}
