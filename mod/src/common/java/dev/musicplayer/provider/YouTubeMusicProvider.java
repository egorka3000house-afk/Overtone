package dev.musicplayer.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.musicplayer.model.Platform;
import dev.musicplayer.audio.YouTubeMusicAudio;
import dev.musicplayer.model.Track;
import dev.musicplayer.net.SafeHttp;
import dev.musicplayer.util.T;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * YouTube Music web-client integration. Search and liked songs use the user's browser session;
 * audio is played by the YouTube Music tab controlled by the Chrome companion, not Minecraft's audio mixer.
 */
public final class YouTubeMusicProvider implements MusicProvider {
    private static final String API = "https://music.youtube.com/youtubei/v1/";
    private static final String FALLBACK_CLIENT_VERSION = "1.20250310.01.00";
    private static final Pattern API_KEY = Pattern.compile("\\\"INNERTUBE_API_KEY\\\"\\s*:\\s*\\\"([^\\\"]+)");
    private static final Pattern CLIENT_VERSION_PATTERN = Pattern.compile("\\\"INNERTUBE_CLIENT_VERSION\\\"\\s*:\\s*\\\"([^\\\"]+)");
    private static final SafeHttp HTTP = new SafeHttp(Set.of("youtube.com"));
    private volatile Runnable finished;
    private volatile Consumer<String> errorSink;
    private volatile String playingId;
    private volatile long durationMs;
    private volatile long progressMs;
    private volatile long progressAt;
    private volatile boolean playing;
    private volatile float volume = 0.8f;
    private volatile boolean completionSent;
    private volatile long ignoreEndedUntil;

    @Override public Platform platform() { return Platform.YOUTUBE_MUSIC; }
    @Override public boolean isLoggedIn() { return YouTubeMusicBridge.connected(); }
    @Override public String accountName() { return isLoggedIn() ? "YouTube Music (Chrome)" : ""; }
    @Override public String likedLabel() { return T.get("liked.favorites"); }

    @Override public void logout() {
        stop();
        YouTubeMusicBridge.command("stop", null);
        YouTubeMusicBridge.clearSession();
        GoogleOAuth.logout();
    }

    @Override public CompletableFuture<List<Track>> search(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return CompletableFuture.completedFuture(List.of());
        return Background.run(() -> {
            JsonObject payload = new JsonObject();
            payload.addProperty("query", q);
            return tracks(api("search", payload));
        });
    }

    @Override public CompletableFuture<List<Track>> likedTracks() {
        return Background.run(() -> {
            JsonObject payload = new JsonObject();
            payload.addProperty("browseId", "FEmusic_liked_videos");
            return tracks(api("browse", payload));
        });
    }

    private JsonObject api(String endpoint, JsonObject payload) throws Exception {
        String cookies = YouTubeMusicBridge.cookieHeader();
        if (cookies == null || cookies.isBlank()) throw new IOException("Connect Chrome to YouTube Music first.");
        String sapisid = cookie(cookies, "SAPISID");
        String authHeader = "SAPISIDHASH";
        if (sapisid == null) {
            sapisid = cookie(cookies, "__Secure-1PAPISID");
            authHeader = "SAPISID1PHASH";
        }
        if (sapisid == null) {
            sapisid = cookie(cookies, "__Secure-3PAPISID");
            authHeader = "SAPISID3PHASH";
        }
        if (sapisid == null) throw new IOException("YouTube Music session cookie is missing. Reconnect Chrome.");
        Map<String, String> headers = Map.of(
                "Cookie", cookies,
                "User-Agent", SafeHttp.BROWSER_UA,
                "Accept-Language", "en-US,en;q=0.9"
        );
        String homepage = HTTP.get("https://music.youtube.com/", headers);
        String apiKey = match(API_KEY, homepage);
        String clientVersion = match(CLIENT_VERSION_PATTERN, homepage);
        if (clientVersion.isBlank()) clientVersion = FALLBACK_CLIENT_VERSION;
        if (apiKey.isBlank()) throw new IOException("Could not read YouTube Music web API configuration. Update the Chrome companion or try again.");
        long now = System.currentTimeMillis() / 1000L;
        String auth = authHeader + " " + now + "_" + sha1(now + " " + sapisid + " https://music.youtube.com");
        JsonObject client = new JsonObject();
        client.addProperty("clientName", "WEB_REMIX");
        client.addProperty("clientVersion", clientVersion);
        client.addProperty("hl", "en");
        client.addProperty("gl", "US");
        JsonObject context = new JsonObject();
        context.add("client", client);
        JsonObject body = new JsonObject();
        body.add("context", context);
        for (Map.Entry<String, JsonElement> entry : payload.entrySet()) body.add(entry.getKey(), entry.getValue());
        SafeHttp.Reply reply = HTTP.send("POST", API + endpoint + "?key=" + apiKey + "&prettyPrint=false", Map.of(
                "Content-Type", "application/json",
                "Origin", "https://music.youtube.com",
                "Referer", "https://music.youtube.com/",
                "Cookie", cookies,
                "Authorization", auth,
                "X-Goog-AuthUser", "0",
                "User-Agent", SafeHttp.BROWSER_UA
        ), body.toString());
        if (reply.status() / 100 != 2) throw new IOException("YouTube Music returned HTTP " + reply.status() + ".");
        return JsonParser.parseString(reply.body()).getAsJsonObject();
    }

    private static String match(Pattern pattern, String input) {
        Matcher matcher = pattern.matcher(input == null ? "" : input);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static String cookie(String header, String name) {
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(name + "=")) return p.substring(name.length() + 1);
        }
        return null;
    }

    private static String sha1(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(value.getBytes(StandardCharsets.UTF_8)));
    }



    private static List<Track> tracks(JsonObject root) {
        List<Track> out = new ArrayList<>();
        collect(root, out);
        return out.stream().distinct().limit(100).toList();
    }

    private static void collect(JsonElement element, List<Track> out) {
        if (element == null || element.isJsonNull()) return;
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) collect(child, out);
            return;
        }
        if (!element.isJsonObject()) return;
        JsonObject obj = element.getAsJsonObject();
        JsonElement renderer = obj.get("musicResponsiveListItemRenderer");
        if (renderer != null && renderer.isJsonObject()) {
            Track track = parseTrack(renderer.getAsJsonObject());
            if (track != null && out.stream().noneMatch(t -> t.id().equals(track.id()))) out.add(track);
        }
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) collect(e.getValue(), out);
    }

    private static Track parseTrack(JsonObject item) {
        String id = findString(item, "videoId");
        if (id.isBlank()) return null;
        JsonArray columns = array(item, "flexColumns");
        String title = columns.size() > 0 ? text(columns.get(0)) : "";
        String artist = columns.size() > 1 ? text(columns.get(1)) : "";
        String album = columns.size() > 2 ? text(columns.get(2)) : "";
        String duration = text(array(item, "fixedColumns").size() > 0 ? array(item, "fixedColumns").get(0) : null);
        long ms = durationMs(duration);
        String cover = findThumbnail(item);
        if (title.isBlank()) title = "YouTube Music track";
        return new Track(id, title, artist, album, ms, cover, Platform.YOUTUBE_MUSIC.id);
    }

    private static JsonArray array(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }

    private static String text(JsonElement e) {
        if (e == null || e.isJsonNull()) return "";
        if (e.isJsonPrimitive()) return e.getAsString();
        if (e.isJsonArray()) {
            StringBuilder b = new StringBuilder();
            for (JsonElement x : e.getAsJsonArray()) b.append(text(x));
            return b.toString();
        }
        JsonObject o = e.getAsJsonObject();
        if (o.has("text") && o.get("text").isJsonPrimitive()) return o.get("text").getAsString();
        if (o.has("runs")) return text(o.get("runs"));
        if (o.has("simpleText")) return text(o.get("simpleText"));
        for (Map.Entry<String, JsonElement> entry : o.entrySet()) {
            String nested = text(entry.getValue());
            if (!nested.isBlank()) return nested;
        }
        return "";
    }

    private static String findString(JsonElement e, String key) {
        if (e == null || e.isJsonNull()) return "";
        if (e.isJsonArray()) {
            for (JsonElement x : e.getAsJsonArray()) { String s = findString(x, key); if (!s.isBlank()) return s; }
        } else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has(key) && o.get(key).isJsonPrimitive()) return o.get(key).getAsString();
            for (Map.Entry<String, JsonElement> x : o.entrySet()) { String s = findString(x.getValue(), key); if (!s.isBlank()) return s; }
        }
        return "";
    }

    private static String findThumbnail(JsonElement e) {
        if (e == null || e.isJsonNull()) return "";
        if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("thumbnails") && o.get("thumbnails").isJsonArray()) {
                JsonArray a = o.getAsJsonArray("thumbnails");
                if (!a.isEmpty()) {
                    JsonElement last = a.get(a.size() - 1);
                    if (last.isJsonObject() && last.getAsJsonObject().has("url")) return last.getAsJsonObject().get("url").getAsString();
                }
            }
            for (Map.Entry<String, JsonElement> x : o.entrySet()) { String s = findThumbnail(x.getValue()); if (!s.isBlank()) return s; }
        } else if (e.isJsonArray()) {
            for (JsonElement x : e.getAsJsonArray()) { String s = findThumbnail(x); if (!s.isBlank()) return s; }
        }
        return "";
    }

    private static long durationMs(String value) {
        if (value == null || value.isBlank()) return 0L;
        try {
            String[] p = value.trim().split(":");
            long seconds = 0;
            for (String part : p) seconds = seconds * 60 + Long.parseLong(part);
            return seconds * 1000L;
        } catch (Exception ignored) { return 0L; }
    }

    @Override public CompletableFuture<Void> play(Track track) {
        if (!isLoggedIn()) return CompletableFuture.failedFuture(new IOException("Connect Chrome to YouTube Music first."));
        long heartbeatAge = System.currentTimeMillis() - YouTubeMusicBridge.browserStateAt();
        if (YouTubeMusicBridge.browserStateAt() == 0L || heartbeatAge > 15000L)
            return CompletableFuture.failedFuture(new IOException("Keep the signed-in YouTube Music tab open in Chrome."));
        return Background.run(() -> {
            playingId = track.id();
            durationMs = track.durationMs();
            progressMs = 0;
            progressAt = System.currentTimeMillis();
            completionSent = false;
            ignoreEndedUntil = System.currentTimeMillis() + 1500L;
            playing = true;
            YouTubeMusicAudio.start();
            YouTubeMusicAudio.setVolume(volume);
            YouTubeMusicBridge.command("play", track.id());
            return null;
        });
    }

    @Override public void stop() {
        if (playing) YouTubeMusicBridge.command("stop", null);
        YouTubeMusicAudio.stop();
        playing = false; playingId = null; progressMs = 0; completionSent = false;
    }
    @Override public void pause() {
        if (!playing) return;
        progressMs = positionMs(); progressAt = System.currentTimeMillis(); playing = false;
        YouTubeMusicBridge.command("pause", null);
        YouTubeMusicAudio.pause();
    }
    @Override public void resume() {
        if (playingId == null || playing) return;
        progressAt = System.currentTimeMillis(); playing = true;
        YouTubeMusicBridge.command("resume", null);
        YouTubeMusicAudio.resume();
    }
    @Override public void seek(long ms) {
        progressMs = Math.max(0, ms); progressAt = System.currentTimeMillis();
        YouTubeMusicBridge.command("seek", Long.toString(progressMs / 1000L));
    }
    private boolean syncBrowserState() {
        JsonObject state = YouTubeMusicBridge.browserState();
        long age = System.currentTimeMillis() - YouTubeMusicBridge.browserStateAt();
        if (state == null || age > 15000L) {
            if (YouTubeMusicBridge.browserStateAt() > 0L && age > 15000L) playing = false;
            return false;
        }
        try {
            String browserTrack = state.has("videoId") ? state.get("videoId").getAsString() : "";
            if (playingId != null && !playingId.equals(browserTrack)) return false;
            progressMs = Math.max(0L, Math.round(state.get("currentTime").getAsDouble() * 1000.0));
            if (state.has("duration") && state.get("duration").getAsDouble() > 0)
                durationMs = Math.round(state.get("duration").getAsDouble() * 1000.0);
            boolean ended = state.has("ended") && state.get("ended").getAsBoolean();
            if (ended && System.currentTimeMillis() < ignoreEndedUntil) return false;
            boolean paused = state.get("paused").getAsBoolean();
            progressAt = System.currentTimeMillis();
            playing = !paused && !ended;
            if (ended && !completionSent) {
                completionSent = true;
                playing = false;
                Runnable callback = finished;
                if (callback != null) callback.run();
            }
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    @Override public long positionMs() {
        if (syncBrowserState()) return progressMs;
        long pos = progressMs + (playing ? Math.max(0, System.currentTimeMillis() - progressAt) : 0);
        if (durationMs > 0 && pos >= durationMs && playing && !completionSent) {
            completionSent = true; playing = false;
            Runnable callback = finished; if (callback != null) callback.run();
        }
        return pos;
    }
    @Override public boolean isPlaying() {
        syncBrowserState();
        return playing;
    }
    @Override public void setVolume(float v) {
        volume = Math.max(0f, Math.min(1f, v));
        YouTubeMusicBridge.command("volume", "1.0");
        YouTubeMusicAudio.setVolume(volume);
    }
    @Override public void onFinished(Runnable r) { finished = r; }
    @Override public void onAudioError(Consumer<String> c) { errorSink = c; }
}
