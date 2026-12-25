package app.gsmgw.ctl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Line protocol between the app (client) and the shell-uid engine daemon (server),
 * over TCP 127.0.0.1:{@link #PORT}. One message per line: CMD followed by
 * space-separated base64url(UTF-8) arguments, so any text (newlines, Persian, spaces) is safe.
 *
 * client -> server : HELLO token clientVersion mode(sub|probe) | START ip | STOP | STATUS | QUIT
 *                    UPGRADE apkPath version   (replace this engine by the one in the given APK)
 * server -> client : VER serverVersion running(1|0) | LOG text | STATE running | ERR text | BYE
 *
 * Outgoing SMS do not use this channel: Android freezes the app in the background, so the engine
 * wakes it with a broadcast instead (see SmsSendReceiver).
 */
public final class Ctl {
    private Ctl() {}

    public static final int PORT = 47801;
    public static final String HOST = "127.0.0.1";
    /** process name of the daemon (shows in ps) */
    public static final String NICE_NAME = "gsmgw_engine";
    public static final String MAIN_CLASS = "app.gsmgw.ShellMain";

    public static String line(String cmd, String... args) {
        StringBuilder sb = new StringBuilder(cmd);
        for (String a : args) {
            sb.append(' ').append(Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((a == null ? "" : a).getBytes(StandardCharsets.UTF_8)));
        }
        return sb.toString();
    }

    /** @return [cmd, arg0, arg1, ...] with args decoded; null if malformed */
    public static String[] parse(String line) {
        if (line == null) return null;
        String t = line.trim();
        if (t.isEmpty()) return null;
        String[] parts = t.split(" ");
        List<String> out = new ArrayList<>(parts.length);
        out.add(parts[0]);
        try {
            for (int i = 1; i < parts.length; i++) {
                out.add(new String(Base64.getUrlDecoder().decode(parts[i]), StandardCharsets.UTF_8));
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        return out.toArray(new String[0]);
    }

    public static String arg(String[] m, int i) {
        return (m != null && m.length > i + 1) ? m[i + 1] : "";
    }

    /** constant-time comparison for the auth token */
    public static boolean tokenEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
