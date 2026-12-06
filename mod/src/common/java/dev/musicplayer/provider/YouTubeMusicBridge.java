package dev.musicplayer.provider;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Loopback-only bridge. YouTube cookies remain in memory and are sent only from Chrome to localhost. */
public final class YouTubeMusicBridge {
    public static final int PORT = 43822;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile HttpServer server;
    private static volatile ExecutorService executor;
    private static volatile String pairingCode;
    private static volatile long pairingExpiresAt;
    private static volatile int failedAttempts;
    private static volatile String cookieHeader;
    private static final ConcurrentLinkedQueue<JsonObject> COMMANDS = new ConcurrentLinkedQueue<>();
    private static volatile JsonObject browserState;
    private static volatile long browserStateAt;

    private YouTubeMusicBridge() {}

    public static synchronized String beginPairing() throws IOException {
        ensureServer();
        pairingCode = String.format("%06d", RANDOM.nextInt(1_000_000));
        pairingExpiresAt = System.currentTimeMillis() + 180_000L;
        failedAttempts = 0;
        cookieHeader = null;
        browserState = null;
        browserStateAt = 0L;
        COMMANDS.clear();
        command("stop", null);
        return pairingCode;
    }

    /** Starts the local bridge for the Google sign-in flow; no manual pairing code is needed. */
    public static synchronized void beginGoogleLogin() throws IOException {
        ensureServer();
        pairingCode = null;
        pairingExpiresAt = 0L;
        failedAttempts = 0;
        cookieHeader = null;
        browserState = null;
        browserStateAt = 0L;
        COMMANDS.clear();
        command("stop", null);
    }

    private static synchronized void ensureServer() throws IOException {
        if (server != null) return;
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        s.createContext("/pair", YouTubeMusicBridge::pair);
        s.createContext("/session", YouTubeMusicBridge::session);
        s.createContext("/oauth/start", YouTubeMusicBridge::oauthStart);
        s.createContext("/oauth/status", YouTubeMusicBridge::oauthStatus);
        s.createContext("/status", YouTubeMusicBridge::status);
        s.createContext("/disconnect", YouTubeMusicBridge::disconnect);
        s.createContext("/next", YouTubeMusicBridge::next);
        s.createContext("/state", YouTubeMusicBridge::state);
        ExecutorService worker = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "overtone-youm-bridge");
            t.setDaemon(true);
            return t;
        });
        s.setExecutor(worker);
        s.start();
        server = s;
        executor = worker;
    }

    public static boolean connected() { return cookieHeader != null && !cookieHeader.isBlank(); }

    /** In-memory only. Callers must never log or persist this value. */
    static String cookieHeader() { return cookieHeader; }

    /** Clears browser credentials but keeps OAuth authorization for the next Chrome session. */
    public static synchronized void clearSession() {
        cookieHeader = null;
        browserState = null;
        browserStateAt = 0L;
        pairingCode = null;
        pairingExpiresAt = 0L;
        failedAttempts = 0;
    }

    public static synchronized void disconnect() {
        clearSession();
        GoogleOAuth.logout();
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
                } else if (!validCookies(cookies)) {
                    rejection = 400;
                } else {
                    cookieHeader = cookies;
                    pairingCode = null;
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
            reply(x, 200, "{\"ok\":true}");
        } catch (Exception e) {
            reply(x, 400, "{\"error\":\"invalid_request\"}");
        }
    }

    private static void oauthStart(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{\"error\":\"extension_origin_required\"}"); return; }
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 204, ""); return; }
        if (!"POST".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        try {
            GoogleOAuth.begin();
            reply(x, 200, "{\"ok\":true,\"authenticated\":" + GoogleOAuth.authenticated() + "}");
        } catch (Exception e) {
            reply(x, 500, "{\"error\":\"google_oauth_start_failed\"}");
        }
    }

    private static void oauthStatus(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{}"); return; }
        reply(x, 200, "{\"authenticated\":" + GoogleOAuth.authenticated()
                + ",\"pending\":" + GoogleOAuth.pending()
                + ",\"error\":" + quote(GoogleOAuth.lastError()) + "}");
    }

    private static void session(HttpExchange x) throws IOException {
        if (!cors(x)) { reply(x, 403, "{\"error\":\"extension_origin_required\"}"); return; }
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 204, ""); return; }
        if (!"POST".equalsIgnoreCase(x.getRequestMethod())) { reply(x, 405, "{}"); return; }
        if (!GoogleOAuth.authenticated()) { reply(x, 403, "{\"error\":\"google_sign_in_required\"}"); return; }
        byte[] raw = x.getRequestBody().readNBytes(65537);
        if (raw.length > 65536) { reply(x, 413, "{}"); return; }
        try {
            JsonObject body = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
            String cookies = body.has("cookies") ? body.get("cookies").getAsString() : "";
            if (!validCookies(cookies)) {
                reply(x, 400, "{\"error\":\"youtube_music_session_cookie_missing\"}");
                return;
            }
            cookieHeader = cookies;
            pairingCode = null;
            pairingExpiresAt = 0L;
            reply(x, 200, "{\"ok\":true}");
        } catch (Exception e) {
            reply(x, 400, "{\"error\":\"invalid_request\"}");
        }
    }

    private static boolean validCookies(String cookies) {
        return cookies != null && !cookies.isBlank() && cookies.length() <= 32768
                && (cookies.contains("SAPISID=") || cookies.contains("__Secure-1PAPISID=")
                || cookies.contains("__Secure-3PAPISID="));
    }

    static JsonObject browserState() {
        JsonObject state = browserState;
        return state == null ? null : state.deepCopy();
    }

    static long browserStateAt() { return browserStateAt; }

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
        reply(x, 200, "{\"ok\":true}");
        disconnect();
    }

    private static boolean cors(HttpExchange x) {
        String origin = x.getRequestHeaders().getFirst("Origin");
        if (origin == null || !origin.startsWith("chrome-extension://")) return false;
        allowOrigin(x, origin);
        return true;
    }

    private static String quote(String value) {
        return "\"" + (value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")) + "\"";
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
