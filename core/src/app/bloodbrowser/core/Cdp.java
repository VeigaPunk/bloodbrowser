package app.bloodbrowser.core;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The DevTools protocol over a pair of pipes, messages ending in NUL. Answers and events reach
 * their callers on {@code loop}, in the order the engine sent them. No port is opened, so no
 * other app can talk to this engine.
 */
public final class Cdp {
    public interface Listener {
        void event(String session, String method, JSONObject params);
    }

    public static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message);
        }
    }

    private record Call(String method, CompletableFuture<JSONObject> result) {}

    /** Pictures are taken out of their message before it's parsed: they arrive under this name. */
    public static final String BYTES = "bytes";
    private static final byte[] DATA = "\"data\":\"".getBytes(StandardCharsets.US_ASCII);

    private final InputStream in;
    private final OutputStream out;
    private final Executor loop;
    private final Map<Integer, Call> calls = new ConcurrentHashMap<>();
    private final AtomicInteger next = new AtomicInteger();
    private volatile Listener listener = (s, m, p) -> {};
    private volatile Runnable ended = () -> {};
    private volatile boolean closed;

    public Cdp(InputStream in, OutputStream out, Executor loop) {
        this.in = in;
        this.out = out;
        this.loop = loop;
    }

    public void start(Listener listener, Runnable ended) {
        this.listener = listener;
        this.ended = ended;
        Thread reader = new Thread(this::read, "blood-reader");
        reader.setDaemon(true);
        reader.start();
    }

    public CompletableFuture<JSONObject> send(String session, String method, Object... params) {
        return send(session, method, Json.obj(params));
    }

    public CompletableFuture<JSONObject> send(String session, String method, JSONObject params) {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        int id = next.incrementAndGet();
        calls.put(id, new Call(method, result));
        byte[] bytes = Json.obj("id", id, "method", method, "params", params, "sessionId", session).toString().getBytes(StandardCharsets.UTF_8);
        try {
            synchronized (out) {
                if (closed) throw new IOException("the engine has stopped");
                out.write(bytes);
                out.write(0);
                out.flush();
            }
        } catch (IOException e) {
            calls.remove(id);
            loop.execute(() -> result.completeExceptionally(new Failure(method + ": " + e.getMessage())));
        }
        return result;
    }

    private void read() {
        byte[] buffer = new byte[1 << 18];
        int have = 0, seen = 0;
        try {
            for (;;) {
                if (have == buffer.length) buffer = Arrays.copyOf(buffer, buffer.length * 2);
                int n = in.read(buffer, have, buffer.length - have);
                if (n < 0) break;
                have += n;
                int from = 0;
                for (int i = seen; i < have; i++) {
                    if (buffer[i] != 0) continue;
                    message(buffer, from, i);
                    from = i + 1;
                }
                System.arraycopy(buffer, from, buffer, 0, have - from);
                have -= from;
                seen = have;
            }
        } catch (IOException e) {
            // The engine has gone.
        }
        closed = true;
        loop.execute(() -> {
            for (Call c : calls.values()) c.result.completeExceptionally(new Failure("The engine has stopped"));
            calls.clear();
            ended.run();
        });
    }

    private void message(byte[] b, int from, int to) {
        byte[] picture = null;
        String text;
        int at = to - from > 32768 ? find(b, from, Math.min(to, from + 4096)) : -1;
        int end = at;
        if (at >= 0) {
            while (end < to && b[end] != '"') end++;
            try {
                picture = Base64.getDecoder().decode(Arrays.copyOfRange(b, at, end));
            } catch (IllegalArgumentException e) {
                at = -1; // Text, not a picture.
            }
        }
        if (at >= 0) {
            text = new String(b, from, at - from, StandardCharsets.UTF_8) + new String(b, end, to - end, StandardCharsets.UTF_8);
        } else {
            text = new String(b, from, to - from, StandardCharsets.UTF_8);
        }
        JSONObject m;
        try {
            m = Json.parse(text);
        } catch (IllegalArgumentException e) {
            return;
        }
        byte[] bytes = picture;
        loop.execute(() -> deliver(m, bytes));
    }

    private static int find(byte[] b, int from, int to) {
        outer:
        for (int i = from; i < to - DATA.length; i++) {
            for (int k = 0; k < DATA.length; k++) if (b[i + k] != DATA[k]) continue outer;
            return i + DATA.length;
        }
        return -1;
    }

    private void deliver(JSONObject m, byte[] bytes) {
        int id = m.optInt("id");
        if (id != 0) {
            Call call = calls.remove(id);
            if (call == null) return;
            JSONObject error = m.optJSONObject("error");
            if (error != null) {
                call.result.completeExceptionally(new Failure(call.method + ": " + Json.str(error, "message")));
                return;
            }
            JSONObject result = Json.at(m, "result");
            if (bytes != null) Json.put(result, BYTES, bytes);
            call.result.complete(result);
            return;
        }
        JSONObject params = Json.at(m, "params");
        if (bytes != null) Json.put(params, BYTES, bytes);
        listener.event(Json.str(m, "sessionId"), Json.str(m, "method"), params);
    }
}
