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

/** lrc.red client. Requires a contact email in User-Agent and visible attribution in the UI. */
public final class LrcRedClient {
    private static final SafeHttp HTTP = new SafeHttp(Set.of("lrc.red"), Duration.ofSeconds(7));
    private static final double MAX_DURATION_DIFF_SECONDS = 5;

    private LrcRedClient() {}

    public static CompletableFuture<List<LyricLine>> fetch(Track t) {
        return LyricsIo.attempt(() -> lookup(t));
    }

    private static List<LyricLine> lookup(Track t) throws IOException, InterruptedException {
        String email = PlayerConfig.get().lrcRedContactEmail == null
                ? "" : PlayerConfig.get().lrcRedContactEmail.trim();
        if (email.isBlank()) return List.of();

        Map<String, String> headers = Map.of(
                "User-Agent", "Overtone (https://github.com/egorka3000house-afk/Overtone; contact: " + email + ")",
                "Accept", "application/json, application/ttml+xml, application/xml, text/plain");

        for (TrackMatch.Query q : TrackMatch.queries(t)) {
            if (!LyricsService.wanted(t)) return List.of();
            String query = TrackMatch.cleanTitle(q.title()) + " " + TrackMatch.firstArtist(q.artist());
            String body = get("https://lrc.red/search.json?q=" + enc(query), headers);
            if (body == null) continue;

            JsonArray hits;
            try {
                hits = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("hits");
            } catch (RuntimeException e) {
                continue;
            }
            if (hits == null) continue;

            Candidate best = null;
            for (JsonElement hit : hits) {
                if (!hit.isJsonObject()) continue;
                JsonObject o = hit.getAsJsonObject();
                String isrc = str(o, "isrc");
                if (isrc.isBlank()) continue;
                TrackMatch.Level level = TrackMatch.level(str(o, "title"), str(o, "artist"), t);
                if (level == TrackMatch.Level.NONE) continue;
                double duration = number(o, "duration");
                double diff = TrackMatch.durationDiff(duration, t);
                if (!TrackMatch.durationFits(diff, MAX_DURATION_DIFF_SECONDS, level)) continue;
                Candidate c = new Candidate(isrc, level == TrackMatch.Level.FULL, diff);
                if (best == null || c.betterThan(best)) best = c;
            }
            if (best == null) continue;

            String ttml = get("https://lrc.red/s/" + enc(best.isrc) + ".ttml", headers);
            if (ttml == null || ttml.isBlank()) continue;
            List<LyricLine> lines = TtmlParser.parse(ttml);
            if (!lines.isEmpty() && TrackMatch.scriptOk(t.title(), lines)) return lines;
        }
        return List.of();
    }

    private record Candidate(String isrc, boolean fullMatch, double diff) {
        boolean betterThan(Candidate other) {
            if (fullMatch != other.fullMatch) return fullMatch;
            return Double.compare(Double.isNaN(diff) ? 0 : diff,
                    Double.isNaN(other.diff) ? 0 : other.diff) < 0;
        }
    }

    private static String get(String url, Map<String, String> headers) throws IOException, InterruptedException {
        SafeHttp.Reply r = HTTP.send("GET", url, headers);
        if (r.status() == 404) return null;
        if (r.status() / 100 != 2) throw new IOException("lrc.red HTTP " + r.status());
        return r.body();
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
