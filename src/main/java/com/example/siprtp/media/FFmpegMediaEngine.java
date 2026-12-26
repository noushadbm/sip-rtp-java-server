package com.example.siprtp.media;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;

/** Thin wrapper around ffprobe/ffmpeg. */
public record FFmpegMediaEngine(String ffmpeg, String ffprobe) implements MediaEngine {
    private static final Logger LOG = Logger.getLogger(FFmpegMediaEngine.class);

    @Override public Streams inspect(Path file) {
        return new Streams(hasStream(ffprobe, file, "a"), hasStream(ffprobe, file, "v"));
    }

    /** selector: "a" for audio, "v" for video. */
    private static boolean hasStream(String ffprobe, Path file, String selector) {
        try {
            Process p = new ProcessBuilder(ffprobe, "-v", "error", "-select_streams", selector,
                    "-show_entries", "stream=index", "-of", "csv=p=0", file.toString())
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.waitFor() != 0) {
                LOG.warn("FFprobe failed for " + file + ": " + out);
                return false;
            }
            return !out.isEmpty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            LOG.error("Cannot run FFprobe for " + file, e);
            return false;
        }
    }

    @Override public MediaSession start(Path file, List<Track> tracks, Runnable onFinished) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(
                ffmpeg, "-hide_banner", "-loglevel", "warning", "-nostdin",
                "-re", "-i", file.toString()));

        for (Track t : tracks) {
            if (t.type().equals("audio")) {
                // 172 bytes = 12 byte RTP header + 160 bytes payload = 20 ms of 8 kHz G.711
                cmd.addAll(List.of("-map", "0:a:0", "-c:a", t.codec(), "-ar", "8000", "-ac", "1",
                        "-payload_type", String.valueOf(t.payloadType()),
                        "-f", "rtp", url(t, 172)));
            } else {
                cmd.addAll(List.of("-map", "0:v:0", "-c:v", "libx264",
                        "-profile:v", "baseline", "-level", "3.1", "-pix_fmt", "yuv420p",
                        "-preset", "veryfast", "-tune", "zerolatency",
                        "-b:v", "800k", "-maxrate", "800k", "-bufsize", "1600k", "-g", "50",
                        "-bsf:v", "dump_extra=freq=keyframe",
                        "-payload_type", String.valueOf(t.payloadType()),
                        "-f", "rtp", url(t, 1200)));
            }
        }
        LOG.info("Starting: " + String.join(" ", cmd));
        Process process = new ProcessBuilder(cmd).start();
        // Drain both pipes even when DEBUG is disabled so FFmpeg cannot block on output.
        logOutput(process.inputReader(StandardCharsets.UTF_8), process.pid(), Level.DEBUG);
        logOutput(process.errorReader(StandardCharsets.UTF_8), process.pid(), Level.WARN);
        process.onExit().thenRunAsync(onFinished);
        return () -> {
            if (process.isAlive()) process.destroy();
        };
    }

    private static void logOutput(BufferedReader reader, long pid, Level level) {
        Thread.ofVirtual().name("ffmpeg-" + pid).start(() -> {
            try (reader) {
                String line;
                while ((line = reader.readLine()) != null) {
                    LOG.log(level, line);
                }
            } catch (IOException e) {
                LOG.debug("FFmpeg[" + pid + "] output closed", e);
            }
        });
    }

    /** localrtpport makes the RTP source port match the port we advertised in SDP. */
    private static String url(Track t, int pktSize) {
        return "rtp://%s:%d?localrtpport=%d&pkt_size=%d"
                .formatted(t.remoteIp(), t.remotePort(), t.localPort(), pktSize);
    }
}
