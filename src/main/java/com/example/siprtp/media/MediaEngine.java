package com.example.siprtp.media;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public interface MediaEngine {
    record Track(String type, String remoteIp, int remotePort, int localPort, int payloadType, String codec) {}
    record Streams(boolean audio, boolean video) {}

    Streams inspect(Path file);

    /** Start one call. Completion includes playback errors; close cancels playback. */
    MediaSession start(Path file, List<Track> tracks, Runnable onFinished) throws IOException;

    interface MediaSession extends AutoCloseable {
        @Override void close();
    }
}
