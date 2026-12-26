package com.example.siprtp;

import java.util.*;
import java.util.function.IntSupplier;

import com.example.siprtp.media.MediaEngine.Track;

/** Minimal SDP offer parser and answer builder. */
final class Sdp {

    static final class Media {
        String type;
        int port;
        String ip;
        final List<Integer> pts = new ArrayList<>();
        final Map<Integer, String> rtpmap = new HashMap<>();
    }

    record Answer(String sdp, List<Track> tracks) {}

    static List<Media> parse(String sdp) {
        String sessionIp = null;
        List<Media> list = new ArrayList<>();
        Media cur = null;
        for (String line : sdp.split("\\r?\\n")) {
            if (line.length() < 3 || line.charAt(1) != '=') continue;
            String v = line.substring(2).trim();
            try {
                switch (line.charAt(0)) {
                    case 'c' -> {
                        String[] p = v.split("\\s+");
                        if (p.length >= 3) {
                            if (cur == null) sessionIp = p[2]; else cur.ip = p[2];
                        }
                    }
                    case 'm' -> {
                        String[] p = v.split("\\s+");
                        cur = new Media();
                        cur.type = p[0];
                        cur.port = Integer.parseInt(p[1]);
                        list.add(cur);
                        for (int i = 3; i < p.length; i++) cur.pts.add(Integer.parseInt(p[i]));
                    }
                    case 'a' -> {
                        if (cur != null && v.startsWith("rtpmap:")) {
                            int sp = v.indexOf(' ');
                            cur.rtpmap.put(Integer.parseInt(v.substring(7, sp)), v.substring(sp + 1));
                        }
                    }
                    default -> { }
                }
            } catch (RuntimeException ignored) {
                // malformed or non-RTP line: skip it (that media section will be rejected)
            }
        }
        for (Media m : list) if (m.ip == null) m.ip = sessionIp;
        return list;
    }

    /** Builds the SDP answer (same m-line order as the offer) and the list of tracks to stream. */
    static Answer negotiate(List<Media> offer, boolean fileHasAudio, boolean fileHasVideo,
                            IntSupplier ports, String serverIp) {
        long id = System.currentTimeMillis() / 1000;
        StringBuilder sb = new StringBuilder()
                .append("v=0\r\n")
                .append("o=- ").append(id).append(' ').append(id).append(" IN IP4 ").append(serverIp).append("\r\n")
                .append("s=Media Server\r\n")
                .append("c=IN IP4 ").append(serverIp).append("\r\n")
                .append("t=0 0\r\n");

        List<Track> tracks = new ArrayList<>();
        boolean audioDone = false, videoDone = false;

        for (Media m : offer) {
            Track t = null;
            if (m.ip != null && m.port > 0 && m.type != null) {
                if (m.type.equals("audio") && !audioDone && fileHasAudio) {
                    Integer pt = m.pts.stream().filter(p -> p == 0 || p == 8).findFirst().orElse(null);
                    if (pt != null) {
                        t = new Track("audio", m.ip, m.port, ports.getAsInt(), pt, pt == 0 ? "pcm_mulaw" : "pcm_alaw");
                        audioDone = true;
                    }
                } else if (m.type.equals("video") && !videoDone && fileHasVideo) {
                    Integer pt = m.rtpmap.entrySet().stream()
                            .filter(e -> e.getValue().toUpperCase().startsWith("H264/"))
                            .map(Map.Entry::getKey).sorted().findFirst().orElse(null);
                    if (pt != null) {
                        t = new Track("video", m.ip, m.port, ports.getAsInt(), pt, "h264");
                        videoDone = true;
                    }
                }
            }

            if (t == null) { // reject this media section
                sb.append("m=").append(m.type).append(" 0 RTP/AVP ")
                  .append(m.pts.isEmpty() ? 0 : m.pts.get(0)).append("\r\n");
                continue;
            }

            tracks.add(t);
            sb.append("m=").append(t.type()).append(' ').append(t.localPort())
              .append(" RTP/AVP ").append(t.payloadType()).append("\r\n");
            if (t.type().equals("audio")) {
                sb.append("a=rtpmap:").append(t.payloadType()).append(' ')
                  .append(t.payloadType() == 0 ? "PCMU" : "PCMA").append("/8000\r\n");
                sb.append("a=ptime:20\r\n");
            } else {
                sb.append("a=rtpmap:").append(t.payloadType()).append(" H264/90000\r\n");
                sb.append("a=fmtp:").append(t.payloadType())
                  .append(" profile-level-id=42e01f;packetization-mode=1\r\n");
            }
            sb.append("a=sendonly\r\n");
        }
        return new Answer(sb.toString(), tracks);
    }

    private Sdp() {}
}
