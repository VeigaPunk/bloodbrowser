package app.bloodbrowser.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Match patterns of extension manifests, as regular expressions that Java and JavaScript both read. */
public final class Match {
    private Match() {}

    static final String ALL = "^(https?|ftp|file)://.*$";

    /** Null for a pattern that isn't one. */
    public static String regex(String pattern) {
        if (pattern.equals("<all_urls>")) return ALL;
        int cut = pattern.indexOf("://");
        if (cut < 0) return null;
        String scheme = pattern.substring(0, cut);
        String rest = pattern.substring(cut + 3);
        int slash = rest.indexOf('/');
        String host = (slash < 0 ? rest : rest.substring(0, slash)).toLowerCase(Locale.ROOT);
        String path = slash < 0 ? "/*" : rest.substring(slash);
        if (!scheme.matches("\\*|https?|wss?|ftp|file")) return null;
        String s = scheme.equals("*") ? "https?" : scheme;
        String h;
        if (scheme.equals("file")) h = "";
        else if (host.equals("*") || host.equals("*:*")) h = "[^/]+";
        else {
            if (host.isEmpty()) return null;
            String port = "(:\\d+)?";
            int colon = host.lastIndexOf(':');
            if (colon > 0 && host.substring(colon + 1).matches("\\d+|\\*")) {
                if (!host.endsWith("*")) port = host.substring(colon);
                host = host.substring(0, colon);
            }
            boolean below = host.startsWith("*.");
            if (below) host = host.substring(2);
            if (host.contains("*") || !host.matches("[a-z0-9.\\-_\\[\\]:]+")) return null;
            h = (below ? "([^/]+\\.)?" : "") + escape(host) + port;
        }
        return "^" + s + "://" + h + glob(path) + "$";
    }

    static String glob(String text) {
        StringBuilder b = new StringBuilder();
        for (char c : text.toCharArray()) b.append(c == '*' ? ".*" : escape(String.valueOf(c)));
        return b.toString();
    }

    /** include_globs, where ? is one character. */
    static String globs(String text) {
        StringBuilder b = new StringBuilder("^");
        for (char c : text.toCharArray()) b.append(c == '*' ? ".*" : c == '?' ? "." : escape(String.valueOf(c)));
        return b.append("$").toString();
    }

    private static String escape(String s) {
        return s.replaceAll("([\\\\.+*?^$()\\[\\]{}|/])", "\\\\$1").replace("\\/", "/");
    }

    public static List<String> regexes(Collection<String> patterns) {
        List<String> list = new ArrayList<>();
        for (String p : patterns) {
            String r = regex(p);
            if (r != null) list.add(r);
        }
        return list;
    }

    public static boolean any(Collection<String> patterns, String url) {
        String bare = url.replaceFirst("#.*", "");
        for (String r : regexes(patterns)) if (Pattern.compile(r).matcher(bare).matches()) return true;
        return false;
    }
}
