package com.example.siprtp;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import javax.sip.*;
import javax.sip.address.SipURI;
import javax.sip.address.AddressFactory;
import javax.sip.header.*;
import javax.sip.message.MessageFactory;
import javax.sip.message.Request;
import javax.sip.message.Response;

import com.example.siprtp.MediaStreamer.Track;

public class SipRtpServer implements SipListener {

    record Config(String ip, int sipPort, Path mediaDir, int rtpMin, int rtpMax,
                  String ffmpeg, String ffprobe) {}

    private final Config cfg;
    private MessageFactory msgFactory;
    private HeaderFactory hdrFactory;
    private AddressFactory addrFactory;

    private final Map<String, Call> calls = new ConcurrentHashMap<>();
    private final Set<Integer> usedPorts = new HashSet<>();

    SipRtpServer(Config cfg) { this.cfg = cfg; }

    // ------------------------------------------------------------------ startup

    void start() throws Exception {
        SipFactory factory = SipFactory.getInstance();
        factory.setPathName("gov.nist");
        Properties props = new Properties();
        props.setProperty("javax.sip.STACK_NAME", "media-server");
        SipStack stack = factory.createSipStack(props);

        msgFactory = factory.createMessageFactory();
        hdrFactory = factory.createHeaderFactory();
        addrFactory = factory.createAddressFactory();

        for (String transport : List.of("udp", "tcp")) {
            ListeningPoint lp = stack.createListeningPoint(cfg.ip(), cfg.sipPort(), transport);
            SipProvider provider = stack.createSipProvider(lp);
            provider.addSipListener(this);
        }
        System.out.printf("SIP server listening on %s:%d (udp/tcp), media dir: %s%n",
                cfg.ip(), cfg.sipPort(), cfg.mediaDir().toAbsolutePath());
    }

    // ------------------------------------------------------------------ SIP requests

    @Override
    public void processRequest(RequestEvent e) {
        Request req = e.getRequest();
        SipProvider prov = (SipProvider) e.getSource();
        try {
            switch (req.getMethod()) {
                case Request.INVITE  -> onInvite(e, prov);
                case Request.ACK     -> onAck(req);
                case Request.BYE     -> onBye(e, prov);
                case Request.CANCEL  -> reply(e, prov, Response.CALL_OR_TRANSACTION_DOES_NOT_EXIST);
                case Request.OPTIONS -> reply(e, prov, Response.OK);
                default              -> reply(e, prov, Response.METHOD_NOT_ALLOWED);
            }
        } catch (Exception ex) {
            ex.printStackTrace();
        }
    }

    private void onInvite(RequestEvent e, SipProvider prov) throws Exception {
        Request req = e.getRequest();
        ServerTransaction st = e.getServerTransaction();
        if (st == null) st = prov.getNewServerTransaction(req);

        st.sendResponse(msgFactory.createResponse(Response.TRYING, req));

        // 1. Which file?
        String name = (req.getRequestURI() instanceof SipURI uri) ? uri.getUser() : null;
        Path file = name == null ? null : resolveMedia(name);
        if (file == null) {
            System.out.println("INVITE for '" + name + "': not found -> 404");
            finalReply(st, req, Response.NOT_FOUND);
            return;
        }

        // 2. SDP offer (delayed offer, i.e. INVITE without SDP, is not supported)
        byte[] body = req.getRawContent();
        if (body == null || body.length == 0) {
            finalReply(st, req, Response.NOT_ACCEPTABLE_HERE);
            return;
        }
        List<Sdp.Media> offer = Sdp.parse(new String(body, StandardCharsets.UTF_8));

        boolean hasAudio = MediaStreamer.hasStream(cfg.ffprobe(), file, "a");
        boolean hasVideo = MediaStreamer.hasStream(cfg.ffprobe(), file, "v");

        Sdp.Answer answer;
        try {
            answer = Sdp.negotiate(offer, hasAudio, hasVideo, this::allocPort, cfg.ip());
        } catch (IllegalStateException ex) {
            finalReply(st, req, Response.SERVICE_UNAVAILABLE);
            return;
        }
        if (answer.tracks().isEmpty()) {
            finalReply(st, req, Response.NOT_ACCEPTABLE_HERE);
            return;
        }

        // 3. 200 OK with SDP
        Response ok = msgFactory.createResponse(Response.OK, req);
        tag(ok);
        String transport = ((ViaHeader) req.getHeader(ViaHeader.NAME)).getTransport().toLowerCase();
        SipURI contact = addrFactory.createSipURI(null, cfg.ip());
        contact.setPort(cfg.sipPort());
        contact.setTransportParam(transport);
        ok.addHeader(hdrFactory.createContactHeader(addrFactory.createAddress(contact)));
        ok.setContent(answer.sdp(), hdrFactory.createContentTypeHeader("application", "sdp"));

        Dialog dialog = st.getDialog();
        Call call = new Call(callId(req), prov, dialog, file, answer.tracks());
        calls.put(call.callId, call);          // register before sending, so the ACK always finds it
        st.sendResponse(ok);
        System.out.println("Accepted call " + call.callId + " -> " + file.getFileName());
    }

    private void onAck(Request req) {
        Call call = calls.get(callId(req));
        if (call != null) call.start();
    }

    private void onBye(RequestEvent e, SipProvider prov) throws Exception {
        Call call = calls.get(callId(e.getRequest()));
        reply(e, prov, call != null ? Response.OK : Response.CALL_OR_TRANSACTION_DOES_NOT_EXIST);
        if (call != null) call.endFromRemote();
    }

    // ------------------------------------------------------------------ call state

    private final class Call {
        final String callId;
        final SipProvider provider;
        final Dialog dialog;
        final Path file;
        final List<Track> tracks;
        final AtomicBoolean started = new AtomicBoolean();
        final AtomicBoolean ended = new AtomicBoolean();
        volatile Process process;

        Call(String callId, SipProvider provider, Dialog dialog, Path file, List<Track> tracks) {
            this.callId = callId;
            this.provider = provider;
            this.dialog = dialog;
            this.file = file;
            this.tracks = tracks;
        }

        void start() {
            if (!started.compareAndSet(false, true)) return; // ignore duplicate ACKs
            try {
                process = MediaStreamer.start(cfg.ffmpeg(), file, tracks);
                process.onExit().thenRun(this::hangUpFromServer);
            } catch (IOException ex) {
                System.err.println("Cannot start ffmpeg: " + ex.getMessage());
                hangUpFromServer();
            }
        }

        /** File finished (or ffmpeg died): send BYE to the caller. */
        void hangUpFromServer() {
            if (!ended.compareAndSet(false, true)) return;
            cleanup();
            try {
                Request bye = dialog.createRequest(Request.BYE);
                dialog.sendRequest(provider.getNewClientTransaction(bye));
                System.out.println("Playback finished, sent BYE for " + callId);
            } catch (Exception ex) {
                ex.printStackTrace();
            }
        }

        void endFromRemote() {
            if (ended.compareAndSet(false, true)) {
                cleanup();
                System.out.println("Caller hung up: " + callId);
            }
        }

        void cleanup() {
            calls.remove(callId);
            Process p = process;
            if (p != null && p.isAlive()) p.destroy();
            tracks.forEach(t -> releasePort(t.localPort()));
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Matches "name" against files in the media dir, with or without extension. */
    private Path resolveMedia(String name) {
        if (!name.matches("[A-Za-z0-9._-]+") || name.contains("..")) return null; // no path traversal
        Path direct = cfg.mediaDir().resolve(name);
        if (Files.isRegularFile(direct)) return direct;
        try (Stream<Path> files = Files.list(cfg.mediaDir())) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> stripExt(p.getFileName().toString()).equals(name))
                    .sorted().findFirst().orElse(null);
        } catch (IOException ex) {
            return null;
        }
    }

    private static String stripExt(String f) {
        int i = f.lastIndexOf('.');
        return i > 0 ? f.substring(0, i) : f;
    }

    private synchronized int allocPort() {
        for (int p = cfg.rtpMin(); p < cfg.rtpMax(); p += 2) {
            if (usedPorts.add(p)) return p;
        }
        throw new IllegalStateException("No free RTP ports");
    }

    private synchronized void releasePort(int p) { usedPorts.remove(p); }

    private static String callId(Request r) {
        return ((CallIdHeader) r.getHeader(CallIdHeader.NAME)).getCallId();
    }

    private void tag(Response r) throws ParseException {
        ToHeader to = (ToHeader) r.getHeader(ToHeader.NAME);
        if (to.getTag() == null) to.setTag(Long.toHexString(ThreadLocalRandom.current().nextLong()));
    }

    private void finalReply(ServerTransaction st, Request req, int code) throws Exception {
        Response r = msgFactory.createResponse(code, req);
        tag(r);
        st.sendResponse(r);
    }

    private void reply(RequestEvent e, SipProvider prov, int code) throws Exception {
        ServerTransaction st = e.getServerTransaction();
        if (st == null) st = prov.getNewServerTransaction(e.getRequest());
        st.sendResponse(msgFactory.createResponse(code, e.getRequest()));
    }

    // ------------------------------------------------------------------ unused callbacks

    @Override public void processResponse(ResponseEvent e) { }
    @Override public void processTimeout(TimeoutEvent e) { }
    @Override public void processIOException(IOExceptionEvent e) { }
    @Override public void processTransactionTerminated(TransactionTerminatedEvent e) { }
    @Override public void processDialogTerminated(DialogTerminatedEvent e) { }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) a.put(args[i], args[i + 1]);

        Config cfg = new Config(
                a.getOrDefault("--ip", detectIp()),
                Integer.parseInt(a.getOrDefault("--port", "5060")),
                Path.of(a.getOrDefault("--media", "media")),
                Integer.parseInt(a.getOrDefault("--rtp-min", "10000")),
                Integer.parseInt(a.getOrDefault("--rtp-max", "10999")),
                a.getOrDefault("--ffmpeg", "ffmpeg"),
                a.getOrDefault("--ffprobe", "ffprobe"));

        if (!Files.isDirectory(cfg.mediaDir())) {
            throw new IllegalArgumentException("Media directory not found: " + cfg.mediaDir().toAbsolutePath());
        }
        SipRtpServer server = new SipRtpServer(cfg);
        server.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() ->
                new ArrayList<>(server.calls.values()).forEach(Call::cleanup)));
        Thread.currentThread().join();
    }

    private static String detectIp() {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(InetAddress.getByName("8.8.8.8"), 53); // no packet is actually sent
            return s.getLocalAddress().getHostAddress();
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }
}
