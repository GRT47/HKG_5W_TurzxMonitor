package com.hkg.huddisplay;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native WebRTC client for Carrot Vision (origin/carrot-wip POST http://<comma>:7000/stream).
 *
 * Matches latest carrot_session.py contract:
 * - Host-only ICE (empty iceServers, UNIFIED_PLAN, iceCandidatePoolSize=1, 700ms gather wait)
 * - Unreliable DataChannel named "data" carrying 12-byte big-endian CVF1 frame-sync packets
 * - Video recvonly transceiver receiving livestreamRoadEncodeData (964x604 H.264 Baseline 600kbps)
 * - Persistent device_id + per-process tab_id + per-attempt attempt_id + optional takeover
 */
public final class CarrotVisionClient {

    private static final String TAG = "HudCarrotVision";
    private static final String PREF_DEVICE_ID = "carrot_vision_device_id";
    private static final int SIGNAL_PORT = 7000;
    private static final long ICE_GATHER_TIMEOUT_MS = 700L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 12000L;
    private static final long FRAME_STALE_MS = 4500L;
    private static final long RETRY_NORMAL_MS = 2500L;
    private static final long RETRY_BUSY_MS = 5000L;
    private static final long RETRY_REFUSED_MS = 4000L;

    public enum State {
        OFF,
        DEMO,
        PAUSED,
        WAIT_IP,
        CONNECTING,
        WAITING_FRAME,
        LIVE,
        BUSY,
        ERROR
    }

    public static final class Status {
        public final boolean enabled;
        public final State state;
        public final String detail;
        public final boolean live;
        public final int width;
        public final int height;
        public final double fps;
        public final long lastSyncFrameId;
        public final long lastSyncRtpTs;

        Status(boolean enabled, State state, String detail, boolean live,
               int width, int height, double fps, long lastSyncFrameId, long lastSyncRtpTs) {
            this.enabled = enabled;
            this.state = state;
            this.detail = detail != null ? detail : "";
            this.live = live;
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.lastSyncFrameId = lastSyncFrameId;
            this.lastSyncRtpTs = lastSyncRtpTs;
        }

        public String badgeText() {
            switch (state) {
                case OFF:
                    return "";
                case DEMO:
                    return "당근비전 대기 (데모 모드)";
                case PAUSED:
                    return "";
                case WAIT_IP:
                    return "당근비전 · 콤마 IP 대기 중";
                case CONNECTING:
                    return "당근비전 연결 중...";
                case WAITING_FRAME:
                    return detail.isEmpty() ? "당근비전 영상 대기 중..." : ("당근비전 · " + detail);
                case BUSY:
                    return detail.isEmpty() ? "당근비전 · 다른 기기 사용 중 (409)" : detail;
                case ERROR:
                    return detail.isEmpty() ? "당근비전 연결 오류" : detail;
                case LIVE:
                    return String.format(Locale.US, "당근비전 %dx%d · %.0ffps", width, height, fps);
                default:
                    return "";
            }
        }
    }

    public interface StatusListener {
        void onStatusChanged(Status status);
    }

    private static volatile boolean factoryInitialized = false;
    private static final Object FACTORY_INIT_LOCK = new Object();

    private final Context appContext;
    private final CarrotVisionView videoView;
    private final StatusListener statusListener;
    private final String deviceId;
    private final String tabId;
    private final AtomicInteger attemptSeq = new AtomicInteger(0);
    private final AtomicLong sessionGen = new AtomicLong(0L);
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "Hud-CarrotVision");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean enabled = false;
    private volatile boolean takeover = false;
    private volatile boolean demoMode = false;
    private volatile boolean activityResumed = false;
    private volatile boolean standby = false;
    private volatile boolean released = false;
    private volatile String commaIp = "";

    private volatile State state = State.OFF;
    private volatile String detail = "";
    private volatile boolean videoLive = false;
    private volatile int videoW = 0;
    private volatile int videoH = 0;
    private volatile double videoFps = 0.0;
    private volatile long lastSyncFrameId = -1L;
    private volatile long lastSyncRtpTs = 0L;
    private volatile long connectStartedMs = 0L;

    // Owned exclusively by exec thread
    private EglBase eglBase;
    private PeerConnectionFactory factory;
    private PeerConnection peerConnection;
    private DataChannel dataChannel;
    private VideoTrack attachedVideoTrack;
    private String activeIp = "";
    private boolean activeTakeover = false;
    private ScheduledFuture<?> retryFuture;
    private ScheduledFuture<?> watchdogFuture;

    public CarrotVisionClient(Context context, SharedPreferences prefs,
                              CarrotVisionView videoView, StatusListener statusListener) {
        this.appContext = context.getApplicationContext();
        this.videoView = videoView;
        this.statusListener = statusListener;
        this.deviceId = loadOrCreateDeviceId(prefs);
        this.tabId = "hud-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);

        videoView.setFrameListener(new CarrotVisionView.FrameListener() {
            @Override
            public void onFirstFrame(int width, int height) {
                videoW = width;
                videoH = height;
                videoLive = true;
                updateStatus(State.LIVE, "");
            }

            @Override
            public void onFrameStats(int width, int height, double fps) {
                videoW = width;
                videoH = height;
                videoFps = fps;
                if (state == State.LIVE) {
                    emitStatus();
                }
            }
        });
    }

    private static String loadOrCreateDeviceId(SharedPreferences prefs) {
        String existing = prefs != null ? prefs.getString(PREF_DEVICE_ID, "") : "";
        if (existing != null && !existing.trim().isEmpty()) {
            return existing.trim();
        }
        String created = "hkg-hud-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        if (prefs != null) {
            prefs.edit().putString(PREF_DEVICE_ID, created).apply();
        }
        return created;
    }

    public Status getStatus() {
        boolean liveNow = videoLive && videoView.hasLiveFrame();
        return new Status(enabled, state, detail, liveNow,
                videoW, videoH, liveNow ? videoView.getMeasuredFps() : 0.0,
                lastSyncFrameId, lastSyncRtpTs);
    }

    public boolean isLive() {
        return enabled && activityResumed && !demoMode && !standby && videoLive && videoView.hasLiveFrame();
    }

    public int getVideoWidth() {
        return videoW;
    }

    public int getVideoHeight() {
        return videoH;
    }

    public long getLastSyncFrameId() {
        return lastSyncFrameId;
    }

    public void configure(boolean enabled, boolean takeover, boolean demoMode, boolean standby, String commaIp) {
        final String cleanIp = commaIp != null ? commaIp.trim() : "";
        this.enabled = enabled;
        this.takeover = takeover;
        this.demoMode = demoMode;
        this.standby = standby;
        this.commaIp = cleanIp;
        exec.execute(this::reconcileLocked);
    }

    public void setCommaIp(String commaIp) {
        final String cleanIp = commaIp != null ? commaIp.trim() : "";
        if (cleanIp.equals(this.commaIp)) return;
        this.commaIp = cleanIp;
        if (enabled) {
            exec.execute(this::reconcileLocked);
        }
    }

    public void setStandby(boolean standby) {
        if (this.standby == standby) return;
        this.standby = standby;
        if (enabled) {
            exec.execute(this::reconcileLocked);
        }
    }

    public void onResume() {
        activityResumed = true;
        exec.execute(this::reconcileLocked);
    }

    public void onPause() {
        activityResumed = false;
        exec.execute(this::reconcileLocked);
    }

    public void release() {
        released = true;
        enabled = false;
        activityResumed = false;
        exec.execute(() -> {
            closeSessionOnExec(State.OFF, "");
            videoView.releaseEgl();
            if (factory != null) {
                try { factory.dispose(); } catch (Throwable ignored) {}
                factory = null;
            }
            if (eglBase != null) {
                try { eglBase.release(); } catch (Throwable ignored) {}
                eglBase = null;
            }
        });
        exec.shutdown();
    }

    private void ensureWebRtcInitialized() {
        if (factory != null && eglBase != null) return;
        synchronized (FACTORY_INIT_LOCK) {
            if (!factoryInitialized) {
                PeerConnectionFactory.InitializationOptions initOpts =
                        PeerConnectionFactory.InitializationOptions.builder(appContext)
                                .setEnableInternalTracer(false)
                                .createInitializationOptions();
                PeerConnectionFactory.initialize(initOpts);
                factoryInitialized = true;
            }
        }
        if (eglBase == null) {
            eglBase = EglBase.create(null, EglBase.CONFIG_PLAIN);
        }
        videoView.attachEgl(eglBase.getEglBaseContext());
        if (factory == null) {
            DefaultVideoDecoderFactory decoderFactory =
                    new DefaultVideoDecoderFactory(eglBase.getEglBaseContext());
            factory = PeerConnectionFactory.builder()
                    .setVideoDecoderFactory(decoderFactory)
                    .createPeerConnectionFactory();
        }
    }

    private void reconcileLocked() {
        if (released) return;
        if (!enabled) {
            closeSessionOnExec(State.OFF, "");
            return;
        }
        if (demoMode) {
            closeSessionOnExec(State.DEMO, "");
            return;
        }
        if (!activityResumed || standby) {
            closeSessionOnExec(State.PAUSED, "");
            return;
        }
        String ip = commaIp;
        if (ip.isEmpty() || ip.startsWith("127.") || "0.0.0.0".equals(ip) || ip.endsWith(".255")) {
            closeSessionOnExec(State.WAIT_IP, "");
            return;
        }

        // Already connected/connecting to the same target with same takeover mode
        if (peerConnection != null && ip.equals(activeIp) && takeover == activeTakeover) {
            return;
        }
        // Retry is already scheduled for the same target
        if (retryFuture != null && !retryFuture.isDone() && ip.equals(activeIp) && takeover == activeTakeover) {
            return;
        }
        startSessionOnExec(ip, takeover);
    }

    private void cancelTimers() {
        if (retryFuture != null) {
            retryFuture.cancel(false);
            retryFuture = null;
        }
        if (watchdogFuture != null) {
            watchdogFuture.cancel(false);
            watchdogFuture = null;
        }
    }

    private void closeSessionOnExec(State nextState, String nextDetail) {
        sessionGen.incrementAndGet();
        cancelTimers();
        if (attachedVideoTrack != null) {
            try { attachedVideoTrack.removeSink(videoView); } catch (Throwable ignored) {}
            attachedVideoTrack = null;
        }
        if (dataChannel != null) {
            try { dataChannel.unregisterObserver(); } catch (Throwable ignored) {}
            try { dataChannel.close(); } catch (Throwable ignored) {}
            try { dataChannel.dispose(); } catch (Throwable ignored) {}
            dataChannel = null;
        }
        if (peerConnection != null) {
            try { peerConnection.close(); } catch (Throwable ignored) {}
            try { peerConnection.dispose(); } catch (Throwable ignored) {}
            peerConnection = null;
        }
        activeIp = "";
        videoLive = false;
        videoW = 0;
        videoH = 0;
        videoFps = 0.0;
        lastSyncFrameId = -1L;
        lastSyncRtpTs = 0L;
        videoView.clearVideo();
        updateStatus(nextState, nextDetail);
    }

    private void scheduleRetry(final long gen, final long delayMs, final State nextState, final String msg) {
        if (released || gen != sessionGen.get()) return;
        final String retryIp = activeIp;
        final boolean retryTakeover = activeTakeover;
        closeSessionOnExec(nextState, msg);
        if (!enabled || demoMode || !activityResumed || standby || released) return;
        activeIp = retryIp;
        activeTakeover = retryTakeover;
        final long retryGen = sessionGen.get();
        retryFuture = exec.schedule(() -> {
            if (retryGen != sessionGen.get() || released) return;
            retryFuture = null;
            reconcileLocked();
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void startSessionOnExec(final String ip, final boolean wantTakeover) {
        closeSessionOnExec(State.CONNECTING, "");
        activeIp = ip;
        activeTakeover = wantTakeover;
        final long gen = sessionGen.incrementAndGet();
        connectStartedMs = SystemClock.uptimeMillis();

        try {
            ensureWebRtcInitialized();
        } catch (Throwable t) {
            Log.e(TAG, "WebRTC init failed", t);
            scheduleRetry(gen, 5000L, State.ERROR, "WebRTC 초기화 실패");
            return;
        }

        final String attemptId = "attempt-" + attemptSeq.incrementAndGet() + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6);

        PeerConnection.RTCConfiguration rtcConfig =
                new PeerConnection.RTCConfiguration(Collections.emptyList());
        rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        rtcConfig.iceCandidatePoolSize = 1;

        final CountDownLatch iceDone = new CountDownLatch(1);
        final PeerConnection pc = factory.createPeerConnection(rtcConfig, new PeerConnection.Observer() {
            @Override
            public void onSignalingChange(PeerConnection.SignalingState s) {}

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
                if (gen != sessionGen.get()) return;
                Log.i(TAG, "ICE state=" + s);
                if (s == PeerConnection.IceConnectionState.FAILED
                        || s == PeerConnection.IceConnectionState.CLOSED) {
                    exec.execute(() -> scheduleRetry(gen, RETRY_NORMAL_MS, State.ERROR, "연결 끊김 (" + s + ")"));
                }
            }

            @Override
            public void onConnectionChange(PeerConnection.PeerConnectionState s) {
                if (gen != sessionGen.get()) return;
                Log.i(TAG, "PC state=" + s);
                if (s == PeerConnection.PeerConnectionState.FAILED
                        || s == PeerConnection.PeerConnectionState.CLOSED) {
                    exec.execute(() -> scheduleRetry(gen, RETRY_NORMAL_MS, State.ERROR, "세션 종료 (" + s + ")"));
                }
            }

            @Override
            public void onIceConnectionReceivingChange(boolean b) {}

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) {
                    iceDone.countDown();
                }
            }

            @Override
            public void onIceCandidate(IceCandidate c) {}

            @Override
            public void onIceCandidatesRemoved(IceCandidate[] cs) {}

            @Override
            public void onAddStream(MediaStream ms) {}

            @Override
            public void onRemoveStream(MediaStream ms) {}

            @Override
            public void onDataChannel(DataChannel dc) {}

            @Override
            public void onRenegotiationNeeded() {}

            @Override
            public void onTrack(RtpTransceiver transceiver) {
                if (gen != sessionGen.get() || transceiver == null) return;
                RtpReceiver receiver = transceiver.getReceiver();
                if (receiver != null) {
                    handleRemoteTrack(gen, receiver.track());
                }
            }

            @Override
            public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {
                if (gen != sessionGen.get() || receiver == null) return;
                handleRemoteTrack(gen, receiver.track());
            }
        });

        if (pc == null) {
            scheduleRetry(gen, RETRY_NORMAL_MS, State.ERROR, "PeerConnection 생성 실패");
            return;
        }
        this.peerConnection = pc;

        // DataChannel "data" receives 12-byte big-endian CVF1 frame-sync packets
        DataChannel.Init dcInit = new DataChannel.Init();
        dcInit.ordered = false;
        dcInit.maxRetransmits = 0;
        final DataChannel dc = pc.createDataChannel("data", dcInit);
        this.dataChannel = dc;
        if (dc != null) {
            dc.registerObserver(new DataChannel.Observer() {
                @Override
                public void onBufferedAmountChange(long l) {}

                @Override
                public void onStateChange() {}

                @Override
                public void onMessage(DataChannel.Buffer buffer) {
                    if (gen != sessionGen.get() || buffer == null || !buffer.binary || buffer.data == null) {
                        return;
                    }
                    ByteBuffer bb = buffer.data;
                    if (bb.remaining() != 12) return;
                    int pos = bb.position();
                    if (bb.get(pos) == 'C' && bb.get(pos + 1) == 'V'
                            && bb.get(pos + 2) == 'F' && bb.get(pos + 3) == '1') {
                        long frameId = ((bb.get(pos + 4) & 0xFFL) << 24)
                                | ((bb.get(pos + 5) & 0xFFL) << 16)
                                | ((bb.get(pos + 6) & 0xFFL) << 8)
                                | (bb.get(pos + 7) & 0xFFL);
                        long rtpTs = ((bb.get(pos + 8) & 0xFFL) << 24)
                                | ((bb.get(pos + 9) & 0xFFL) << 16)
                                | ((bb.get(pos + 10) & 0xFFL) << 8)
                                | (bb.get(pos + 11) & 0xFFL);
                        lastSyncFrameId = frameId;
                        lastSyncRtpTs = rtpTs;
                    }
                }
            });
        }

        pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY));

        try {
            SessionDescription offer = createOfferSync(pc);
            if (gen != sessionGen.get()) return;
            setLocalDescriptionSync(pc, offer);
            if (gen != sessionGen.get()) return;
            iceDone.await(ICE_GATHER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (gen != sessionGen.get()) return;
            SessionDescription local = pc.getLocalDescription();
            if (local == null || local.description == null || local.description.isEmpty()) {
                throw new RuntimeException("empty local SDP");
            }

            JSONObject req = new JSONObject();
            req.put("sdp", local.description);
            JSONArray cams = new JSONArray();
            cams.put("road");
            req.put("cameras", cams);
            req.put("bridge_services_in", new JSONArray());
            req.put("bridge_services_out", new JSONArray());
            req.put("client_id", deviceId);
            req.put("device_id", deviceId);
            req.put("tab_id", tabId);
            req.put("attempt_id", attemptId);
            req.put("takeover", wantTakeover);
            req.put("carrot_state", true);

            String url = "http://" + ip + ":" + SIGNAL_PORT + "/stream";
            HttpResult resp = postJson(url, req.toString(), 3000, 5500);
            if (gen != sessionGen.get()) return;

            if (resp.code == 409) {
                String errCode = "";
                try {
                    errCode = new JSONObject(resp.body).optString("code", "");
                } catch (Throwable ignored) {}
                String msg = "cluster_hud_active".equals(errCode)
                        ? "외부 HUD 활성으로 차단됨 (409)"
                        : "다른 기기 시청 중 (409)";
                Log.w(TAG, "Carrot Vision 409: " + errCode + " body=" + resp.body);
                scheduleRetry(gen, RETRY_BUSY_MS, State.BUSY, msg);
                return;
            }
            if (resp.code < 200 || resp.code >= 300) {
                Log.w(TAG, "Carrot Vision HTTP " + resp.code + " body=" + resp.body);
                scheduleRetry(gen, RETRY_NORMAL_MS, State.ERROR, "응답 오류 (HTTP " + resp.code + ")");
                return;
            }

            JSONObject ans = new JSONObject(resp.body);
            String answerSdp = ans.getString("sdp");
            setRemoteDescriptionSync(pc, new SessionDescription(SessionDescription.Type.ANSWER, answerSdp));
            if (gen != sessionGen.get()) return;

            updateStatus(State.WAITING_FRAME, "첫 프레임 대기 중...");
            startWatchdog(gen);
        } catch (ConnectException ce) {
            Log.w(TAG, "Carrot Vision connect refused: " + ce.getMessage());
            scheduleRetry(gen, RETRY_REFUSED_MS, State.ERROR, "콤마 미응답 (CarrotVisionEnabled 확인)");
        } catch (Throwable t) {
            Log.w(TAG, "Carrot Vision connect error: " + t.getMessage());
            scheduleRetry(gen, RETRY_NORMAL_MS, State.ERROR, "연결 실패: " + shortMsg(t));
        }
    }

    private void handleRemoteTrack(final long gen, final MediaStreamTrack track) {
        if (!(track instanceof VideoTrack)) return;
        final VideoTrack vt = (VideoTrack) track;
        exec.execute(() -> {
            if (gen != sessionGen.get()) return;
            if (attachedVideoTrack == vt) return;
            if (attachedVideoTrack != null) {
                try { attachedVideoTrack.removeSink(videoView); } catch (Throwable ignored) {}
            }
            attachedVideoTrack = vt;
            vt.addSink(videoView);
            Log.i(TAG, "Attached Carrot Vision video track");
            if (!videoLive) {
                updateStatus(State.WAITING_FRAME, "디코딩 대기 중...");
            }
        });
    }

    private void startWatchdog(final long gen) {
        if (watchdogFuture != null) {
            watchdogFuture.cancel(false);
        }
        watchdogFuture = exec.scheduleAtFixedRate(() -> {
            if (gen != sessionGen.get() || released) return;
            long now = SystemClock.uptimeMillis();
            if (videoLive) {
                long last = videoView.getLastFrameUptimeMs();
                if (last > 0L && (now - last) > FRAME_STALE_MS) {
                    Log.w(TAG, "Carrot Vision video stalled; reconnecting");
                    scheduleRetry(gen, 1200L, State.WAITING_FRAME, "영상 지연 · 재연결 중");
                }
            } else if ((now - connectStartedMs) > FIRST_FRAME_TIMEOUT_MS) {
                Log.w(TAG, "Carrot Vision first-frame timeout; reconnecting");
                scheduleRetry(gen, 1500L, State.WAITING_FRAME, "첫 프레임 지연 · 재시도");
            }
        }, 1500L, 1500L, TimeUnit.MILLISECONDS);
    }

    private void updateStatus(State nextState, String nextDetail) {
        this.state = nextState;
        this.detail = nextDetail != null ? nextDetail : "";
        emitStatus();
    }

    private void emitStatus() {
        StatusListener l = this.statusListener;
        if (l != null) {
            l.onStatusChanged(getStatus());
        }
    }

    private static SessionDescription createOfferSync(PeerConnection pc) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final SessionDescription[] box = new SessionDescription[1];
        final String[] err = new String[1];
        pc.createOffer(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription sdp) { box[0] = sdp; latch.countDown(); }
            @Override public void onSetSuccess() {}
            @Override public void onCreateFailure(String s) { err[0] = s; latch.countDown(); }
            @Override public void onSetFailure(String s) {}
        }, new MediaConstraints());
        if (!latch.await(5L, TimeUnit.SECONDS)) throw new RuntimeException("createOffer timeout");
        if (err[0] != null) throw new RuntimeException("createOffer failed: " + err[0]);
        return box[0];
    }

    private static void setLocalDescriptionSync(PeerConnection pc, SessionDescription sdp) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] err = new String[1];
        pc.setLocalDescription(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription d) {}
            @Override public void onSetSuccess() { latch.countDown(); }
            @Override public void onCreateFailure(String s) {}
            @Override public void onSetFailure(String s) { err[0] = s; latch.countDown(); }
        }, sdp);
        if (!latch.await(5L, TimeUnit.SECONDS)) throw new RuntimeException("setLocalDescription timeout");
        if (err[0] != null) throw new RuntimeException("setLocalDescription failed: " + err[0]);
    }

    private static void setRemoteDescriptionSync(PeerConnection pc, SessionDescription sdp) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] err = new String[1];
        pc.setRemoteDescription(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription d) {}
            @Override public void onSetSuccess() { latch.countDown(); }
            @Override public void onCreateFailure(String s) {}
            @Override public void onSetFailure(String s) { err[0] = s; latch.countDown(); }
        }, sdp);
        if (!latch.await(5L, TimeUnit.SECONDS)) throw new RuntimeException("setRemoteDescription timeout");
        if (err[0] != null) throw new RuntimeException("setRemoteDescription failed: " + err[0]);
    }

    private static final class HttpResult {
        final int code;
        final String body;
        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpResult postJson(String urlStr, String jsonBody,
                                       int connectTimeoutMs, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (is != null) {
                try (ByteArrayOutputStream baos = new ByteArrayOutputStream(1024)) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                    body = new String(baos.toByteArray(), StandardCharsets.UTF_8);
                }
            }
            return new HttpResult(code, body);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) return t.getClass().getSimpleName();
        return m.length() > 40 ? m.substring(0, 40) : m;
    }
}
