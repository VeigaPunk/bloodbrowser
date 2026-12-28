package app.bloodbrowser;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The pages of the last weeks, for the address field. Used on the main thread. */
final class History {
    record Page(String url, String title) {}

    private static final int MOST = 500;
    private final File file;
    private final Map<String, String> pages = new LinkedHashMap<>();
    private final ExecutorService disk = Executors.newSingleThreadExecutor();

    History(File file) {
        this.file = file;
        try {
            JSONArray a = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) pages.put(a.getJSONObject(i).getString("url"), a.getJSONObject(i).optString("title"));
        } catch (IOException | JSONException e) {
            // None yet.
        }
    }

    void add(String url, String title) {
        if (!url.startsWith("http") || title.equals(pages.get(url)) && url.equals(last())) return;
        pages.remove(url);
        pages.put(url, title);
        if (pages.size() > MOST) pages.remove(pages.keySet().iterator().next());
        save();
    }

    private String last() {
        String l = null;
        for (String u : pages.keySet()) l = u;
        return l;
    }

    void clear() {
        pages.clear();
        save();
    }

    private void save() {
        JSONArray a = new JSONArray();
        pages.forEach((u, t) -> {
            try {
                a.put(new JSONObject().put("url", u).put("title", t));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        });
        String text = a.toString();
        disk.execute(() -> {
            try {
                EngineFolder.write(file, text);
            } catch (IOException e) {
                // Only the suggestions are lost.
            }
        });
    }

    /** The newest pages whose address or title holds every word. */
    List<Page> find(String text, int most) {
        String[] words = text.toLowerCase(Locale.getDefault()).trim().split("\\s+");
        List<Map.Entry<String, String>> all = new ArrayList<>(pages.entrySet());
        List<Page> found = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0 && found.size() < most; i--) {
            String in = (all.get(i).getKey() + " " + all.get(i).getValue()).toLowerCase(Locale.getDefault());
            boolean fits = true;
            for (String w : words) fits &= in.contains(w);
            if (fits) found.add(new Page(all.get(i).getKey(), all.get(i).getValue()));
        }
        return found;
    }
}
