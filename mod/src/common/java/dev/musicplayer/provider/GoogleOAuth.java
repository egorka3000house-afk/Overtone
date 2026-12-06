package dev.musicplayer.provider;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.musicplayer.Env;
import dev.musicplayer.util.Browser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.Executors;

/** Google OIDC sign-in for the desktop app. YouTube playback still uses the Chrome session cookie. */
public final class GoogleOAuth {
    private static final String CLIENT_ID = "782254578570-2hj2opq0i1b5na2237adml8aeia7op6q.apps.googleusercontent.com";
    private static final String AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
    private static final String TOKEN_INFO_ENDPOINT = "https://oauth2.googleapis.com/tokeninfo?id_token=";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static volatile boolean authenticated;
    private static volatile boolean pending;
    private static volatile String state;
    private static volatile String verifier;
    private static volatile HttpServer callbackServer;
    private static volatile String lastError = "";
    private static volatile String clientSecret = "";

    private GoogleOAuth() {}

    public static synchronized void begin() throws IOException {
        if (pending) return;
        lastError = "";
        clientSecret = loadClientSecret();
        if (restore()) return;
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        state = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        byte[] secret = new byte[48];
        RANDOM.nextBytes(secret);
        verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        String challenge;
        try {
            challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IOException("Не удалось подготовить безопасный вход Google.", e);
        }

        HttpServer callback = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = callback.getAddress().getPort();
        String redirect = "http://127.0.0.1:" + port;
        callback.createContext("/", GoogleOAuth::callback);
        callback.setExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "overtone-google-oauth");
            t.setDaemon(true);
            return t;
        }));
        callbackServer = callback;
        pending = true;
        callback.start();
        String expectedState = state;
        Thread timeout = new Thread(() -> {
            try { Thread.sleep(180_000L); } catch (InterruptedException ignored) { return; }
            synchronized (GoogleOAuth.class) {
                if (pending && expectedState.equals(state)) {
                    pending = false;
                    state = null;
                    verifier = null;
                    lastError = "Время ожидания входа Google истекло. Повтори попытку.";
                    HttpServer active = callbackServer;
                    callbackServer = null;
                    if (active != null) active.stop(0);
                }
            }
        }, "overtone-google-oauth-timeout");
        timeout.setDaemon(true);
        timeout.start();

        String url = AUTH_ENDPOINT
                + "?client_id=" + enc(CLIENT_ID)
                + "&redirect_uri=" + enc(redirect)
                + "&response_type=code"
                + "&scope=" + enc("openid email profile")
                + "&access_type=offline"
                + "&prompt=consent"
                + "&state=" + enc(state)
                + "&code_challenge=" + enc(challenge)
                + "&code_challenge_method=S256";
        Browser.openChrome(url);
    }

    public static boolean authenticated() { return authenticated; }
    public static boolean pending() { return pending; }
    public static String lastError() { return lastError; }

    /** Refreshes a previously granted identity-only authorization without opening a browser. */
    private static synchronized boolean restore() {
        if (authenticated) return true;
        Path file = tokenFile();
        if (!Files.isRegularFile(file)) return false;
        try {
            JsonObject saved = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            String refreshToken = saved.has("refresh_token") ? saved.get("refresh_token").getAsString() : "";
            if (refreshToken.isBlank()) return false;
            JsonObject response = postForm(TOKEN_ENDPOINT,
                    "client_id=" + enc(CLIENT_ID)
                    + "&client_secret=" + enc(clientSecret)
                    + "&grant_type=refresh_token"
                    + "&refresh_token=" + enc(refreshToken));
            if (!response.has("access_token")) return false;
            authenticated = true;
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void callback(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getRawQuery();
        String returnedState = param(query, "state");
        String code = param(query, "code");
        String error = param(query, "error");
        if (!pending || state == null || !state.equals(returnedState)) {
            respond(exchange, 400, "Вход не подтверждён. Закройте эту вкладку и повторите попытку.");
            return;
        }
        try {
            if (error != null && !error.isBlank()) throw new IOException("Google отклонил вход: " + error);
            if (code == null || code.isBlank()) throw new IOException("Google не вернул код авторизации.");
            HttpServer server = callbackServer;
            int port = server == null ? -1 : server.getAddress().getPort();
            String redirect = "http://127.0.0.1:" + port;
            JsonObject token = postForm(TOKEN_ENDPOINT,
                    "client_id=" + enc(CLIENT_ID)
                    + "&client_secret=" + enc(clientSecret)
                    + "&code=" + enc(code)
                    + "&code_verifier=" + enc(verifier)
                    + "&grant_type=authorization_code"
                    + "&redirect_uri=" + enc(redirect));
            String idToken = token.has("id_token") ? token.get("id_token").getAsString() : "";
            if (idToken.isBlank() || !validateIdToken(idToken)) {
                throw new IOException("Не удалось подтвердить Google-аккаунт.");
            }
            String refreshToken = token.has("refresh_token") ? token.get("refresh_token").getAsString() : "";
            if (refreshToken.isBlank()) {
                JsonObject old = readSaved();
                if (old != null && old.has("refresh_token")) refreshToken = old.get("refresh_token").getAsString();
            }
            if (refreshToken.isBlank()) throw new IOException("Google не выдал токен длительного доступа. Повторите вход с подтверждением доступа.");
            save(refreshToken);
            authenticated = true;
            lastError = "";
            respond(exchange, 200, "Вход Google выполнен. Вернитесь в Overtone и закройте эту вкладку.");
        } catch (Exception e) {
            authenticated = false;
            lastError = safeMessage(e);
            respond(exchange, 400, "Не удалось выполнить вход Google: " + htmlEscape(lastError)
                    + ". Вернитесь в Overtone после исправления причины.");
        } finally {
            pending = false;
            state = null;
            verifier = null;
            HttpServer server = callbackServer;
            callbackServer = null;
            if (server != null) server.stop(0);
        }
    }

    private static boolean validateIdToken(String token) throws Exception {
        JsonObject info = getJson(TOKEN_INFO_ENDPOINT + enc(token));
        if (!info.has("aud") || !CLIENT_ID.equals(info.get("aud").getAsString())) return false;
        if (!info.has("exp") || Long.parseLong(info.get("exp").getAsString()) <= System.currentTimeMillis() / 1000L) return false;
        String issuer = info.has("iss") ? info.get("iss").getAsString() : "";
        return issuer.equals("accounts.google.com") || issuer.equals("https://accounts.google.com");
    }

    private static JsonObject postForm(String url, String form) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonObject body;
        try {
            body = JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (Exception parseError) {
            throw new IOException("Google OAuth вернул HTTP " + response.statusCode() + " и непонятный ответ.");
        }
        if (response.statusCode() / 100 != 2) {
            String error = body.has("error") ? body.get("error").getAsString() : "unknown_error";
            String description = body.has("error_description") ? body.get("error_description").getAsString() : "";
            throw new IOException("Google OAuth " + error + (description.isBlank() ? "" : ": " + description)
                    + " (HTTP " + response.statusCode() + ")");
        }
        return body;
    }

    private static JsonObject getJson(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            throw new IOException("Проверка Google ID token завершилась HTTP " + response.statusCode() + ".");
        }
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    private static JsonObject readSaved() {
        try {
            Path file = tokenFile();
            return Files.isRegularFile(file)
                    ? JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject()
                    : null;
        } catch (Exception ignored) { return null; }
    }

    private static void save(String refreshToken) throws IOException {
        Path file = tokenFile();
        Files.createDirectories(file.getParent());
        JsonObject json = new JsonObject();
        json.addProperty("refresh_token", refreshToken);
        Files.writeString(file, json.toString(), StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(file, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (Exception ignored) {
            // File permission hardening is best-effort on non-POSIX filesystems.
        }
    }

    public static synchronized void logout() {
        authenticated = false;
        pending = false;
        state = null;
        verifier = null;
        HttpServer server = callbackServer;
        callbackServer = null;
        if (server != null) server.stop(0);
        try { Files.deleteIfExists(tokenFile()); } catch (IOException ignored) {}
    }

    private static String loadClientSecret() throws IOException {
        Path file = Env.configDir().resolve("overtone").resolve("google-oauth-client.json");
        if (!Files.isRegularFile(file)) {
            throw new IOException("Не найден файл config/overtone/google-oauth-client.json. Скопируйте туда JSON OAuth-клиента Desktop app из Google Cloud Console.");
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject client = root.has("installed") ? root.getAsJsonObject("installed")
                    : root.has("web") ? root.getAsJsonObject("web") : root;
            String fileClientId = client.has("client_id") ? client.get("client_id").getAsString() : "";
            String secret = client.has("client_secret") ? client.get("client_secret").getAsString() : "";
            if (!CLIENT_ID.equals(fileClientId)) {
                throw new IOException("В JSON указан другой OAuth Client ID. Используйте скачанный Desktop app JSON для Overtone.");
            }
            if (secret.isBlank()) {
                throw new IOException("В JSON OAuth-клиента отсутствует client_secret. Скачайте JSON для типа Desktop app.");
            }
            return secret;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Не удалось прочитать config/overtone/google-oauth-client.json. Проверьте, что это исходный JSON из Google Cloud Console.", e);
        }
    }

    private static Path tokenFile() {
        return Env.configDir().resolve("overtone").resolve("google-oauth.json");
    }

    private static String param(String query, String key) {
        if (query == null) return null;
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (pair.length == 2 && pair[0].equals(key)) {
                try { return java.net.URLDecoder.decode(pair[1], StandardCharsets.UTF_8); }
                catch (Exception ignored) { return null; }
            }
        }
        return null;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? "Google sign-in failed." : message;
    }

    private static String htmlEscape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static void respond(HttpExchange exchange, int status, String message) throws IOException {
        byte[] bytes = ("<!doctype html><meta charset=utf-8><title>Overtone</title><p>" + message + "</p>")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
