package com.example.siprtp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Thin wrapper around ffprobe/ffmpeg. */
final class MediaStreamer {

    record Track(String type, String remoteIp, int remotePort, int localPort, int payloadType, String codec) {}

    /** selector: "a" for audio, "v" for video. */
    static boolean hasStream(String ffprobe, Path file, String selector) {
        try {
            Process p = new ProcessBuilder(ffprobe, "-v", "error", "-select_streams", selector,
                    "-show_entries", "stream=index", "-of", "csv=p=0", file.toString())
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            return !out.isEmpty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException e) {
            System.err.println("ffprobe failed: " + e.getMessage());
            return false;
        }
    }

    static Process start(String ffmpeg, Path file, List<Track> tracks) throws IOException {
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
        System.out.println("Starting: " + String.join(" ", cmd));
        return new ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    /** localrtpport makes the RTP source port match the port we advertised in SDP. */
    private static String url(Track t, int pktSize) {
        return "rtp://%s:%d?localrtpport=%d&pkt_size=%d"
                .formatted(t.remoteIp(), t.remotePort(), t.localPort(), pktSize);
    }

    private MediaStreamer() {}
}
