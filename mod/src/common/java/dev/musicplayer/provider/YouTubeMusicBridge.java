package dev.musicplayer.provider;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ConcurrentLinkedQueue;
import dev.musicplayer.audio.YouTubeMusicAudio;

/**
 * Loopback-only pairing bridge for the optional Chrome companion extension.
 * YouTube session cookies are kept in memory and are never written to disk or sent remotely.
 */
public final class YouTubeMusicBridge {
    public static final int PORT = 43822;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile HttpServer server;
    private static volatile ExecutorService executor;
    private static volatile String pairingCode;
    private static volatile long pairingExpiresAt;
    private static volatile int failedAttempts;
    private static volatile String cookieHeader;
    private static volatile String pairingToken;
    private static volatile Path pairingTokenFile;
    private static final ConcurrentLinkedQueue<JsonObject> COMMANDS = new ConcurrentLinkedQueue<>();
    private static volatile JsonObject browserState;
    private static volatile long browserStateAt;

    private YouTubeMusicBridge() {}

    /** Load a stable local pairing key and start the loopback server on every game launch. */
    public static synchronized void initialize(Path configDir) {
        try {
            Files.createDirectories(configDir);
            pairingTokenFile = configDir.resolve("overtone-youtube-pairing.key");
            if (Files.exists(pairingTokenFile)) pairingToken = Files.readString(pairingTokenFile, StandardCharsets.UTF_8).trim();
            if (pairingToken == null || pairingToken.length() < 32) rotatePairingToken();
            startServerIfNeeded();
        } catch (Exception e) {
            dev.musicplayer.MusicPlayerMod.LOGGER.warn("Could not initialize persistent YouTube Music pairing", e);
        }
    }

    private static synchronized void rotatePairingToken() throws IOException {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        pairingToken = java.util.HexFormat.of().formatHex(bytes);
        if (pairingTokenFile != null) {
            Files.writeString(pairingTokenFile, pairingToken, StandardCharsets.UTF_8);
            try { Files.setPosixFilePermissions(pairingTokenFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) {}
        }
    }

    private static synchronized void startServerIfNeeded() throws IOException {
        if (server != null) return;
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        s.createContext("/pair", YouTubeMusicBridge::pair);
        s.createContext("/restore", YouTubeMusicBridge::restore);
        s.createContext("/status", YouTubeMusicBridge::status);
        s.createContext("/disconnect", YouTubeMusicBridge::disconnect);
        s.createContext("/next", YouTubeMusicBridge::next);
        s.createContext("/state", YouTubeMusicBridge::state);
        s.createContext("/audio", YouTubeMusicBridge::audio);
        ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "overtone-youm-bridge");
            t.setDaemon(true);
            return t;
        });
        s.setExecutor(worker);
        s.start();
        server = s;
        executor = worker;
    }

    public static synchronized String beginPairing() throws IOException {
        startServerIfNeeded();
        pairingCode = String.format("%06d", RANDOM.nextInt(1_000_000));
        pairingExpiresAt = System.currentTimeMillis() + 180_000L;
        failedAttempts = 0;
        browserState = null;
        browserStateAt = 0L;
        COMMANDS.clear();
        command("stop", null);
        return pairingCode;
    }

    public static boolean connected() { return cookieHeader != null && !cookieHeader.isBlank(); }

    /** In-memory only. Callers must never log or persist this value. */
    static String cookieHeader() { return cookieHeader; }

    /** Clears credentials but leaves the local command endpoint alive long enough to stop browser audio. */
    public static synchronized void clearSession() {
        cookieHeader = null;
        browserState = null;
        browserStateAt = 0L;
        pairingCode = null;
        pairingExpiresAt = 0L;
        failedAttempts = 0;
        try { rotatePairingToken(); } catch (IOException e) { dev.musicplayer.MusicPlayerMod.LOGGER.warn("Could not rotate local pairing key", e); }
    }

    public static synchronized void disconnect() {
        clearSession();
        COMMANDS.clear();
        stopServer();
    }

    private static synchronized void stopServer() {
        HttpServer s = server;
        ExecutorService worker = executor;
        server = null;
        executor = null;
        if (s != null) s.stop(0);
        if (worker != null) worker.shutdownNow();
    }

    private static void pair(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{\"error\":\"extension_origin_required\"}"); return; }
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 204, ""); return; }
        if (!"POST".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        byte[] raw = x.getRequestBody().readNBytes(65537);
        if (raw.length > 65536) { reply(x, 413, "{}"); return; }
        try {
            JsonObject body = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
            String code = body.has("code") ? body.get("code").getAsString() : "";
            String cookies = body.has("cookies") ? body.get("cookies").getAsString() : "";
            int rejection = 0;
            synchronized (YouTubeMusicBridge.class) {
                if (pairingCode == null || System.currentTimeMillis() > pairingExpiresAt || failedAttempts >= 5) {
                    rejection = 403;
                    pairingCode = null;
                } else if (!pairingCode.equals(code)) {
                    failedAttempts++;
                    rejection = 403;
                    if (failedAttempts >= 5) pairingCode = null;
                } else if (cookies.isBlank() || cookies.length() > 32768
                        || !(cookies.contains("SAPISID=") || cookies.contains("__Secure-1PAPISID=") || cookies.contains("__Secure-3PAPISID="))) {
                    rejection = 400;
                } else {
                    cookieHeader = cookies;
                    pairingCode = null; // one-time pairing code
                    pairingExpiresAt = 0L;
                    failedAttempts = 0;
                }
            }
            if (rejection != 0) {
                reply(x, rejection, rejection == 400
                        ? "{\"error\":\"youtube_music_session_cookie_missing\"}"
                        : "{\"error\":\"invalid_or_expired_pairing_code\"}");
                return;
            }
            reply(x, 200, "{\"ok\":true,\"pairingToken\":\"" + pairingToken + "\"}");
        } catch (Exception e) {
            reply(x, 400, "{\"error\":\"invalid_request\"}");
        }
    }

    /** Restore authentication from Chrome's still-valid browser cookies without another six-digit code. */
    private static void restore(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 204, ""); return; }
        if (!"POST".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        byte[] raw = x.getRequestBody().readNBytes(65537);
        if (raw.length > 65536) { reply(x, 413, "{}"); return; }
        try {
            JsonObject body = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
            String token = body.has("token") ? body.get("token").getAsString() : "";
            String cookies = body.has("cookies") ? body.get("cookies").getAsString() : "";
            boolean tokenOk = pairingToken != null && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), pairingToken.getBytes(StandardCharsets.UTF_8));
            boolean cookiesOk = !cookies.isBlank() && cookies.length() <= 32768
                    && (cookies.contains("SAPISID=") || cookies.contains("__Secure-1PAPISID=") || cookies.contains("__Secure-3PAPISID="));
            if (!tokenOk || !cookiesOk) { reply(x, 403, "{\"error\":\"restore_rejected\"}"); return; }
            cookieHeader = cookies;
            reply(x, 200, "{\"ok\":true}");
        } catch (Exception e) {
            reply(x, 400, "{\"error\":\"invalid_request\"}");
        }
    }

    static JsonObject browserState() {
        JsonObject state = browserState;
        return state == null ? null : state.deepCopy();
    }

    static long browserStateAt() { return browserStateAt; }

    private static void audio(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 204, ""); return; }
        if (!"POST".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        byte[] pcm = x.getRequestBody().readNBytes(65537);
        if (pcm.length == 0 || pcm.length > 65536 || (pcm.length & 3) != 0) {
            reply(x, 400, "{\"error\":\"invalid_pcm_chunk\"}");
            return;
        }
        YouTubeMusicAudio.offer(pcm);
        reply(x, 204, "");
    }

    private static void state(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 204, ""); return; }
        if (!"POST".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        byte[] raw = x.getRequestBody().readNBytes(8193);
        if (raw.length > 8192) { reply(x, 413, "{}"); return; }
        try {
            JsonObject state = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!state.has("currentTime") || !state.has("paused") || !state.get("currentTime").isJsonPrimitive()) {
                reply(x, 400, "{}");
                return;
            }
            browserState = state;
            browserStateAt = System.currentTimeMillis();
            reply(x, 200, "{\"ok\":true}");
        } catch (Exception e) {
            reply(x, 400, "{}");
        }
    }

    public static void command(String action, String value) {
        JsonObject item = new JsonObject();
        item.addProperty("action", action);
        if (value != null) item.addProperty("value", value);
        COMMANDS.offer(item);
        while (COMMANDS.size() > 32) COMMANDS.poll();
    }

    private static void next(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        if (!"GET".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        JsonObject command = COMMANDS.poll();
        reply(x, 200, command == null ? "{}" : command.toString());
    }

    private static void status(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        reply(x, 200, connected() ? "{\"connected\":true}" : "{\"connected\":false}");
    }

    private static void disconnect(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        disconnect();
        reply(x, 200, "{\"ok\":true}");
    }

    private static boolean cors(HttpExchange x) {
        String origin = x.getRequestHeaders().getFirst("Origin");
        if (origin == null || !origin.startsWith("chrome-extension://")) return false;
        allowOrigin(x, origin);
        return true;
    }


    private static void allowOrigin(HttpExchange x, String origin) {
        x.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
        x.getResponseHeaders().set("Vary", "Origin");
        x.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        x.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        x.getResponseHeaders().set("Access-Control-Max-Age", "60");
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (status == 204) { x.sendResponseHeaders(status, -1); x.close(); return; }
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.sendResponseHeaders(status, bytes.length);
        try (var out = x.getResponseBody()) { out.write(bytes); }
    }
}
