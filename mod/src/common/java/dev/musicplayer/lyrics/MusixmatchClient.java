package dev.musicplayer.lyrics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.musicplayer.config.PlayerConfig;
import dev.musicplayer.model.LyricLine;
import dev.musicplayer.model.Track;
import dev.musicplayer.net.SafeHttp;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Official Musixmatch API client.
 * Requires an API key and a plan/license that permits full lyrics in this application.
 * Restricted/snippet responses are deliberately rejected.
 */
public final class MusixmatchClient {
    private static final SafeHttp HTTP = new SafeHttp(Set.of("api.musixmatch.com"), Duration.ofSeconds(7));

    private MusixmatchClient() {}

    public static CompletableFuture<List<LyricLine>> fetch(Track t) {
        return LyricsIo.attempt(() -> lookup(t));
    }

    private static List<LyricLine> lookup(Track t) throws IOException, InterruptedException {
        String key = PlayerConfig.get().musixmatchApiKey == null
                ? "" : PlayerConfig.get().musixmatchApiKey.trim();
        if (key.isBlank()) return List.of();

        for (TrackMatch.Query q : TrackMatch.queries(t)) {
            if (!LyricsService.wanted(t)) return List.of();
            String url = "https://api.musixmatch.com/ws/1.1/track.search?apikey=" + enc(key)
                    + "&q_track=" + enc(TrackMatch.cleanTitle(q.title()))
                    + "&q_artist=" + enc(TrackMatch.firstArtist(q.artist()))
                    + "&f_has_lyrics=1&page_size=5";
            JsonObject root = json(get(url));
            if (root == null) continue;
            JsonArray tracks = pathArray(root, "message", "body", "track_list");
            if (tracks == null) continue;

            Candidate best = null;
            for (JsonElement e : tracks) {
                if (!e.isJsonObject()) continue;
                JsonObject item = e.getAsJsonObject();
                JsonObject track = item.has("track") && item.get("track").isJsonObject()
                        ? item.getAsJsonObject("track") : item;
                TrackMatch.Level level = TrackMatch.level(str(track, "track_name"), str(track, "artist_name"), t);
                if (level == TrackMatch.Level.NONE) continue;
                double duration = number(track, "track_length");
                double diff = TrackMatch.durationDiff(duration, t);
                if (!TrackMatch.durationFits(diff, 5, level)) continue;
                int commonId = (int) number(track, "commontrack_id");
                if (commonId <= 0) continue;
                Candidate c = new Candidate(commonId, level == TrackMatch.Level.FULL, diff);
                if (best == null || c.betterThan(best)) best = c;
            }
            if (best == null) continue;

            String lyricsUrl = "https://api.musixmatch.com/ws/1.1/track.lyrics.get?apikey="
                    + enc(key) + "&commontrack_id=" + best.commonTrackId;
            JsonObject lyricsRoot = json(get(lyricsUrl));
            if (lyricsRoot == null) continue;
            JsonObject lyrics = pathObject(lyricsRoot, "message", "body", "lyrics");
            if (lyrics == null) continue;

            // Musixmatch returns restricted snippets on plans without full-lyrics access.
            if (number(lyrics, "restricted") != 0) continue;
            String text = str(lyrics, "lyrics_body").trim();
            if (text.isBlank() || text.endsWith("...") || text.endsWith("…")) continue;
            List<LyricLine> lines = LrcParser.plain(text);
            if (!lines.isEmpty() && TrackMatch.scriptOk(t.title(), lines)) return lines;
        }
        return List.of();
    }

    private record Candidate(int commonTrackId, boolean fullMatch, double diff) {
        boolean betterThan(Candidate other) {
            if (fullMatch != other.fullMatch) return fullMatch;
            return Double.compare(Double.isNaN(diff) ? 0 : diff,
                    Double.isNaN(other.diff) ? 0 : other.diff) < 0;
        }
    }

    private static String get(String url) throws IOException, InterruptedException {
        SafeHttp.Reply r = HTTP.send("GET", url, Map.of("Accept", "application/json",
                "User-Agent", "Overtone (Minecraft mod; https://github.com/egorka3000house-afk/Overtone)"));
        if (r.status() / 100 != 2) throw new IOException("Musixmatch HTTP " + r.status());
        return r.body();
    }

    private static JsonObject json(String body) {
        try { return JsonParser.parseString(body).getAsJsonObject(); }
        catch (RuntimeException e) { return null; }
    }

    private static JsonArray pathArray(JsonObject root, String... path) {
        JsonElement e = path(root, path);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : null;
    }

    private static JsonObject pathObject(JsonObject root, String... path) {
        JsonElement e = path(root, path);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    private static JsonElement path(JsonObject root, String... path) {
        JsonElement e = root;
        for (String part : path) {
            if (e == null || !e.isJsonObject() || !e.getAsJsonObject().has(part)) return null;
            e = e.getAsJsonObject().get(part);
        }
        return e;
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static double number(JsonObject o, String key) {
        try { return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : 0; }
        catch (RuntimeException e) { return 0; }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
