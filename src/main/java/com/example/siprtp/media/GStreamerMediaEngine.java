package com.example.siprtp.media;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.log4j.Logger;
import org.freedesktop.gstreamer.*;
import org.freedesktop.gstreamer.elements.PlayBin;
import org.freedesktop.gstreamer.elements.PlayFlags;

/** One in-process playback clock per call, with an RTP sink per negotiated stream. */
public final class GStreamerMediaEngine implements MediaEngine {
    private static final Logger LOG = Logger.getLogger(GStreamerMediaEngine.class);
    private final boolean videoEnabled;

    public GStreamerMediaEngine() {
        // JNA's default search path can omit Homebrew, especially on Apple Silicon.
        if (System.getProperty("os.name").startsWith("Mac") && System.getProperty("jna.library.path") == null) {
            for (String dir : List.of("/opt/homebrew/lib", "/usr/local/lib")) {
                if (Files.isRegularFile(Path.of(dir, "libgstreamer-1.0.dylib"))) {
                    System.setProperty("jna.library.path", dir);
                    break;
                }
            }
        }
        try {
            Gst.init(Version.BASELINE, "sip-rtp-server");
            LOG.info(Gst.getVersionString());
            for (String name : List.of("playbin", "fakesink", "audioconvert", "audioresample",
                    "mulawenc", "alawenc", "rtppcmupay", "rtppcmapay", "udpsink")) {
                ElementFactory.find(name);
            }
        } catch (LinkageError | RuntimeException ex) {
            throw new IllegalStateException("Install GStreamer with base and good plugins or use --engine ffmpeg", ex);
        }
        boolean video = true;
        try {
            for (String name : List.of("videoconvert", "x264enc", "rtph264pay")) ElementFactory.find(name);
        } catch (IllegalArgumentException ex) {
            LOG.warn("GStreamer H.264 output disabled: " + ex.getMessage());
            video = false;
        }
        videoEnabled = video;
    }

    @Override public Streams inspect(Path file) {
        // Preroll into dummy sinks to discover decodable streams without playing locally.
        PlayBin probe = new PlayBin("probe", file.toUri());
        try {
            probe.setFlags(EnumSet.of(PlayFlags.AUDIO, PlayFlags.VIDEO));
            probe.setAudioSink(ElementFactory.make("fakesink", "audio"));
            probe.setVideoSink(ElementFactory.make("fakesink", "video"));
            if (probe.pause() == StateChangeReturn.FAILURE || probe.getState(5, TimeUnit.SECONDS) != State.PAUSED) {
                LOG.warn("Unable to decode " + file + "; check GStreamer input plugins");
                return new Streams(false, false);
            }
            return new Streams(probe.getNAudio() > 0, videoEnabled && (int) probe.get("n-video") > 0);
        } catch (RuntimeException ex) {
            LOG.warn("Cannot inspect " + file, ex);
            return new Streams(false, false);
        } finally {
            release(probe);
        }
    }

    @Override public MediaSession start(Path file, List<Track> tracks, Runnable onFinished) {
        PlayBin player = new PlayBin("call", file.toUri());
        try {
            EnumSet<PlayFlags> flags = EnumSet.noneOf(PlayFlags.class);
            for (Track track : tracks) {
                LOG.info("GStreamer RTP " + track);
                if (track.type().equals("audio")) {
                    flags.add(PlayFlags.AUDIO);
                    player.setAudioSink(rtpSink(track));
                } else {
                    flags.add(PlayFlags.VIDEO);
                    player.setVideoSink(rtpSink(track));
                }
            }
            player.setFlags(flags);
            Bus bus = player.getBus();
            // Never stop the pipeline from its native message callback.
            bus.connect((Bus.EOS) source -> Gst.invokeLater(onFinished));
            bus.connect((Bus.ERROR) (source, code, message) -> {
                LOG.error("GStreamer playback failed for " + file + ": " + message);
                Gst.invokeLater(onFinished);
            });
            if (player.play() == StateChangeReturn.FAILURE) {
                throw new IllegalStateException("GStreamer failed to play " + file);
            }
            return () -> release(player);
        } catch (RuntimeException ex) {
            release(player);
            throw ex;
        }
    }

    private static Bin rtpSink(Track track) {
        String encoder;
        if (track.type().equals("audio")) {
            encoder = "audioconvert ! audioresample ! audio/x-raw,rate=8000,channels=1 ! "
                    + (track.payloadType() == 0 ? "mulawenc ! rtppcmupay" : "alawenc ! rtppcmapay")
                    + " min-ptime=20000000 max-ptime=20000000";
        } else {
            encoder = "videoconvert ! video/x-raw,format=I420 ! x264enc tune=zerolatency "
                    + "speed-preset=veryfast bitrate=800 key-int-max=50 ! "
                    + "video/x-h264,profile=baseline,level=(string)3.1 ! rtph264pay config-interval=-1 mtu=1200";
        }
        Bin sink = Gst.parseBinFromDescription(encoder + " pt=" + track.payloadType()
                + " ! udpsink name=output sync=true", true);
        Element output = sink.getElementByName("output");
        output.set("host", track.remoteIp());
        output.set("port", track.remotePort());
        output.set("bind-port", track.localPort());
        return sink;
    }

    private static void release(PlayBin player) {
        player.stop();
        player.dispose();
    }
}
