package dev.musicplayer.provider;

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.Music;
import dev.lavalink.youtube.clients.Web;
import dev.lavalink.youtube.clients.WebEmbedded;
import dev.musicplayer.MusicPlayerMod;
import dev.musicplayer.audio.YouTubeMusicAudio;
import org.apache.http.HttpRequestInterceptor;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Direct YouTube audio playback inside the game. The browser companion only supplies cookies. */
public final class YouTubeMusicPlayback {
    private static final DefaultAudioPlayerManager MANAGER = new DefaultAudioPlayerManager();
    private static final YoutubeAudioSourceManager SOURCE =
            new YoutubeAudioSourceManager(true, new Music(), new Web(), new WebEmbedded());
    private static final AudioPlayer PLAYER;

    private static volatile Thread frameWorker;
    private static volatile boolean running;
    private static volatile Runnable finished;
    private static volatile Consumer<String> errorSink;

    static {
        MANAGER.getConfiguration().setOutputFormat(StandardAudioDataFormats.DISCORD_PCM_S16_LE);
        SOURCE.getHttpInterfaceManager().configureBuilder(builder ->
                builder.addInterceptorFirst((HttpRequestInterceptor) (request, context) -> {
                    String cookieHeader = YouTubeMusicBridge.cookieHeader();
                    if (cookieHeader == null || cookieHeader.isBlank()) return;
                    try {
                        String host = URI.create(request.getRequestLine().getUri()).getHost();
                        if (host != null && (host.equals("youtube.com") || host.endsWith(".youtube.com"))) {
                            request.setHeader("Cookie", cookieHeader);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Relative requests do not receive account cookies.
                    }
                }));
        MANAGER.registerSourceManager(SOURCE);
        PLAYER = MANAGER.createPlayer();
    }

    private YouTubeMusicPlayback() {}

    public static synchronized void play(String videoId) throws Exception {
        if (!YouTubeMusicBridge.connected()) throw new IOException("Сначала подключи сессию YouTube Music через расширение.");
        stop();
        AudioItem item = MANAGER.loadItemSync("https://www.youtube.com/watch?v=" + videoId);
        AudioTrack track = null;
        if (item instanceof AudioTrack audioTrack) {
            track = audioTrack;
        } else if (item instanceof AudioPlaylist playlist) {
            List<AudioTrack> tracks = playlist.getTracks();
            if (!tracks.isEmpty()) track = tracks.get(0);
        }
        if (track == null) throw new IOException("YouTube Music не смог предоставить аудиопоток для этого трека.");
        PLAYER.playTrack(track);
        YouTubeMusicAudio.start();
        running = true;
        Thread worker = new Thread(YouTubeMusicPlayback::pumpFrames, "overtone-youm-stream");
        worker.setDaemon(true);
        frameWorker = worker;
        worker.start();
    }

    private static void pumpFrames() {
        AudioTrack startedTrack = PLAYER.getPlayingTrack();
        try {
            while (running && frameWorker == Thread.currentThread() && !Thread.currentThread().isInterrupted()) {
                AudioFrame frame = PLAYER.provide(100, TimeUnit.MILLISECONDS);
                if (frame != null && frame.getDataLength() > 0) {
                    byte[] pcm = new byte[frame.getDataLength()];
                    frame.getData(pcm, 0);
                    YouTubeMusicAudio.offer(pcm);
                }
                if (startedTrack != null && PLAYER.getPlayingTrack() == null) {
                    running = false;
                    YouTubeMusicAudio.stop();
                    Runnable callback = finished;
                    if (callback != null) callback.run();
                    return;
                }
            }
        } catch (TimeoutException ignored) {
            // No frame arrived during this poll; keep waiting for the stream.
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable error) {
            MusicPlayerMod.LOGGER.warn("YouTube Music stream playback failed", error);
            running = false;
            YouTubeMusicAudio.stop();
            Consumer<String> sink = errorSink;
            if (sink != null) sink.accept(error.getMessage() == null ? "YouTube audio stream failed." : error.getMessage());
        }
    }

    public static synchronized void stop() {
        running = false;
        Thread worker = frameWorker;
        frameWorker = null;
        if (worker != null) worker.interrupt();
        PLAYER.stopTrack();
        YouTubeMusicAudio.stop();
    }

    public static void pause() {
        PLAYER.setPaused(true);
        YouTubeMusicAudio.pause();
    }

    public static void resume() {
        PLAYER.setPaused(false);
        YouTubeMusicAudio.resume();
    }

    public static void seek(long positionMs) {
        AudioTrack track = PLAYER.getPlayingTrack();
        if (track != null) track.setPosition(Math.max(0L, positionMs));
    }

    public static long positionMs() {
        AudioTrack track = PLAYER.getPlayingTrack();
        return track == null ? 0L : Math.max(0L, track.getPosition());
    }

    public static boolean isPlaying() {
        return running && PLAYER.getPlayingTrack() != null && !PLAYER.isPaused();
    }

    public static void setVolume(float volume) {
        YouTubeMusicAudio.setVolume(volume);
    }

    public static void onFinished(Runnable callback) {
        finished = callback;
    }

    public static void onError(Consumer<String> callback) {
        errorSink = callback;
    }
}
