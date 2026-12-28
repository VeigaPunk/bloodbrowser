package app.bloodbrowser.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Small helpers over org.json, which Android ships. */
public final class Json {
    private Json() {}

    /** An object from name, value, name, value... Null values are left out. */
    public static JSONObject obj(Object... pairs) {
        JSONObject o = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) put(o, (String) pairs[i], pairs[i + 1]);
        return o;
    }

    public static JSONObject put(JSONObject o, String name, Object value) {
        try {
            if (value != null) o.put(name, wrap(value));
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return o;
    }

    public static JSONArray arr(Object... values) {
        JSONArray a = new JSONArray();
        for (Object v : values) a.put(v == null ? JSONObject.NULL : wrap(v));
        return a;
    }

    private static Object wrap(Object v) {
        if (v instanceof Collection<?> c) return new JSONArray(c);
        if (v instanceof Map<?, ?> m) return new JSONObject(m);
        return v;
    }

    public static JSONObject parse(String text) {
        try {
            return new JSONObject(text);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Not a JSON object: " + e.getMessage());
        }
    }

    public static JSONObject copy(JSONObject o) {
        return parse(o.toString());
    }

    public static JSONObject at(JSONObject o, String name) {
        JSONObject v = o == null ? null : o.optJSONObject(name);
        return v == null ? new JSONObject() : v;
    }

    /** A string member; missing, null and other types give "". */
    public static String str(JSONObject o, String name) {
        Object v = o == null ? null : o.opt(name);
        return v instanceof String s ? s : "";
    }

    public static List<String> strings(JSONArray a) {
        List<String> list = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) if (a.opt(i) instanceof String s) list.add(s);
        return list;
    }

    public static List<JSONObject> objects(JSONArray a) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) if (a.opt(i) instanceof JSONObject o) list.add(o);
        return list;
    }

    public static List<String> names(JSONObject o) {
        List<String> list = new ArrayList<>();
        o.keys().forEachRemaining(list::add);
        return list;
    }

    /** A JavaScript literal for any JSON value. */
    public static String js(Object v) {
        if (v == null || v == JSONObject.NULL) return "null";
        String s = v instanceof String t ? JSONObject.quote(t) : v.toString();
        return s.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }
}
