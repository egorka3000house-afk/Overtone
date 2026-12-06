package dev.musicplayer.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Live PCM sink for the optional YouTube Music tab-capture bridge.
 * Audio is emitted by the game's Java audio output path; no audio is written to disk.
 */
public final class YouTubeMusicAudio {
    private static final AudioFormat FORMAT = new AudioFormat(48_000f, 16, 2, true, false);
    private static final ArrayBlockingQueue<byte[]> CHUNKS = new ArrayBlockingQueue<>(96);
    private static volatile Thread worker;
    private static volatile SourceDataLine line;
    private static volatile boolean running;
    private static volatile boolean paused;
    private static volatile float volume = 0.8f;

    private YouTubeMusicAudio() {}

    public static void offer(byte[] pcm) {
        if (pcm == null || pcm.length == 0 || pcm.length > 65536) return;
        // Drop the oldest packet under pressure rather than allowing unbounded latency.
        if (!CHUNKS.offer(pcm)) {
            CHUNKS.poll();
            CHUNKS.offer(pcm);
        }
    }

    public static synchronized void start() {
        stop();
        running = true;
        paused = false;
        Thread t = new Thread(YouTubeMusicAudio::pump, "overtone-youm-game-audio");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    public static synchronized void stop() {
        running = false;
        paused = false;
        CHUNKS.clear();
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
        SourceDataLine l = line;
        line = null;
        if (l != null) {
            try { l.stop(); l.flush(); l.close(); } catch (Exception ignored) {}
        }
    }

    public static void pause() {
        paused = true;
        SourceDataLine l = line;
        if (l != null) l.stop();
    }

    public static void resume() {
        paused = false;
        SourceDataLine l = line;
        if (l != null) l.start();
    }

    public static void setVolume(float value) {
        volume = Math.max(0f, Math.min(1f, value));
    }

    private static void pump() {
        SourceDataLine output = null;
        try {
            DataLine.Info info = new DataLine.Info(SourceDataLine.class, FORMAT);
            output = (SourceDataLine) AudioSystem.getLine(info);
            output.open(FORMAT, 48_000);
            line = output;
            output.start();
            while (running && worker == Thread.currentThread() && !Thread.currentThread().isInterrupted()) {
                if (paused) {
                    output.stop();
                    Thread.sleep(25);
                    continue;
                }
                if (!output.isRunning()) output.start();
                byte[] chunk = CHUNKS.poll(250, TimeUnit.MILLISECONDS);
                if (chunk == null) continue;
                float gain = volume;
                if (gain < 0.999f) {
                    byte[] scaled = Arrays.copyOf(chunk, chunk.length);
                    for (int i = 0; i + 1 < scaled.length; i += 2) {
                        short sample = (short) ((scaled[i] & 0xff) | (scaled[i + 1] << 8));
                        sample = (short) (sample * gain);
                        scaled[i] = (byte) sample;
                        scaled[i + 1] = (byte) (sample >>> 8);
                    }
                    chunk = scaled;
                }
                output.write(chunk, 0, chunk.length);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable error) {
            dev.musicplayer.MusicPlayerMod.LOGGER.warn("YouTube Music in-game audio output failed", error);
        } finally {
            if (line == output) line = null;
            if (output != null) {
                try { output.stop(); output.flush(); output.close(); } catch (Exception ignored) {}
            }
        }
    }
}
