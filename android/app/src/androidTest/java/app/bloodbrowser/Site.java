package app.bloodbrowser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A few pages on the loopback, so that most tests need nobody else's site. */
final class Site {
    final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final ServerSocket server;

    Site() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> answer(s)).start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getLocalPort() + path;
    }

    void page(String path, String html) {
        files.put(path, ("<!doctype html><meta name=viewport content='width=device-width'>" + html).getBytes(StandardCharsets.UTF_8));
    }

    private void answer(Socket s) {
        try (Socket c = s; InputStream in = c.getInputStream(); OutputStream out = c.getOutputStream()) {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            for (int b; !head.toString().endsWith("\r\n\r\n") && (b = in.read()) >= 0; ) head.write(b);
            String[] lines = head.toString().split("\r\n");
            String path = lines[0].split(" ")[1].replaceFirst("\\?.*", "");
            byte[] body = files.get(path);
            String type = path.endsWith(".webm") ? "video/webm" : path.endsWith(".js") ? "text/javascript" : "text/html; charset=utf-8";
            if (body == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
                return;
            }
            int from = 0;
            String status = "200 OK", range = "";
            for (String l : lines) {
                if (!l.toLowerCase().startsWith("range: bytes=")) continue;
                from = Integer.parseInt(l.substring(13).replaceFirst("-.*", ""));
                status = "206 Partial Content";
                range = "Content-Range: bytes " + from + "-" + (body.length - 1) + "/" + body.length + "\r\n";
            }
            out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n" + range + "Accept-Ranges: bytes\r\nContent-Length: " + (body.length - from) + "\r\nConnection: close\r\n\r\n").getBytes());
            out.write(body, from, body.length - from);
        } catch (IOException e) {
            // The browser hung up.
        }
    }
}
