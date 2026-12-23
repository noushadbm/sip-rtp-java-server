# Java SIP/RTP media server

Dial a filename from a SIP client to play prerecorded audio or video. For
example, `sip:welcome@192.168.1.100:5060` plays `media/welcome.wav` on a
server at `192.168.1.100`. Playback is one-way. The caller can hang up at
any time, and the server ends the call when playback finishes.

## Quick start

Install JDK 21 or later, Maven, and FFmpeg (including `ffprobe` and, for
video, the `libx264` encoder). Check `mvn -version` to see which JDK Maven uses.

From the project root, create the media directory and generate a 10-second
test tone. Skip the second command if you already have `media/test.wav`.

```sh
mkdir -p media
ffmpeg -n -f lavfi -i "sine=frequency=440:duration=10" media/test.wav
```

Start the server:

```sh
mvn compile exec:java
```

Look for `SIP server listening on <ip>:5060 (udp/tcp)` in the output.
From a SIP client on the same network, dial `sip:test@<ip>:5060`, replacing
`<ip>` with the printed address. Use direct SIP dialing with PCMU or PCMA
enabled. You should hear the tone, then the call should end. Press Ctrl+C
in the server terminal to stop the service.

## Media and codecs

Place files directly inside `media/`. Local media is excluded from Git.
The server checks for an exact filename first, then matches names without
the final extension. If several files match, it picks the first in sorted
order. Dial `sip:welcome.wav@<ip>:5060` to select a specific file.

Use letters, digits, periods, underscores, and hyphens in dialed names.
Names containing `..` are rejected.

FFmpeg converts the file to the codecs negotiated with the caller:

| Stream | Supported RTP output |
| --- | --- |
| Audio | G.711 PCMU (payload 0) or PCMA (payload 8), 8 kHz mono |
| Video | H.264 Baseline, level 3.1, packetization mode 1 |

The server can send one audio and one video stream per call. If only one
stream is compatible, it plays that stream alone.

## Configuration

Pass options as `--name value` pairs. For example, to select a network
interface and change the SIP port, substitute your server's local IP:

```sh
mvn compile exec:java -Dexec.args="--ip 192.168.1.100 --port 5070 --media media"
```

| Option | Default | Purpose |
| --- | --- | --- |
| `--ip` | Auto-detected | Local address to bind and advertise in SIP and SDP |
| `--port` | `5060` | SIP port for UDP and TCP |
| `--media` | `media` | Existing directory containing playable files |
| `--rtp-min` | `10000` | First local RTP port; use an even number |
| `--rtp-max` | `10999` | Exclusive upper bound for RTP port allocation |
| `--ffmpeg` | `ffmpeg` | FFmpeg executable name or path |
| `--ffprobe` | `ffprobe` | FFprobe executable name or path |

The server allocates local RTP ports in steps of two, leaving the next
port for RTCP. Media travels over UDP to the address and ports advertised
by the client, even when SIP uses TCP.

## How a call works

The Java sources are in `src/main/java/com/example/siprtp/`.

1. `SipRtpServer.java` receives an `INVITE`, finds the requested file, and
   asks `MediaStreamer.java` to inspect its tracks with FFprobe.
2. `Sdp.java` reads the client's SDP offer, selects compatible codecs, and
   builds a `sendonly` answer. The server returns it in `200 OK`.
3. On `ACK`, `MediaStreamer.java` starts one FFmpeg process for the call.
   FFmpeg sends RTP directly to the client.
4. A caller's `BYE` stops playback. If FFmpeg exits first, the server sends
   `BYE`. In either case, the server releases the call's ports.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| `Media directory not found` | Create `media/` in the working directory or set `--media`. |
| `404 Not Found` | Check the dialed name and the media directory printed at startup. |
| `405 Method Not Allowed` on `REGISTER` | Use direct SIP dialing. The server doesn't register accounts. |
| `488 Not Acceptable Here` | Include SDP in the initial `INVITE`. Check for a compatible codec and confirm `ffprobe` can read the file. |
| `503 Service Unavailable` | Check whether the configured RTP port range is exhausted. |
| Call connects but there's no media | Check FFmpeg output, the client's advertised IP and UDP ports, and firewall rules. The server doesn't perform NAT traversal. |
