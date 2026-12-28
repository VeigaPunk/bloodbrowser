package app.bloodbrowser.core;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The engine's way out. Android has no resolv.conf, so the engine can't look names up; it hands
 * names to this SOCKS5 server on the loopback, and the system resolves them, with its private
 * DNS and VPN. A password only the engine gets keeps other apps from using it.
 */
public final class Socks implements Closeable {
    private final ServerSocket server;
    private final String password;
    private final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "blood-socks");
        t.setDaemon(true);
        return t;
    });

    public Socks() throws IOException {
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        password = hex(b);
        server = new ServerSocket(0, 256, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        threads.execute(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    threads.execute(() -> serve(s));
                } catch (IOException e) {
                    // Closed, or one connection that failed.
                }
            }
        });
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    public String url() {
        return "socks5://blood:" + password + "@127.0.0.1:" + server.getLocalPort();
    }

    private void serve(Socket client) {
        try (client) {
            client.setTcpNoDelay(true);
            client.setSoTimeout(20000);
            DataInputStream in = new DataInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            if (in.readByte() != 5) return;
            byte[] methods = new byte[in.readUnsignedByte()];
            in.readFully(methods);
            boolean can = false;
            for (byte m : methods) can |= m == 2;
            out.write(new byte[] {5, (byte) (can ? 2 : 255)});
            if (!can || in.readByte() != 1) return;
            in.readFully(new byte[in.readUnsignedByte()]);
            byte[] given = new byte[in.readUnsignedByte()];
            in.readFully(given);
            boolean known = MessageDigest.isEqual(given, password.getBytes(StandardCharsets.UTF_8));
            out.write(new byte[] {1, (byte) (known ? 0 : 1)});
            if (!known || in.readByte() != 5 || in.readByte() != 1) return;
            in.readByte();
            int kind = in.readByte();
            InetAddress[] hosts;
            byte code = 0;
            Socket far = null;
            if (kind == 3) {
                byte[] name = new byte[in.readUnsignedByte()];
                in.readFully(name);
                int port = in.readUnsignedShort();
                try {
                    hosts = InetAddress.getAllByName(new String(name, StandardCharsets.US_ASCII));
                    far = connect(hosts, port);
                } catch (java.net.UnknownHostException e) {
                    code = 4;
                }
            } else {
                byte[] address = new byte[kind == 1 ? 4 : 16];
                in.readFully(address);
                far = connect(new InetAddress[] {InetAddress.getByAddress(address)}, in.readUnsignedShort());
            }
            if (far == null && code == 0) code = 5;
            out.write(new byte[] {5, code, 0, 1, 0, 0, 0, 0, 0, 0});
            if (far == null) return;
            client.setSoTimeout(0);
            Socket there = far;
            threads.execute(() -> pump(client, there));
            pump(there, client);
        } catch (IOException e) {
            // One connection less.
        }
    }

    private static Socket connect(InetAddress[] hosts, int port) {
        for (int i = 0; i < Math.min(hosts.length, 4); i++) {
            Socket s = new Socket();
            try {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(hosts[i], port), hosts.length > 1 ? 4000 : 15000);
                return s;
            } catch (IOException e) {
                try { s.close(); } catch (IOException x) { /* It never opened. */ }
            }
        }
        return null;
    }

    private static void pump(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] b = new byte[32768];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            to.shutdownOutput();
        } catch (IOException e) {
            try { from.close(); } catch (IOException x) { /* Closed already. */ }
            try { to.close(); } catch (IOException x) { /* Closed already. */ }
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
        threads.shutdownNow();
    }
}
