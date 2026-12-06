package dev.musicplayer.provider;

import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.skeleton.Client;
import dev.lavalink.youtube.track.format.FormatInfo;
import dev.lavalink.youtube.track.format.StreamFormat;
import dev.lavalink.youtube.track.format.TrackFormats;
import dev.musicplayer.MusicPlayerMod;
import dev.musicplayer.audio.AacPlayer;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.HttpRequestInterceptor;
import org.apache.http.HttpHost;
import org.apache.http.protocol.HttpCoreContext;
import org.apache.http.util.EntityUtils;

import java.io.IOException;
import java.net.URI;
import java.util.Comparator;
import java.util.function.Consumer;

/**
 * Resolves a YouTube AAC/M4A stream and decodes it with Overtone's existing JAAD audio engine.
 * The YouTube source library is used only for extraction and signature handling, not PCM decoding.
 */
public final class YouTubeMusicPlayback {
    private static final long MAX_AUDIO_BYTES = 128L * 1024L * 1024L;
    private static final YoutubeAudioSourceManager SOURCE =
            new YoutubeAudioSourceManager(true, new dev.lavalink.youtube.clients.AndroidVr(),
                    new dev.lavalink.youtube.clients.Web(), new dev.lavalink.youtube.clients.WebEmbedded());
    private static final AacPlayer PLAYER = new AacPlayer();

    private static volatile boolean running;
    private static volatile Runnable finished;
    private static volatile Consumer<String> errorSink;
    private static volatile float volume = 0.8f;

    static {
        SOURCE.getHttpInterfaceManager().configureBuilder(builder ->
                builder.addInterceptorFirst((HttpRequestInterceptor) (request, context) -> {
                    String cookieHeader = YouTubeMusicBridge.cookieHeader();
                    if (cookieHeader == null || cookieHeader.isBlank()) return;
                    try {
                        String host = URI.create(request.getRequestLine().getUri()).getHost();
                        // youtube-source often executes relative request paths. In that case,
                        // resolve the actual destination from Apache's request context.
                        if (host == null) {
                            Object target = context.getAttribute(HttpCoreContext.HTTP_TARGET_HOST);
                            if (target instanceof HttpHost httpHost) host = httpHost.getHostName();
                        }
                        if (host != null && (host.equalsIgnoreCase("youtube.com") || host.toLowerCase(java.util.Locale.ROOT).endsWith(".youtube.com"))) {
                            request.setHeader("Cookie", cookieHeader);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Ignore malformed request URIs; do not attach cookies to unknown hosts.
                    }
                }));
        PLAYER.onError(error -> {
            running = false;
            MusicPlayerMod.LOGGER.warn("YouTube Music AAC playback failed", error);
            Consumer<String> sink = errorSink;
            if (sink != null) sink.accept(error.getMessage() == null ? "YouTube audio playback failed." : error.getMessage());
        });
    }

    private YouTubeMusicPlayback() {}

    public static synchronized void play(String videoId) throws Exception {
        if (!YouTubeMusicBridge.connected()) {
            throw new IOException("Сначала подключи сессию YouTube Music через расширение.");
        }
        stop();
        byte[] audio = resolveAndDownloadAac(videoId);
        PLAYER.setVolume(volume);
        running = true;
        PLAYER.play(audio, 0L, () -> {
            running = false;
            Runnable callback = finished;
            if (callback != null) callback.run();
        });
    }

    private static byte[] resolveAndDownloadAac(String videoId) throws Exception {
        Exception lastError = null;
        try (HttpInterface http = SOURCE.getInterface()) {
            for (Client client : SOURCE.getClients()) {
                if (!client.supportsFormatLoading()) continue;
                http.getContext().setAttribute(Client.OAUTH_CLIENT_ATTRIBUTE, client.supportsOAuth());
                try {
                    TrackFormats formats = client.loadFormats(SOURCE, http, videoId);
                    if (formats == null) {
                        MusicPlayerMod.LOGGER.debug("YouTube client {} returned no formats for {}", client.getIdentifier(), videoId);
                        continue;
                    }
                    StreamFormat aac = formats.getFormats().stream()
                            .filter(f -> f.getInfo() == FormatInfo.MP4_AAC_LC)
                            // Prefer the default audio track, but don't reject AAC if YouTube
                            // omits or mislabels the default-track flag.
                            .max(Comparator.comparingInt((StreamFormat f) -> f.isDefaultAudioTrack() ? 1 : 0)
                                    .thenComparingLong(StreamFormat::getBitrate))
                            .orElse(null);
                    if (aac == null) {
                        MusicPlayerMod.LOGGER.warn("YouTube client {} returned no AAC format for {}. Available formats: {}",
                                client.getIdentifier(), videoId,
                                formats.getFormats().stream().map(f -> String.valueOf(f.getType())).distinct().toList());
                        continue;
                    }

                    URI url = aac.getUrl();
                    if (client.requirePlayerScript()) {
                        url = SOURCE.getCipherManager().resolveFormatUrl(http, formats.getPlayerScriptUrl(), aac);
                        url = client.transformPlaybackUri(aac.getUrl(), url);
                    }
                    return downloadAac(http, url);
                } catch (Throwable error) {
                    // youtube-source declares CannotBeLoaded outside the Exception hierarchy.
                    if (error instanceof Error fatal) throw fatal;
                    lastError = new Exception("YouTube client " + client.getIdentifier() + " failed: " + error.getMessage(), error);
                    MusicPlayerMod.LOGGER.warn("YouTube client {} failed to resolve formats for {}", client.getIdentifier(), videoId, error);
                }
            }
        }
        throw new IOException(lastError == null
                ? "YouTube не вернул поддерживаемый AAC/M4A-поток. Проверьте авторизацию и доступность трека."
                : "Не удалось получить аудиопоток YouTube: " + lastError.getMessage(), lastError);
    }

    private static byte[] downloadAac(HttpInterface http, URI url) throws Exception {
        HttpGet request = new HttpGet(url);
        request.setHeader("Accept", "*/*");
        try (CloseableHttpResponse response = http.execute(request)) {
            int status = response.getStatusLine().getStatusCode();
            if (status < 200 || status >= 300) {
                throw new IOException("YouTube audio CDN returned HTTP " + status + ".");
            }
            if (response.getEntity() == null) throw new IOException("YouTube returned an empty audio stream.");
            long length = response.getEntity().getContentLength();
            if (length > MAX_AUDIO_BYTES) throw new IOException("YouTube audio stream is unexpectedly large.");
            byte[] data = EntityUtils.toByteArray(response.getEntity());
            if (data.length == 0 || data.length > MAX_AUDIO_BYTES) {
                throw new IOException("YouTube returned an invalid or oversized audio stream.");
            }
            return data;
        }
    }

    public static synchronized void stop() {
        running = false;
        PLAYER.stop();
    }

    public static void pause() { PLAYER.pause(); }
    public static void resume() { PLAYER.resume(); }
    public static void seek(long positionMs) { PLAYER.seek(Math.max(0L, positionMs)); }
    public static long positionMs() { return Math.max(0L, PLAYER.positionMs()); }
    public static boolean isPlaying() { return running && PLAYER.isPlaying(); }
    public static void setVolume(float value) {
        volume = Math.max(0f, Math.min(1f, value));
        PLAYER.setVolume(volume);
    }
    public static void onFinished(Runnable callback) { finished = callback; }
    public static void onError(Consumer<String> callback) { errorSink = callback; }
}
