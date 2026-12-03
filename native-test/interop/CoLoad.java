import io.github.sendablemetatype.webrtc.*;
import tel.schich.libdatachannel.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Queue;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.function.Consumer;

class CoLoad {
    record Candidate(String sdp, String mid) {}

    static <T> T result(CompletableFuture<T> result) throws Exception {
        return result.get(8, TimeUnit.SECONDS);
    }

    static RTCSessionDescription offer(RTCPeerConnection peer) throws Exception {
        var result = new CompletableFuture<RTCSessionDescription>();
        peer.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
            public void onSuccess(RTCSessionDescription offer) { result.complete(offer); }
            public void onFailure(String why) { result.completeExceptionally(new IllegalStateException(why)); }
        });
        return result(result);
    }

    static void setDescription(Consumer<SetSessionDescriptionObserver> attach) throws Exception {
        var result = new CompletableFuture<Void>();
        attach.accept(new SetSessionDescriptionObserver() {
            public void onSuccess() { result.complete(null); }
            public void onFailure(String why) { result.completeExceptionally(new IllegalStateException(why)); }
        });
        result(result);
    }

    static boolean roundTrip(PeerConnectionFactory factory, int iteration) throws Exception {
        byte[] fromWeb = { 1, 2, 3, 4 };
        byte[] fromLdc = { 9, 8, 7, 6 };
        var webMessage = new CompletableFuture<byte[]>();
        var ldcMessage = new CompletableFuture<byte[]>();
        Queue<RTCIceCandidate> webCandidates = new ConcurrentLinkedQueue<>();
        Queue<Candidate> ldcCandidates = new ConcurrentLinkedQueue<>();
        var gatheringDone = new CompletableFuture<Void>();
        var web = factory.createPeerConnection(new RTCConfiguration(), candidate -> webCandidates.add(candidate));
        var ldcConfig = PeerConnectionConfiguration.DEFAULT.withDisableAutoNegotiation(true);
        try (var ldc = PeerConnection.createPeer(ldcConfig, Runnable::run)) {
            var answer = new CompletableFuture<String>();
            ldc.onLocalDescription.register((peer, sdp, type) -> answer.complete(sdp));
            ldc.onLocalCandidate.register((peer, sdp, mid) -> ldcCandidates.add(new Candidate(sdp, mid)));
            ldc.onGatheringStateChange.register((peer, state) -> {
                if (state == GatheringState.RTC_GATHERING_COMPLETE) gatheringDone.complete(null);
            });
            var ldcChannel = new CompletableFuture<DataChannel>();
            ldc.onDataChannel.register((peer, channel) -> {
                channel.onMessage.register(DataChannelCallback.Message.handleBinary((source, bytes) ->
                    ldcMessage.complete(read(bytes))));
                ldcChannel.complete(channel);
            });
            var webChannel = web.createDataChannel("co-load", new RTCDataChannelInit());
            try {
                webChannel.registerObserver(new RTCDataChannelObserver() {
                    public void onBufferedAmountChange(long amount) {}
                    public void onStateChange() {}
                    public void onMessage(RTCDataChannelBuffer message) { webMessage.complete(read(message.data)); }
                });
                var offer = offer(web);
                if (!offer.sdp.contains("a=fingerprint:") || !offer.sdp.contains("m=application")) {
                    throw new IllegalStateException("WebRTC offer omitted certificate fingerprint or data channel");
                }
                setDescription(observer -> web.setLocalDescription(offer, observer));
                ldc.setRemoteDescription(offer.sdp, SessionDescriptionType.OFFER);
                ldc.setLocalDescription("answer");
                String sdp = result(answer);
                if (!sdp.contains("a=fingerprint:") || !sdp.contains("m=application")) {
                    throw new IllegalStateException("libdatachannel answer omitted certificate fingerprint or data channel");
                }
                setDescription(observer -> web.setRemoteDescription(new RTCSessionDescription(RTCSdpType.ANSWER, sdp), observer));
                System.out.println("iteration " + iteration + ": both native peers exchanged SDP with DTLS fingerprints");
                var expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
                int webCount = 0;
                int ldcCount = 0;
                while (System.nanoTime() < expiry) {
                    RTCIceCandidate w;
                    while ((w = webCandidates.poll()) != null) {
                        webCount++;
                        ldc.addRemoteCandidate(w.sdp, w.sdpMid);
                    }
                    Candidate l;
                    while ((l = ldcCandidates.poll()) != null) {
                        ldcCount++;
                        web.addIceCandidate(new RTCIceCandidate(l.mid, 0, l.sdp), new AddIceCandidateObserver() {
                            public void onSuccess() {}
                            public void onFailure(String why) { ldcMessage.completeExceptionally(new IllegalStateException(why)); }
                        });
                    }
                    if (webChannel.getState() == RTCDataChannelState.OPEN && ldcChannel.isDone()) {
                        var remote = result(ldcChannel);
                        if (remote.isOpen()) {
                            webChannel.send(new RTCDataChannelBuffer(ByteBuffer.allocateDirect(fromWeb.length).put(fromWeb).flip(), true));
                            remote.sendMessage(ByteBuffer.allocateDirect(fromLdc.length).put(fromLdc).flip());
                            if (!Arrays.equals(fromWeb, result(ldcMessage)) || !Arrays.equals(fromLdc, result(webMessage))) {
                                throw new IllegalStateException("payload mismatch");
                            }
                            System.out.println("iteration " + iteration + ": ICE/DTLS/SCTP reached OPEN, binary bytes verified both ways, candidates " + webCount + "/" + ldcCount);
                            remote.close();
                            return true;
                        }
                    }
                    Thread.sleep(10);
                }
                System.out.println("iteration " + iteration + ": ICE/DTLS/SCTP not established, candidates WebRTC/libdatachannel " + webCount + "/" + ldcCount + ", WebRTC state " + web.getConnectionState() + ", libdatachannel gathering callback " + gatheringDone.isDone());
                return false;
            } finally {
                webChannel.unregisterObserver();
                webChannel.close();
                webChannel.dispose();
            }
        } finally {
            web.close();
        }
    }

    static byte[] read(ByteBuffer source) {
        var bytes = new byte[source.remaining()];
        source.get(bytes);
        return bytes;
    }

    public static void main(String[] args) throws Exception {
        String order = args[0];
        boolean ldcFirst = order.equals("libdatachannel-first");
        if (ldcFirst) {
            LibDataChannel.initialize();
        }
        var factory = PeerConnectionFactory.builder().build();
        try {
            if (!ldcFirst) {
                LibDataChannel.initialize();
            }
            System.out.println("loaded " + order + " on " + System.getProperty("os.arch") + " " + Runtime.version());
            int passed = 0;
            for (int i = 1; i <= 2; i++) {
                if (roundTrip(factory, i)) passed++;
            }
            System.out.println("result " + order + " " + passed + "/2 complete cross-engine round trips");
            if (passed != 2) throw new IllegalStateException("Round-trip count: " + passed);
        } finally {
            factory.dispose();
        }
    }
}
