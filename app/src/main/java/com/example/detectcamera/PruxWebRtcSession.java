package com.example.detectcamera;

import android.content.Context;
import android.util.Log;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

import org.webrtc.AudioSource;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Una sesión WebRTC de pantalla sobre la captura MediaProjection existente.
 * La señalización se realiza por HTTP autenticado; no abre puertos adicionales.
 */
public final class PruxWebRtcSession {
    private static final String TAG = "PruxWebRtcSession";
    private static final long SDP_TIMEOUT_SECONDS = 12L;
    private static final String VIDEO_TRACK_ID = "prux-screen-video";
    private static final String STREAM_ID = "prux-screen";
    private static final Object FACTORY_INIT_LOCK = new Object();
    private static volatile boolean factoryInitialized;

    private final Context context;
    private final ScreenCaptureController captureController;
    private PeerConnectionFactory factory;
    private PeerConnection peerConnection;
    private PruxWebRtcCapturer capturer;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private boolean closed;

    public PruxWebRtcSession(Context context, ScreenCaptureController controller) {
        this.context = context.getApplicationContext();
        this.captureController = controller;
    }

    public synchronized String answerOffer(String offerSdp) throws Exception {
        if (closed) throw new IllegalStateException("Sesión WebRTC cerrada");
        if (offerSdp == null || offerSdp.trim().isEmpty()) {
            throw new IllegalArgumentException("Oferta SDP vacía");
        }
        if (peerConnection != null) closePeerOnly();
        initializeFactory();
        createPeer();
        setRemoteDescription(offerSdp);
        createLocalAnswer();
        return peerConnection.getLocalDescription().description;
    }

    private void initializeFactory() {
        if (factory != null) return;
        if (!factoryInitialized) {
            synchronized (FACTORY_INIT_LOCK) {
                if (!factoryInitialized) {
                    PeerConnectionFactory.InitializationOptions options =
                            PeerConnectionFactory.InitializationOptions.builder(context)
                                    .setEnableInternalTracer(false)
                                    .createInitializationOptions();
                    PeerConnectionFactory.initialize(options);
                    factoryInitialized = true;
                }
            }
        }
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory();
        if (factory == null) throw new IllegalStateException("No se pudo inicializar PeerConnectionFactory");
    }

    private void createPeer() {
        List<PeerConnection.IceServer> iceServers = new ArrayList<>();
        iceServers.add(PeerConnection.IceServer
                .builder("stun:stun.l.google.com:19302").createIceServer());

        // TURN es opcional y configurable sin recompilar. Introducir URLs separadas
        // por coma en las preferencias "prux_webrtc".
        SharedPreferences prefs = context.getSharedPreferences("prux_webrtc", Context.MODE_PRIVATE);
        String turnUrls = prefs.getString("turn_urls", "");
        String turnUser = prefs.getString("turn_username", "");
        String turnCredential = prefs.getString("turn_credential", "");
        if (turnUrls != null && !turnUrls.trim().isEmpty()
                && turnUser != null && !turnUser.trim().isEmpty()
                && turnCredential != null && !turnCredential.trim().isEmpty()) {
            for (String rawUrl : turnUrls.split(",")) {
                String url = rawUrl.trim();
                if (url.isEmpty()) continue;
                iceServers.add(PeerConnection.IceServer.builder(url)
                        .setUsername(turnUser.trim())
                        .setPassword(turnCredential)
                        .createIceServer());
            }
        }

        PeerConnection.RTCConfiguration config =
                new PeerConnection.RTCConfiguration(iceServers);
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        config.continualGatheringPolicy =
                PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;

        peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                Log.i(TAG, "ICE state: " + state);
            }
            @Override public void onStandardizedIceConnectionChange(
                    PeerConnection.IceConnectionState state) {}
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
                Log.i(TAG, "Peer state: " + state);
            }
            @Override public void onIceConnectionReceivingChange(boolean receiving) {}
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    CountDownLatch latch = gatheringLatch;
                    if (latch != null) latch.countDown();
                }
            }
            @Override public void onIceCandidate(org.webrtc.IceCandidate candidate) {}
            @Override public void onIceCandidatesRemoved(org.webrtc.IceCandidate[] candidates) {}
            @Override public void onAddStream(org.webrtc.MediaStream stream) {}
            @Override public void onRemoveStream(org.webrtc.MediaStream stream) {}
            @Override public void onDataChannel(org.webrtc.DataChannel channel) {}
            @Override public void onRenegotiationNeeded() {}
            @Override public void onAddTrack(org.webrtc.RtpReceiver receiver,
                                             org.webrtc.MediaStream[] streams) {}
            @Override public void onTrack(RtpTransceiver transceiver) {}
        });
        if (peerConnection == null) throw new IllegalStateException("No se pudo crear PeerConnection");

        capturer = new PruxWebRtcCapturer();
        videoSource = factory.createVideoSource(true);
        capturer.initialize(null, context, videoSource.getCapturerObserver());
        capturer.startCapture(1280, 720, 15);
        videoTrack = factory.createVideoTrack(VIDEO_TRACK_ID, videoSource);
        videoTrack.setEnabled(true);
        peerConnection.addTrack(videoTrack, Collections.singletonList(STREAM_ID));
        captureController.setWebRtcCapturer(capturer);
    }

    private volatile CountDownLatch gatheringLatch;

    private void setRemoteDescription(String sdp) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        peerConnection.setRemoteDescription(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription description) {}
            @Override public void onSetSuccess() { latch.countDown(); }
            @Override public void onCreateFailure(String message) {
                error.set(message); latch.countDown();
            }
            @Override public void onSetFailure(String message) {
                error.set(message); latch.countDown();
            }
        }, new SessionDescription(SessionDescription.Type.OFFER, sdp));
        await(latch, error, "setRemoteDescription");
    }

    private void createLocalAnswer() throws Exception {
        CountDownLatch created = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        peerConnection.createAnswer(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription answer) {
                peerConnection.setLocalDescription(new SdpObserver() {
                    @Override public void onCreateSuccess(SessionDescription description) {}
                    @Override public void onSetSuccess() { created.countDown(); }
                    @Override public void onCreateFailure(String message) {
                        error.set(message); created.countDown();
                    }
                    @Override public void onSetFailure(String message) {
                        error.set(message); created.countDown();
                    }
                }, answer);
            }
            @Override public void onSetSuccess() {}
            @Override public void onCreateFailure(String message) {
                error.set(message); created.countDown();
            }
            @Override public void onSetFailure(String message) {
                error.set(message); created.countDown();
            }
        }, new MediaConstraints());
        await(created, error, "createAnswer/setLocalDescription");

        CountDownLatch gathered = new CountDownLatch(1);
        gatheringLatch = gathered;
        if (peerConnection.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
            gathered.countDown();
        }
        await(gathered, error, "ICE gathering");
        gatheringLatch = null;
    }

    private static void await(CountDownLatch latch, AtomicReference<String> error,
                              String operation) throws Exception {
        if (!latch.await(SDP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new java.util.concurrent.TimeoutException("Timeout en " + operation);
        }
        if (error.get() != null) throw new IllegalStateException(operation + ": " + error.get());
    }

    public synchronized void close() {
        if (closed) return;
        closed = true;
        closePeerOnly();
        if (factory != null) {
            try { factory.dispose(); } catch (Throwable ignored) {}
            factory = null;
        }
    }

    private void closePeerOnly() {
        if (captureController != null) captureController.setWebRtcCapturer(null);
        if (capturer != null) {
            try { capturer.stopCapture(); } catch (Throwable ignored) {}
            try { capturer.dispose(); } catch (Throwable ignored) {}
            capturer = null;
        }
        if (videoTrack != null) {
            try { videoTrack.dispose(); } catch (Throwable ignored) {}
            videoTrack = null;
        }
        if (videoSource != null) {
            try { videoSource.dispose(); } catch (Throwable ignored) {}
            videoSource = null;
        }
        if (peerConnection != null) {
            try { peerConnection.close(); } catch (Throwable ignored) {}
            try { peerConnection.dispose(); } catch (Throwable ignored) {}
            peerConnection = null;
        }
    }
}
