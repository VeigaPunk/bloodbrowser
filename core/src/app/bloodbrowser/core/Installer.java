package app.bloodbrowser.core;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Gets an extension from a file or an address and unpacks it beside the installed ones. */
public final class Installer {
    /** Unpacked and checked, waiting for a yes. */
    public static final class Candidate {
        public final Extension extension;
        /** The version it replaces; null for a new one. */
        public final String replaces;
        final File staging;

        Candidate(Extension extension, String replaces, File staging) {
            this.extension = extension;
            this.replaces = replaces;
            this.staging = staging;
        }
    }

    private static final long MOST = 256L << 20;
    private static final int MOST_FILES = 20000;
    private static final Pattern STORE = Pattern.compile("^https?://(?:chromewebstore\\.google\\.com|chrome\\.google\\.com/webstore)/detail/(?:[^/?#]+/)?([a-p]{32})(?:[/?#].*)?$");
    private static final Pattern EDGE = Pattern.compile("^https?://microsoftedge\\.microsoft\\.com/addons/detail/(?:[^/?#]+/)?([a-z]{32})(?:[/?#].*)?$");
    private static final Pattern FIREFOX = Pattern.compile("^https?://addons\\.mozilla\\.org/(?:[a-zA-Z-]+/)?(?:firefox|android)/addon/([^/?#]+)(?:[/?#].*)?$");
    private static final Pattern GREASY = Pattern.compile("^https?://(greasyfork|sleazyfork)\\.org/(?:[\\w-]+/)?scripts/(\\d+)(?:[-/?#].*)?$");
    private static final Pattern BLOB = Pattern.compile("^https?://github\\.com/([\\w.-]+/[\\w.-]+)/(?:blob|raw)/([^?#]+)(?:[?#].*)?$");
    private static final Pattern GITHUB = Pattern.compile("^(?:https?://)?(?:www\\.)?github\\.com/([\\w.-]+)/([\\w.-]+?)(?:\\.git)?(?:/tree/([^?#]+?))?/?(?:[?#].*)?$");
    private static final Pattern RELEASE = Pattern.compile("^(?:https?://)?(?:www\\.)?github\\.com/([\\w.-]+)/([\\w.-]+)/releases(?:/tag/([^/?#]+)|/latest)?/?(?:[?#].*)?$");
    private static final Pattern SHORT = Pattern.compile("^([\\w-]+)/([\\w.-]+)$");

    private final File dir;
    private final String lang;

    Installer(File dir, String lang) {
        this.dir = dir;
        this.lang = lang;
        Io.delete(new File(dir, ".staging"));
    }

    /** Whether an address is a page or a file that {@link #fetch} can install from. */
    public static boolean canInstall(String url) {
        return STORE.matcher(url).matches() || EDGE.matcher(url).matches() || FIREFOX.matcher(url).matches() || GREASY.matcher(url).matches() || isFile(url);
    }

    /** Whether an address can only be an extension or a user script; a zip or a plain script may be anything. */
    public static boolean isPackage(String url) {
        return canInstall(url) && !url.replaceFirst("[?#].*", "").toLowerCase(java.util.Locale.ROOT).matches("https?://.+(\\.zip|(?<!\\.user)\\.js)");
    }

    static boolean isFile(String url) {
        return url.replaceFirst("[?#].*", "").toLowerCase(java.util.Locale.ROOT).matches("https?://.+\\.(crx|xpi|zip|js)");
    }

    /** Whether an address is a repository, which may or may not hold an extension. */
    public static boolean isGitHub(String url) {
        Matcher m = GITHUB.matcher(url);
        return m.matches() || RELEASE.matcher(url).matches();
    }

    /** Downloads from a store page, a GitHub repository or a link to a file. */
    Candidate fetch(String address) throws IOException {
        String url = address.trim();
        Matcher m = STORE.matcher(url);
        if (m.matches()) return unpack(Net.get("https://clients2.google.com/service/update2/crx?response=redirect&prodversion=151.0&acceptformat=crx2,crx3&x=id%3D" + m.group(1) + "%26uc", MOST), url, m.group(1));
        m = EDGE.matcher(url);
        if (m.matches()) return unpack(Net.get("https://edge.microsoft.com/extensionwebstorebase/v1/crx?response=redirect&x=id%3D" + m.group(1) + "%26installsource%3Dondemand%26uc", MOST), url, m.group(1));
        m = FIREFOX.matcher(url);
        if (m.matches()) return unpack(Net.get("https://addons.mozilla.org/firefox/downloads/latest/" + m.group(1) + "/latest.xpi", MOST), url, null);
        m = GREASY.matcher(url);
        if (m.matches() && !isFile(url)) return unpack(Net.get("https://update." + m.group(1) + ".org/scripts/" + m.group(2) + "/script.user.js", MOST), url, null);
        m = BLOB.matcher(url);
        if (m.matches()) return unpack(Net.get("https://raw.githubusercontent.com/" + m.group(1) + "/" + m.group(2), MOST), url, null);
        m = RELEASE.matcher(url);
        if (m.matches()) return github(m.group(1), m.group(2), m.group(3), null, url);
        m = GITHUB.matcher(url);
        if (m.matches()) return github(m.group(1), m.group(2), null, m.group(3), url);
        m = SHORT.matcher(url);
        if (m.matches()) return github(m.group(1), m.group(2), null, null, "https://github.com/" + url);
        if (!url.contains("://")) url = "https://" + url;
        return unpack(Net.get(url, MOST), url, null);
    }

    /** A release's packed file when there is one, else the source as it is. */
    private Candidate github(String owner, String repo, String tag, String tree, String source) throws IOException {
        String home = owner + "/" + repo;
        if (tree == null) {
            List<String> assets = new ArrayList<>();
            try {
                JSONObject release = Json.parse(new String(Net.get("https://api.github.com/repos/" + home + "/releases/" + (tag == null ? "latest" : "tags/" + tag), 4 << 20), StandardCharsets.UTF_8));
                for (JSONObject a : Json.objects(release.optJSONArray("assets"))) {
                    String name = Json.str(a, "name").toLowerCase(java.util.Locale.ROOT);
                    if (name.matches(".*\\.(zip|crx|xpi)")) assets.add(Json.str(a, "browser_download_url"));
                }
            } catch (IOException | IllegalArgumentException e) {
                // No release, or GitHub answers no more questions for now: the source will do.
            }
            // One made for Chrome comes first, one made for Firefox last.
            assets.sort((a, b) -> rank(a) - rank(b));
            for (String a : assets) {
                try {
                    return unpack(Net.get(a, MOST), source, null);
                } catch (IOException e) {
                    // Not an extension; the next may be.
                }
            }
        }
        String ref = tree == null ? tag == null ? "HEAD" : "refs/tags/" + tag : tree;
        String below = "";
        if (tree != null && tree.contains("/")) {
            // The branch and then a folder, as far as an address can tell.
            below = tree.substring(tree.indexOf('/') + 1);
            ref = tree.substring(0, tree.indexOf('/'));
        }
        return unpack(Net.get("https://github.com/" + home + "/archive/" + ref + ".zip", MOST), source, null, below);
    }

    private static int rank(String url) {
        String n = url.substring(url.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
        if (n.contains("source") || n.contains("src")) return 3;
        if (n.contains("chrom") || n.endsWith(".crx")) return 0;
        return n.contains("firefox") || n.endsWith(".xpi") ? 2 : 1;
    }

    Candidate unpack(byte[] bytes, String source, String id) throws IOException {
        return unpack(bytes, source, id, "");
    }

    private Candidate unpack(byte[] bytes, String source, String id, String below) throws IOException {
        int start = 0;
        if (bytes.length > 16 && bytes[0] == 'C' && bytes[1] == 'r' && bytes[2] == '2' && bytes[3] == '4') {
            long a = word(bytes, 8);
            start = word(bytes, 4) == 2 ? (int) Math.min(bytes.length, 16 + a + word(bytes, 12)) : (int) Math.min(bytes.length, 12 + a);
        }
        if (bytes.length - start < 4 || bytes[start] != 'P' || bytes[start + 1] != 'K') {
            String text = new String(bytes, StandardCharsets.UTF_8);
            boolean named = source.replaceFirst("[?#].*", "").toLowerCase(java.util.Locale.ROOT).endsWith(".js");
            if (UserScript.hasHeader(text) || named && !text.trim().startsWith("<")) return script(text, source);
            throw new IOException("That's neither an extension (.zip, .crx, .xpi) nor a script (.js)");
        }

        // The manifest nearest the top marks the folder that is the extension.
        String root = null;
        String manifest = "manifest.json";
        String script = null;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes, start, bytes.length - start))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (++count > MOST_FILES) throw new IOException("It has too many files");
                String n = e.getName();
                if (script == null && n.endsWith(".user.js")) script = new String(Io.readAll(zip, 32 << 20), StandardCharsets.UTF_8);
                String file = n.substring(n.lastIndexOf('/') + 1);
                // Sources often keep one for each browser and pick when they are built.
                if (!file.matches("manifest([._-](chrome|chromium|firefox))?\\.json")) continue;
                if (!below.isEmpty() && !n.substring(n.indexOf('/') + 1).equals(below + "/" + file)) continue;
                if (!isManifest(Io.readAll(zip, 4 << 20))) continue;
                String r = n.substring(0, n.length() - file.length());
                int order = root == null ? -1 : Integer.compare(depth(r), depth(root));
                if (order == 0) order = Integer.compare(prefer(r + file), prefer(root + manifest));
                if (order < 0) {
                    root = r;
                    manifest = file;
                }
            }
        }
        if (root == null && script != null) return script(script, source);
        if (root == null) throw new IOException("There is no extension in it: no manifest.json");

        File staging = new File(new File(dir, ".staging"), Long.toHexString(System.nanoTime()));
        File files = new File(staging, "files");
        boolean kept = false;
        try {
            long total = 0;
            String base = files.getCanonicalPath() + File.separator;
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes, start, bytes.length - start))) {
                byte[] buffer = new byte[65536];
                for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                    if (e.isDirectory() || !e.getName().startsWith(root)) continue;
                    String n = e.getName().substring(root.length());
                    if (n.startsWith(".git/") || n.startsWith("node_modules/") || n.startsWith("__MACOSX/")) continue;
                    if (!manifest.equals("manifest.json") && n.equals("manifest.json")) continue;
                    if (n.equals(manifest)) n = "manifest.json";
                    File f = new File(files, n);
                    if (n.contains("\\") || Arrays.asList(n.split("/")).contains("..") || !f.getCanonicalPath().startsWith(base)) throw new IOException("It has a file with an unsafe name");
                    File parent = f.getParentFile();
                    if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Its files can't be written");
                    try (FileOutputStream out = new FileOutputStream(f)) {
                        for (int k; (k = zip.read(buffer)) > 0; ) {
                            total += k;
                            if (total > MOST) throw new IOException("It is larger than " + (MOST >> 20) + " MB");
                            out.write(buffer, 0, k);
                        }
                    }
                }
            }
            Candidate c = candidate(staging, id != null ? id : Extension.idOf(Extension.readManifest(new File(files, "manifest.json"))), source);
            kept = true;
            return c;
        } finally {
            if (!kept) Io.delete(staging);
        }
    }

    private Candidate script(String text, String source) throws IOException {
        File staging = new File(new File(dir, ".staging"), Long.toHexString(System.nanoTime()));
        boolean kept = false;
        try {
            String home = UserScript.home(text, source);
            String name = source.replaceFirst("[?#].*", "").replaceFirst(".*/", "");
            Candidate c = candidate(staging, UserScript.write(new File(staging, "files"), name.isEmpty() ? "Script" : name, text, home), home);
            kept = true;
            return c;
        } finally {
            if (!kept) Io.delete(staging);
        }
    }

    private Candidate candidate(File staging, String id, String source) throws IOException {
        Extension x = new Extension(staging, id, lang);
        Json.put(x.state, "source", source);
        File old = new File(new File(dir, id), "files/manifest.json");
        return new Candidate(x, old.isFile() ? Extension.readManifest(old).optString("version") : null, staging);
    }

    /** Puts a candidate in its place. What an older version stored and was granted stays. */
    Extension place(Candidate c) throws IOException {
        File home = new File(dir, c.extension.id);
        if (!home.isDirectory() && !home.mkdirs()) throw new IOException("Cannot create " + home);
        File files = new File(home, "files");
        File old = new File(home, "files.old");
        Io.delete(old);
        if (files.exists() && !files.renameTo(old)) throw new IOException("The older version can't be replaced");
        if (!new File(c.staging, "files").renameTo(files)) {
            old.renameTo(files);
            throw new IOException("Its files can't be moved");
        }
        Io.delete(old);
        Io.delete(c.staging);
        Extension e = new Extension(home, c.extension.id, lang);
        Json.put(e.state, "source", c.extension.source());
        e.save();
        return e;
    }

    void discard(Candidate c) {
        Io.delete(c.staging);
    }

    Map<String, Extension> installed() {
        Map<String, Extension> all = new LinkedHashMap<>();
        File[] dirs = dir.listFiles();
        if (dirs == null) return all;
        Arrays.sort(dirs);
        for (File d : dirs) {
            if (!d.getName().matches("[a-z]{32}")) continue;
            try {
                all.put(d.getName(), new Extension(d, d.getName(), lang));
            } catch (IOException | IllegalArgumentException e) {
                // Damaged; installing it again repairs it.
            }
        }
        return all;
    }

    private static boolean isManifest(byte[] bytes) {
        try {
            int v = Json.parse(Extension.withoutComments(new String(bytes, StandardCharsets.UTF_8))).optInt("manifest_version");
            return v == 2 || v == 3;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int depth(String path) {
        return path.length() - path.replace("/", "").length();
    }

    /** Between folders side by side, a build for Chrome is the one. */
    private static int prefer(String path) {
        return path.contains("chrom") ? 0 : path.contains("firefox") || path.contains("test") ? 2 : 1;
    }

    private static long word(byte[] b, int at) {
        return b[at] & 255L | (b[at + 1] & 255L) << 8 | (b[at + 2] & 255L) << 16 | (b[at + 3] & 255L) << 24;
    }
}
