package app.bloodbrowser;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Sites' little pictures for the list of tabs. */
final class Icons {
    private static final LruCache<String, Bitmap> KEPT = new LruCache<>(100);
    private static final ExecutorService LOADER = Executors.newFixedThreadPool(3);

    private Icons() {}

    static void show(String url, ImageView in) {
        if (url.isEmpty()) return;
        Bitmap b = KEPT.get(url);
        if (b != null) {
            put(in, b);
            return;
        }
        LOADER.execute(() -> {
            try {
                byte[] bytes = url.startsWith("data:") ? Base64.getMimeDecoder().decode(url.substring(url.indexOf(',') + 1)) : get(url);
                Bitmap got = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (got == null) return;
                Bitmap small = got.getWidth() > 96 ? Bitmap.createScaledBitmap(got, 96, 96, true) : got;
                KEPT.put(url, small);
                App.MAIN.post(() -> put(in, small));
            } catch (IOException | IllegalArgumentException e) {
                // The plain icon stays.
            }
        });
    }

    private static void put(ImageView v, Bitmap b) {
        v.setImageTintList(null);
        v.setImageBitmap(b);
    }

    private static byte[] get(String url) throws IOException {
        if (!url.startsWith("http")) throw new IOException("Not a picture's address");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0 && out.size() < 1 << 20; ) out.write(b, 0, n);
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }
}
