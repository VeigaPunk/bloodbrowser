package app.bloodbrowser;

import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import app.bloodbrowser.core.Engine;
import app.bloodbrowser.core.Socks;

/**
 * A second engine for tools on the user's computer, with none of the user's tabs, cookies or
 * extensions. It listens on the loopback only and wants a key that changes with every start, as
 * any app on the phone can reach the loopback.
 */
final class Agent {
    static final int CDP = 9222, MCP = 9223;
    private final App app;
    private Process cdp, mcp;
    private Socks socks;
    private volatile String token;

    Agent(App app) {
        this.app = app;
    }

    boolean isOn() {
        return token != null;
    }

    String token() {
        return token;
    }

    synchronized void start() throws IOException {
        if (isOn()) return;
        EngineFolder e = EngineFolder.prepare(app);
        StringBuilder dns = new StringBuilder();
        ConnectivityManager net = app.getSystemService(ConnectivityManager.class);
        LinkProperties p = net.getLinkProperties(net.getActiveNetwork());
        if (p != null) for (InetAddress a : p.getDnsServers()) dns.append("nameserver ").append(a.getHostAddress()).append('\n');
        EngineFolder.write(new File(e.dir, "sys/resolv.conf"), dns.toString());
        byte[] b = new byte[18];
        new SecureRandom().nextBytes(b);
        String key = java.util.Base64.getUrlEncoder().encodeToString(b);
        Map<String, String> env = new HashMap<>(e.env);
        env.put("BLOOD_BROWSER_TOKEN", key);
        File log = new File(app.getFilesDir(), "agent.log");
        socks = new Socks();
        try {
            cdp = Engine.server(e.dir, "./blood", List.of("serve", "--cdp", "--port=" + CDP, "--proxy-server=" + socks.url()), env, log);
            mcp = Engine.server(e.dir, "./blood", List.of("serve", "--mcp", "--port", "" + MCP), env, log);
            listen(cdp, CDP);
            listen(mcp, MCP);
            app.startForegroundService(new Intent(app, AgentService.class));
        } catch (IOException | RuntimeException x) {
            stop();
            throw x;
        }
        token = key;
    }

    /** Waits for a server to take its port; one whose port is taken exits instead of serving. */
    private static void listen(Process process, int port) throws IOException {
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until) {
            if (!process.isAlive()) throw new IOException("port " + port + " is already in use");
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException e) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    throw new IOException("The agent start was interrupted", x);
                }
            }
        }
        throw new IOException("nothing answered on port " + port);
    }

    synchronized void stop() {
        token = null;
        for (Process p : new Process[] {cdp, mcp}) if (p != null) p.destroy();
        cdp = mcp = null;
        if (socks != null) {
            try {
                socks.close();
            } catch (IOException e) {
                // It's going anyway.
            }
            socks = null;
        }
        app.stopService(new Intent(app, AgentService.class));
    }
}
