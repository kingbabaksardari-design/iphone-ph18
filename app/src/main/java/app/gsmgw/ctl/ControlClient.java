package app.gsmgw.ctl;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** App-side connection to the engine daemon (see {@link Ctl}). */
public final class ControlClient {

    public interface Listener {
        void onLog(String line);
        void onState(boolean running);
        void onDisconnected();
    }

    /** result of a version probe */
    public static final class Info {
        public final int version;
        public final boolean running;
        Info(int v, boolean r) { version = v; running = r; }
    }

    private final int port;
    private volatile Socket sock;
    private volatile BufferedWriter out;
    private volatile boolean closedByUs;

    public ControlClient() { this(Ctl.PORT); }
    public ControlClient(int port) { this.port = port; }

    /** quick check: is a daemon with this token listening? returns null if not reachable/unauthorised */
    public static Info probe(String token, int clientVersion, int timeoutMs) { return probe(Ctl.PORT, token, clientVersion, timeoutMs); }

    public static Info probe(int port, String token, int clientVersion, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(Ctl.HOST, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            w.write(Ctl.line("HELLO", token, Integer.toString(clientVersion), "probe"));
            w.write('\n');
            w.flush();
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String[] m = Ctl.parse(r.readLine());
            if (m == null || !"VER".equals(m[0])) return null;
            return new Info(Integer.parseInt(Ctl.arg(m, 0)), "1".equals(Ctl.arg(m, 1)));
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isConnected() {
        Socket s = sock;
        return s != null && s.isConnected() && !s.isClosed();
    }

    /** open the long-lived subscribed connection; returns the daemon info or null */
    public synchronized Info connect(String token, int clientVersion, Listener l) {
        close();
        closedByUs = false;
        try {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(Ctl.HOST, port), 2000);
            s.setSoTimeout(4000);
            s.setTcpNoDelay(true);
            BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            w.write(Ctl.line("HELLO", token, Integer.toString(clientVersion), "sub"));
            w.write('\n');
            w.flush();
            String[] m = Ctl.parse(r.readLine());
            if (m == null || !"VER".equals(m[0])) { s.close(); return null; }
            Info info = new Info(Integer.parseInt(Ctl.arg(m, 0)), "1".equals(Ctl.arg(m, 1)));
            s.setSoTimeout(0);
            sock = s;
            out = w;
            Thread t = new Thread(() -> readLoop(s, r, l), "ctl-read");
            t.setDaemon(true);
            t.start();
            return info;
        } catch (Exception e) {
            return null;
        }
    }

    private void readLoop(Socket s, BufferedReader r, Listener l) {
        try {
            String raw;
            while ((raw = r.readLine()) != null) {
                String[] m = Ctl.parse(raw);
                if (m == null) continue;
                switch (m[0]) {
                    case "LOG": l.onLog(Ctl.arg(m, 0)); break;
                    case "STATE": l.onState("1".equals(Ctl.arg(m, 0))); break;
                    case "ERR": l.onLog("engine: " + Ctl.arg(m, 0)); break;
                    case "BYE": break;
                    default: break;
                }
            }
        } catch (IOException ignored) {
        } finally {
            try { s.close(); } catch (IOException ignored) {}
            if (sock == s) { sock = null; out = null; }
            if (!closedByUs) l.onDisconnected();
        }
    }

    private synchronized boolean send(String line) {
        BufferedWriter w = out;
        if (w == null) return false;
        try {
            w.write(line);
            w.write('\n');
            w.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public boolean start(String ip) { return send(Ctl.line("START", ip)); }
    public boolean stop() { return send(Ctl.line("STOP")); }
    public boolean status() { return send(Ctl.line("STATUS")); }
    public boolean upgrade(String apk, int version) { return send(Ctl.line("UPGRADE", apk, Integer.toString(version))); }
    public boolean quit() { return send(Ctl.line("QUIT")); }

    public synchronized void close() {
        closedByUs = true;
        Socket s = sock;
        sock = null;
        out = null;
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }
}
