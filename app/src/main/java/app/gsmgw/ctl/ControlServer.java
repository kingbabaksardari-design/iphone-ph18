package app.gsmgw.ctl;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Runs inside the shell-uid daemon. Accepts the app on 127.0.0.1, authenticates it with a
 * per-install secret token, streams logs and executes commands.
 * Works with zero clients: the gateway keeps running while the app is closed.
 */
public final class ControlServer {

    public interface Engine {
        void start(String ip);
        void stop();
        boolean isRunning();
        void upgrade(String apk, String version);
    }

    private static final int LOG_KEEP = 400;

    private final String token;
    private final int version;
    private final Engine engine;
    private final Runnable onQuit;
    private final int port;

    private final ArrayDeque<String> ring = new ArrayDeque<>();
    private final CopyOnWriteArrayList<Client> clients = new CopyOnWriteArrayList<>();
    private volatile ServerSocket server;
    private volatile boolean running;

    public ControlServer(String token, int version, int port, Engine engine, Runnable onQuit) {
        this.token = token;
        this.version = version;
        this.port = port;
        this.engine = engine;
        this.onQuit = onQuit;
    }

    /** bind 127.0.0.1:port (retrying while an old daemon releases it) and start accepting */
    public void start() throws IOException {
        IOException last = null;
        for (int i = 0; i < 25; i++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName(Ctl.HOST), port), 16);
                server = ss;
                break;
            } catch (IOException e) {
                last = e;
                sleep(300);
            }
        }
        if (server == null) throw last != null ? last : new IOException("bind failed");
        running = true;
        Thread t = new Thread(this::acceptLoop, "ctl-accept");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        for (Client c : clients) c.close();
    }

    /** record a log line and push it to every subscribed client */
    public void log(String text) {
        String stamped = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + text;
        synchronized (ring) {
            ring.addLast(stamped);
            while (ring.size() > LOG_KEEP) ring.removeFirst();
        }
        String l = Ctl.line("LOG", stamped);
        for (Client c : clients) if (c.subscribed) c.send(l);
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                Client c = new Client(s);
                Thread t = new Thread(c::run, "ctl-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) sleep(200);
            }
        }
    }

    private void broadcastState() {
        String l = Ctl.line("STATE", engine.isRunning() ? "1" : "0");
        for (Client c : clients) if (c.subscribed) c.send(l);
    }

    private final class Client {
        final Socket sock;
        BufferedWriter out;
        volatile boolean subscribed;

        Client(Socket s) { sock = s; }

        synchronized boolean send(String line) {
            try {
                out.write(line);
                out.write('\n');
                out.flush();
                return true;
            } catch (Exception e) {
                close();
                return false;
            }
        }

        void close() {
            clients.remove(this);
            try { sock.close(); } catch (IOException ignored) {}
        }

        void run() {
            try {
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(4000);   // the HELLO must arrive quickly
                BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                out = new BufferedWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
                String[] hello = Ctl.parse(in.readLine());
                if (hello == null || !"HELLO".equals(hello[0]) || !Ctl.tokenEquals(token, Ctl.arg(hello, 0))) {
                    send(Ctl.line("ERR", "auth"));
                    close();
                    return;
                }
                boolean sub = "sub".equals(Ctl.arg(hello, 2));
                send(Ctl.line("VER", Integer.toString(version), engine.isRunning() ? "1" : "0"));
                if (!sub) { close(); return; }      // probe: version check only
                sock.setSoTimeout(0);
                List<String> replay;
                synchronized (ring) { replay = new ArrayList<>(ring); }
                for (String r : replay) send(Ctl.line("LOG", r));
                subscribed = true;
                clients.add(this);

                String raw;
                while ((raw = in.readLine()) != null) {
                    String[] m = Ctl.parse(raw);
                    if (m == null) continue;
                    switch (m[0]) {
                        case "START":
                            runAsync(() -> { engine.start(Ctl.arg(m, 0)); broadcastState(); });
                            break;
                        case "STOP":
                            runAsync(() -> { engine.stop(); broadcastState(); });
                            break;
                        case "STATUS":
                            send(Ctl.line("STATE", engine.isRunning() ? "1" : "0"));
                            break;
                        case "UPGRADE":
                            runAsync(() -> engine.upgrade(Ctl.arg(m, 0), Ctl.arg(m, 1)));
                            break;
                        case "QUIT":
                            send(Ctl.line("BYE"));
                            runAsync(() -> { try { engine.stop(); } finally { if (onQuit != null) onQuit.run(); } });
                            break;
                        default:
                            send(Ctl.line("ERR", "unknown " + m[0]));
                    }
                }
            } catch (SocketTimeoutException e) {
                // no hello in time
            } catch (Exception ignored) {
            } finally {
                close();
            }
        }
    }

    private static void runAsync(Runnable r) {
        Thread t = new Thread(r, "ctl-cmd");
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
