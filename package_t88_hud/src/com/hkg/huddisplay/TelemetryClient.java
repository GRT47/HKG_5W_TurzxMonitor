package com.hkg.huddisplay;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;

/**
 * Connects in parallel to:
 * 1) Headunit UDP beacon (:8767) for zero-config IP discovery
 * 2) Headunit HTTP telemetry (:8766 /status.json + /albumart.jpg)
 * 3) Comma 3X compact_state WebSocket (ws://<comma>:7000/ws/compact_state) for 20-33 Hz zero-latency driving viz
 */
public final class TelemetryClient {

    public static final int HUB_DISCOVERY_PORT = 8767;
    public static final int HUB_HTTP_PORT = 8766;
    public static final int CARROT_WS_PORT = 7000;

    private static final int RADAR_LEAD_LISTS = 6;
    private static final int RADAR_LEAD_SIZE = 63;
    private static final int TRAFFIC_STRIDE = 4;

    private final Context context;
    private final Object stateLock = new Object();
    private final HudState state = new HudState();
    private final ModelRoadGeometry.ParsedModel parsedModelScratch = new ModelRoadGeometry.ParsedModel();
    private static final int MODEL_RING_SIZE = 16;
    private final ModelFrameEntry[] modelRing = new ModelFrameEntry[MODEL_RING_SIZE];
    private int modelRingCursor = 0;

    public static final class ModelFrameEntry {
        public long frameId = -1L;
        public boolean pathValid = false;
        public final float[] pathY = new float[ModelRoadGeometry.NUM_STATIONS];
        public final float[] pathZ = new float[ModelRoadGeometry.NUM_STATIONS];
        public final float[][] laneY = new float[ModelRoadGeometry.NUM_LANES][ModelRoadGeometry.NUM_STATIONS];
        public final float[][] laneZ = new float[ModelRoadGeometry.NUM_LANES][ModelRoadGeometry.NUM_STATIONS];
        public final boolean[] laneValid = new boolean[ModelRoadGeometry.NUM_LANES];
        public final float[] laneProb = new float[ModelRoadGeometry.NUM_LANES];
        public final float[][] edgeY = new float[ModelRoadGeometry.NUM_EDGES][ModelRoadGeometry.NUM_STATIONS];
        public final float[][] edgeZ = new float[ModelRoadGeometry.NUM_EDGES][ModelRoadGeometry.NUM_STATIONS];
        public final boolean[] edgeValid = new boolean[ModelRoadGeometry.NUM_EDGES];
        public final float[] edgeStd = new float[ModelRoadGeometry.NUM_EDGES];
    }

    /** Copies the modelV2 frame closest to syncFrameId (within <=4 frames) into dst; returns matched frameId or -1. */
    public long copySyncedModel(long syncFrameId, ModelFrameEntry dst) {
        if (dst == null || syncFrameId <= 0L) return -1L;
        synchronized (stateLock) {
            ModelFrameEntry best = null;
            long bestDiff = 5L;
            for (int i = 0; i < MODEL_RING_SIZE; i++) {
                ModelFrameEntry e = modelRing[i];
                if (e == null || e.frameId <= 0L) continue;
                long d = Math.abs(e.frameId - syncFrameId);
                if (d < bestDiff) {
                    bestDiff = d;
                    best = e;
                    if (d == 0L) break;
                }
            }
            if (best == null) return -1L;
            dst.frameId = best.frameId;
            dst.pathValid = best.pathValid;
            System.arraycopy(best.pathY, 0, dst.pathY, 0, ModelRoadGeometry.NUM_STATIONS);
            System.arraycopy(best.pathZ, 0, dst.pathZ, 0, ModelRoadGeometry.NUM_STATIONS);
            for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                dst.laneValid[li] = best.laneValid[li];
                dst.laneProb[li] = best.laneProb[li];
                System.arraycopy(best.laneY[li], 0, dst.laneY[li], 0, ModelRoadGeometry.NUM_STATIONS);
                System.arraycopy(best.laneZ[li], 0, dst.laneZ[li], 0, ModelRoadGeometry.NUM_STATIONS);
            }
            for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                dst.edgeValid[ei] = best.edgeValid[ei];
                dst.edgeStd[ei] = best.edgeStd[ei];
                System.arraycopy(best.edgeY[ei], 0, dst.edgeY[ei], 0, ModelRoadGeometry.NUM_STATIONS);
                System.arraycopy(best.edgeZ[ei], 0, dst.edgeZ[ei], 0, ModelRoadGeometry.NUM_STATIONS);
            }
            return best.frameId;
        }
    }

    private volatile boolean running = false;
    private volatile boolean demoMode = false;
    private volatile boolean commaDirectEnabled = true;
    private volatile String configuredHubIp = "";
    private volatile String configuredCommaIp = "";
    private volatile String discoveredHubIp = "";
    private volatile String discoveredCommaIp = "";

    private String loadedArtKey = "";
    private int loadedArtBytesHash = 0;
    private String failedArtKey = "";
    private long nextArtRetryMs = 0L;
    private long staleReprobeAtMs = 0L;
    private Thread tBeacon, tHttp, tWs;
    private WifiManager.MulticastLock multicastLock;

    public TelemetryClient(Context ctx) {
        this.context = ctx.getApplicationContext();
    }

    public void configure(String hubIp, String commaIp, boolean commaDirect, boolean demo) {
        this.configuredHubIp = hubIp != null ? hubIp.trim() : "";
        this.configuredCommaIp = commaIp != null ? commaIp.trim() : "";
        this.commaDirectEnabled = commaDirect;
        this.demoMode = demo;
        synchronized (stateLock) {
            state.hubIp = activeHubIp();
            if (!configuredCommaIp.isEmpty()) state.commaIp = configuredCommaIp;
        }
    }

    public HudState snapshot() {
        long now = System.currentTimeMillis();
        synchronized (stateLock) {
            if (state.hubConnected && (now - state.hubLastRxMs) > 3500L) {
                state.hubConnected = false;
                state.hubHz = 0.0;
            }
            if (state.commaDirectConnected && (now - state.commaDirectLastRxMs) > 2500L) {
                state.commaDirectConnected = false;
                state.commaHz = 0.0;
            }
            if (state.commaConnected && !state.commaDirectConnected && (now - state.commaLastRxMs) > 3500L) {
                state.commaConnected = false;
            }
            if (!state.hubConnected || (now - state.audioFftMs) > 1500L) {
                state.audioFftLive = false;
            }
            if (!state.commaDirectConnected && !state.commaConnected) {
                state.leftBlinker = false;
                state.rightBlinker = false;
                state.leftBlindspot = false;
                state.rightBlindspot = false;
                state.trafficState = HudState.TL_OFF;
                state.carrotManTrafficState = HudState.TL_OFF;
                state.longXState = -1;
                state.trafficStopDistM = 0f;
                state.trafficLightMs = 0L;
                state.leadOneStatus = false;
                state.leadOneRadar = false;
                state.leadOneRadarTrackId = -1;
                state.leadTwoStatus = false;
                state.leadTwoRadar = false;
                state.leadTwoRadarTrackId = -1;
            }
            return state.copy();
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("HkgHudBeacon");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable ignored) {
        }

        tBeacon = new Thread(this::runDiscoveryLoop, "Hud-UdpBeacon");
        tBeacon.setDaemon(true);
        tBeacon.start();

        tHttp = new Thread(this::runHeadunitHttpLoop, "Hud-HttpPoll");
        tHttp.setDaemon(true);
        tHttp.start();

        tWs = new Thread(this::runCommaWsLoop, "Hud-CommaWs");
        tWs.setDaemon(true);
        tWs.start();
    }

    public synchronized void stop() {
        running = false;
        if (tBeacon != null) tBeacon.interrupt();
        if (tHttp != null) tHttp.interrupt();
        if (tWs != null) tWs.interrupt();
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Throwable ignored) {
        }
    }

    private String activeHubIp() {
        if (!configuredHubIp.isEmpty()) return configuredHubIp;
        return discoveredHubIp;
    }

    private String activeCommaIp() {
        if (!configuredCommaIp.isEmpty()) return configuredCommaIp;
        synchronized (stateLock) {
            if (isValidIp(state.commaIp)) return state.commaIp;
        }
        return discoveredCommaIp;
    }

    public String getActiveCommaIp() {
        String ip = activeCommaIp();
        return isValidIp(ip) ? ip.trim() : "";
    }

    private static boolean isValidIp(String ip) {
        if (ip == null) return false;
        String s = ip.trim();
        return !s.isEmpty() && !s.startsWith("127.") && !"0.0.0.0".equals(s) && !s.endsWith(".255");
    }

    private void runDiscoveryLoop() {
        byte[] probeBytes = "DISCOVER_HKG_HUD".getBytes(StandardCharsets.UTF_8);
        byte[] rxBuf = new byte[1024];
        while (running) {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.setBroadcast(true);
                sock.bind(new InetSocketAddress(HUB_DISCOVERY_PORT));
                sock.setSoTimeout(1500);
                long lastProbeMs = 0L;
                while (running) {
                    long now = System.currentTimeMillis();
                    boolean needProbe = !state.hubConnected && (now - lastProbeMs >= 2500L);
                    if (needProbe && !demoMode) {
                        lastProbeMs = now;
                        try {
                            sock.send(new DatagramPacket(probeBytes, probeBytes.length,
                                    InetAddress.getByName("255.255.255.255"), HUB_DISCOVERY_PORT));
                        } catch (Throwable ignored) {}
                        try {
                            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
                            while (nifs != null && nifs.hasMoreElements()) {
                                NetworkInterface nif = nifs.nextElement();
                                if (!nif.isUp() || nif.isLoopback()) continue;
                                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                                    InetAddress bc = ia.getBroadcast();
                                    if (bc instanceof Inet4Address) {
                                        try {
                                            sock.send(new DatagramPacket(probeBytes, probeBytes.length, bc, HUB_DISCOVERY_PORT));
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    try {
                        DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
                        sock.receive(pkt);
                        int off = pkt.getOffset(), pLen = pkt.getLength();
                        if (pLen >= 24 && rxBuf[off] == 'H' && rxBuf[off + 1] == 'K'
                                && rxBuf[off + 2] == 'E' && rxBuf[off + 3] == 'Q') {
                            int flags = rxBuf[off + 4] & 0xFF;
                            int cnt = Math.min(HudState.EQ_BANDS, rxBuf[off + 5] & 0xFF);
                            long nowEq = System.currentTimeMillis();
                            synchronized (stateLock) {
                                for (int i = 0; i < cnt; i++) {
                                    state.audioFft[i] = (rxBuf[off + 8 + i] & 0xFF) / 255f;
                                }
                                state.audioFftLive = (flags & 1) != 0;
                                state.audioFftMs = nowEq;
                            }
                            continue;
                        }
                        String txt = new String(pkt.getData(), off, pLen, StandardCharsets.UTF_8).trim();
                        if (txt.contains("hkg_turzx_hub")) {
                            JSONObject j = new JSONObject(txt);
                            String sender = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "";
                            if (isValidIp(sender)) {
                                discoveredHubIp = sender;
                            }
                            String cip = j.optString("carrotIp", "");
                            if (isValidIp(cip)) {
                                discoveredCommaIp = cip.trim();
                            }
                            synchronized (stateLock) {
                                if (configuredHubIp.isEmpty() && isValidIp(sender)) {
                                    state.hubIp = sender;
                                }
                                if (configuredCommaIp.isEmpty() && isValidIp(cip)) {
                                    state.commaIp = cip.trim();
                                }
                                state.screenOff = j.optBoolean("screenOff", state.screenOff);
                            }
                        }
                    } catch (SocketTimeoutException ignored) {
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
            }
            sleepQuiet(2000L);
        }
    }

    private static String buildArtFetchKey(HudState s) {
        if (s.albumArtSeq > 0) {
            return "seq:" + s.albumArtSeq;
        }
        String tk = s.trackKey != null ? s.trackKey : "";
        String src = s.albumArtSource != null ? s.albumArtSource : "";
        String title = s.mediaTitle != null ? s.mediaTitle : "";
        String artist = s.mediaArtist != null ? s.mediaArtist : "";
        return "legacy:" + tk + "|" + src + "|" + title + "|" + artist;
    }

    private void runHeadunitHttpLoop() {
        long rateWinStart = System.currentTimeMillis();
        int rateCount = 0;
        while (running) {
            if (demoMode) {
                sleepQuiet(250L);
                continue;
            }
            String ip = activeHubIp();
            if (ip == null || ip.isEmpty()) {
                sleepQuiet(400L);
                continue;
            }
            long t0 = System.currentTimeMillis();
            try {
                String json = httpGetText("http://" + ip + ":" + HUB_HTTP_PORT + "/status.json", 1200);
                if (json != null && json.contains("\"ok\":true")) {
                    long now = System.currentTimeMillis();
                    String wantArtKey = null;
                    int wantSeq = 0;
                    synchronized (stateLock) {
                        state.hubIp = ip;
                        state.mergeHeadunitJson(json, now);
                        if (!state.hasAlbumArt) {
                            loadedArtKey = "";
                            failedArtKey = "";
                            nextArtRetryMs = 0L;
                            staleReprobeAtMs = 0L;
                        } else {
                            String curArtKey = buildArtFetchKey(state);
                            boolean needFetch = (!curArtKey.equals(loadedArtKey) || state.albumArt == null)
                                    && (!curArtKey.equals(failedArtKey) || now >= nextArtRetryMs);
                            boolean needReprobe = state.albumArtSeq <= 0
                                    && staleReprobeAtMs > 0L && now >= staleReprobeAtMs;
                            if (needFetch || needReprobe) {
                                wantArtKey = curArtKey;
                                wantSeq = state.albumArtSeq;
                            }
                        }
                    }
                    rateCount++;
                    long dtW = now - rateWinStart;
                    if (dtW >= 2000L) {
                        double hz = (rateCount * 1000.0) / dtW;
                        rateCount = 0;
                        rateWinStart = now;
                        synchronized (stateLock) {
                            state.hubHz = hz;
                        }
                    }
                    if (wantArtKey != null) {
                        String artUrl = "http://" + ip + ":" + HUB_HTTP_PORT + "/albumart.jpg?k="
                                + (wantArtKey.hashCode() & 0x7FFFFFFF) + "&t=" + now;
                        byte[] img = null;
                        try {
                            img = httpGetBytes(artUrl, 2000);
                        } catch (Throwable ignored) {
                        }
                        Bitmap bmp = (img != null && img.length > 64)
                                ? BitmapFactory.decodeByteArray(img, 0, img.length) : null;
                        if (bmp != null) {
                            int imgHash = java.util.Arrays.hashCode(img);
                            synchronized (stateLock) {
                                if (state.hasAlbumArt && wantArtKey.equals(buildArtFetchKey(state))) {
                                    boolean keyChanged = !wantArtKey.equals(loadedArtKey);
                                    state.albumArt = bmp;
                                    if (wantSeq <= 0 && keyChanged && loadedArtBytesHash != 0
                                            && imgHash == loadedArtBytesHash) {
                                        staleReprobeAtMs = System.currentTimeMillis() + 2200L;
                                    } else {
                                        staleReprobeAtMs = 0L;
                                    }
                                    loadedArtKey = wantArtKey;
                                    loadedArtBytesHash = imgHash;
                                    failedArtKey = "";
                                    nextArtRetryMs = 0L;
                                }
                            }
                        } else {
                            synchronized (stateLock) {
                                failedArtKey = wantArtKey;
                                nextArtRetryMs = System.currentTimeMillis() + 1500L;
                                staleReprobeAtMs = 0L;
                            }
                        }
                    }
                    long elapsed = System.currentTimeMillis() - t0;
                    sleepQuiet(Math.max(15L, 95L - elapsed));
                    continue;
                }
            } catch (Throwable ignored) {
            }
            sleepQuiet(600L);
        }
    }

    private void runCommaWsLoop() {
        long rateWinStart = System.currentTimeMillis();
        int rateCount = 0;
        while (running) {
            if (demoMode || !commaDirectEnabled) {
                sleepQuiet(350L);
                continue;
            }
            String ip = activeCommaIp();
            if (!isValidIp(ip)) {
                sleepQuiet(1000L);
                continue;
            }
            Socket wsSock = null;
            try {
                wsSock = new Socket();
                wsSock.connect(new InetSocketAddress(ip, CARROT_WS_PORT), 2000);
                wsSock.setSoTimeout(5000);
                OutputStream os = wsSock.getOutputStream();
                InputStream is = wsSock.getInputStream();
                String handshake = "GET /ws/compact_state?services=carState,controlsState,carrotMan,radarState,selfdriveState,longitudinalPlan,modelV2,carControl,liveCalibration,roadCameraState HTTP/1.1\r\n"
                        + "Host: " + ip + ":" + CARROT_WS_PORT + "\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                        + "Sec-WebSocket-Version: 13\r\n\r\n";
                os.write(handshake.getBytes(StandardCharsets.UTF_8));
                os.flush();

                StringBuilder hdr = new StringBuilder(256);
                int match = 0;
                while (match < 4) {
                    int b = is.read();
                    if (b < 0) throw new RuntimeException("EOF handshake");
                    if (hdr.length() < 512) hdr.append((char) (b & 0xFF));
                    if ((match == 0 || match == 2) && b == '\r') match++;
                    else if ((match == 1 || match == 3) && b == '\n') match++;
                    else match = 0;
                }
                if (!hdr.toString().contains("101")) throw new RuntimeException("WS rejected");
                wsSock.setSoTimeout(10000);

                while (running && !demoMode && commaDirectEnabled) {
                    int b0 = is.read();
                    int b1 = is.read();
                    if (b0 < 0 || b1 < 0) break;
                    int opcode = b0 & 0x0F;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7F;
                    if (len == 126) {
                        len = ((is.read() & 0xFF) << 8) | (is.read() & 0xFF);
                    } else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | (is.read() & 0xFF);
                    }
                    if (len < 0 || len > 131072) break;
                    byte[] maskKey = null;
                    if (masked) {
                        maskKey = new byte[4];
                        readFully(is, maskKey, 4);
                    }
                    byte[] payload = new byte[(int) len];
                    readFully(is, payload, (int) len);
                    if (masked && maskKey != null) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= maskKey[i & 3];
                    }
                    if (opcode == 2 && payload.length >= 12) {
                        long now = System.currentTimeMillis();
                        synchronized (stateLock) {
                            long prevModelFid = state.modelFrameId;
                            if (decodeCvs1Payload(payload, state, now, parsedModelScratch, modelRing, modelRingCursor)) {
                                if (state.modelFrameId > 0L && state.modelFrameId != prevModelFid) {
                                    modelRingCursor = (modelRingCursor + 1) % MODEL_RING_SIZE;
                                }
                                state.commaConnected = true;
                                state.commaDirectConnected = true;
                                state.commaLastRxMs = now;
                                state.commaDirectLastRxMs = now;
                                state.commaIp = ip;
                            }
                        }
                        rateCount++;
                        long dtW = now - rateWinStart;
                        if (dtW >= 2000L) {
                            double hz = (rateCount * 1000.0) / dtW;
                            rateCount = 0;
                            rateWinStart = now;
                            synchronized (stateLock) {
                                state.commaHz = hz;
                            }
                        }
                    } else if (opcode == 9) {
                        int pl = Math.min(payload.length, 125);
                        byte[] pong = new byte[6 + pl];
                        pong[0] = (byte) 0x8A;
                        pong[1] = (byte) (0x80 | pl);
                        pong[2] = 0x12; pong[3] = 0x34; pong[4] = 0x56; pong[5] = 0x78;
                        for (int i = 0; i < pl; i++) pong[6 + i] = (byte) (payload[i] ^ pong[2 + (i & 3)]);
                        os.write(pong);
                        os.flush();
                    } else if (opcode == 8) {
                        break;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (wsSock != null) try { wsSock.close(); } catch (Throwable ignored) {}
            }
            sleepQuiet(2000L);
        }
    }

    private static void readFully(InputStream is, byte[] buf, int len) throws Exception {
        int off = 0;
        while (off < len) {
            int r = is.read(buf, off, len - off);
            if (r < 0) throw new RuntimeException("EOF");
            off += r;
        }
    }

    private static boolean decodeCvs1Payload(byte[] buf, HudState target, long nowMs,
                                             ModelRoadGeometry.ParsedModel scratch,
                                             ModelFrameEntry[] ring, int ringIdx) {
        if (buf.length < 12) return false;
        if (buf[0] == 'C' && buf[1] == 'V' && buf[2] == 'B' && buf[3] == '1') {
            int count = (buf[4] & 0xFF) | ((buf[5] & 0xFF) << 8);
            int off = 6;
            boolean ok = false;
            for (int i = 0; i < count && off + 4 <= buf.length; i++) {
                int fLen = (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
                        | ((buf[off + 2] & 0xFF) << 16) | ((buf[off + 3] & 0xFF) << 24);
                off += 4;
                if (fLen <= 0 || off + fLen > buf.length) break;
                if (decodeSingleCvs1Frame(buf, off, fLen, target, nowMs, scratch, ring, ringIdx)) ok = true;
                off += fLen;
            }
            return ok;
        }
        return decodeSingleCvs1Frame(buf, 0, buf.length, target, nowMs, scratch, ring, ringIdx);
    }

    private static boolean decodeSingleCvs1Frame(byte[] buf, int base, int len, HudState target, long nowMs,
                                                 ModelRoadGeometry.ParsedModel scratch,
                                                 ModelFrameEntry[] ring, int ringIdx) {
        if (len < 9 || base < 0 || base + len > buf.length) return false;
        if (buf[base] != 'C' || buf[base + 1] != 'V' || buf[base + 2] != 'S' || buf[base + 3] != '1') return false;
        int svc = buf[base + 4] & 0xFF;
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        switch (svc) {
            case 1: { // carState (73 bytes)
                if (len < 73) return false;
                float vEgoMs = bb.getFloat(base + 8);
                float vEgoClusterMs = bb.getFloat(base + 16);
                float vCruiseKph = bb.getFloat(base + 20);
                float steerDeg = bb.getFloat(base + 24);
                int carrotCruise = bb.getShort(base + 31);
                boolean brakeLights = buf[base + 39] != 0 || buf[base + 28] != 0;
                int gearShifter = buf[base + 46] & 0xFF;
                target.brakeLamp = brakeLights;
                target.leftBlindspot = buf[base + 40] != 0;
                target.rightBlindspot = buf[base + 41] != 0;
                target.leftBlinker = buf[base + 47] != 0;
                target.rightBlinker = buf[base + 48] != 0;
                float fl = bb.getFloat(base + 57), fr = bb.getFloat(base + 61);
                float rl = bb.getFloat(base + 65), rr = bb.getFloat(base + 69);

                float refMs = (!Float.isNaN(vEgoClusterMs) && vEgoClusterMs > 0.1f) ? vEgoClusterMs : vEgoMs;
                boolean validSpeed = !Float.isNaN(refMs) && refMs >= 0f && refMs <= 90f;
                if (validSpeed) {
                    target.speedKph = Math.round(refMs * 3.6f);
                }
                target.recordDriveSample(nowMs, gearShifter == 2 && validSpeed && target.speedKph > 0);
                if (gearShifter == 1) target.gearPos = "P";
                else if (gearShifter == 2) target.gearPos = "D";
                else if (gearShifter == 3) target.gearPos = "N";
                else if (gearShifter == 4) target.gearPos = "R";

                String g = target.gearPos != null ? target.gearPos.trim().toUpperCase(Locale.US) : "";
                boolean nonDrive = "P".equals(g) || "R".equals(g) || "N".equals(g);
                if (!Float.isNaN(vCruiseKph) && vCruiseKph > 0f && vCruiseKph < 250f && !nonDrive) {
                    target.cruiseRawKph = Math.round(vCruiseKph);
                } else {
                    target.cruiseRawKph = 0;
                }
                if (nonDrive) {
                    target.cruiseActive = false;
                    target.cruiseKph = 0;
                } else if (target.enabledKnown) {
                    target.cruiseKph = (target.cruiseActive && target.cruiseRawKph > 0) ? target.cruiseRawKph : 0;
                } else {
                    target.cruiseKph = target.cruiseRawKph;
                    target.cruiseActive = (carrotCruise > 0) || (target.cruiseKph > 0);
                }
                if (!Float.isNaN(fl) && fl >= 15f && fl <= 65f) target.tpmsFlPsi = fl;
                if (!Float.isNaN(fr) && fr >= 15f && fr <= 65f) target.tpmsFrPsi = fr;
                if (!Float.isNaN(rl) && rl >= 15f && rl <= 65f) target.tpmsRlPsi = rl;
                if (!Float.isNaN(rr) && rr >= 15f && rr <= 65f) target.tpmsRrPsi = rr;
                if (!Float.isNaN(steerDeg) && Math.abs(steerDeg) < 600f) {
                    target.steerDeg = steerDeg;
                }
                return true;
            }
            case 2: { // controlsState
                if (len < 18) return false;
                boolean enabled = (buf[base + 8] & 0xFF) != 0;
                float vCruise = bb.getFloat(base + 9);
                target.enabledKnown = true;
                if (!target.selfdriveSeen) target.cruiseActive = enabled;
                if (!Float.isNaN(vCruise) && vCruise > 0f && vCruise < 250f) {
                    target.cruiseRawKph = Math.round(vCruise);
                }
                String g = target.gearPos != null ? target.gearPos.trim().toUpperCase(Locale.US) : "";
                boolean nonDrive = "P".equals(g) || "R".equals(g) || "N".equals(g);
                target.cruiseKph = (target.cruiseActive && !nonDrive && target.cruiseRawKph > 0) ? target.cruiseRawKph : 0;
                return true;
            }
            case 5: { // carrotMan
                if (len < 44) return false;
                int roadLimitSpeed = bb.getInt(base + 12);
                int xSpdType = bb.getInt(base + 16);
                int xSpdLimit = bb.getInt(base + 20);
                int xSpdDist = bb.getInt(base + 24);
                int xTurnInfo = bb.getInt(base + 32);
                int xDistToTurn = bb.getInt(base + 36);
                // TBT & SDI enforcement stay Headunit-owned when Headunit is connected
                if (!target.hubConnected) {
                    target.sdiType = xSpdType;
                    target.sdiSpeedLimit = xSpdLimit > 0 ? xSpdLimit : Math.max(0, roadLimitSpeed);
                    target.sdiDistM = Math.max(0, xSpdDist);
                    target.tbtTurnInfo = xTurnInfo;
                    if (xTurnInfo >= 0) target.tbtTurnInfoMs = nowMs;
                    if (xDistToTurn >= 0) target.tbtDistM = xDistToTurn;
                    if (xDistToTurn == 0) {
                        target.tbtTurnInfo = -1;
                        target.tbtTurnType = -1;
                    }
                } else if (target.sdiSpeedLimit <= 0 && roadLimitSpeed > 0) {
                    target.sdiSpeedLimit = roadLimitSpeed;
                }
                int p = base + 44, end = base + len;
                for (int idx = 0; idx < 3 && p + 2 <= end; idx++) {
                    int sLen = bb.getShort(p) & 0xFFFF;
                    p += 2;
                    if (p + sLen > end) break;
                    String txt = sLen > 0 ? new String(buf, p, sLen, StandardCharsets.UTF_8).trim() : "";
                    if (!target.hubConnected) {
                        if (idx == 0) target.tbtAtcType = txt;
                        else if (!txt.isEmpty()) target.tbtRoad = txt;
                    }
                    p += sLen;
                }
                if (p + 24 <= end) {
                    int cmTraffic = bb.getInt(p + 20);
                    if (cmTraffic >= HudState.TL_OFF && cmTraffic <= HudState.TL_LEFT) {
                        target.carrotManTrafficState = cmTraffic;
                        target.trafficLightMs = nowMs;
                    }
                }
                return true;
            }
            case 8: { // longitudinalPlan (accels, speeds, jerks + tFollow, desiredDistance, myDrivingMode, xState, trafficState)
                int p = base + 8;
                int end = base + len;
                for (int li = 0; li < 3; li++) {
                    if (p + 2 > end) return false;
                    int cnt = bb.getShort(p) & 0xFFFF;
                    p += 2 + cnt * 4;
                    if (p > end) return false;
                }
                if (p + 20 > end) return false;
                float desiredDist = bb.getFloat(p + 4);
                int xState = bb.getInt(p + 12);
                int tState = bb.getInt(p + 16);
                target.longXState = xState;
                if (tState >= HudState.TL_OFF && tState <= HudState.TL_LEFT) {
                    target.trafficState = tState;
                }
                target.trafficStopDistM = (!Float.isNaN(desiredDist) && desiredDist > 0.5f && desiredDist < 150f) ? desiredDist : 0f;
                target.trafficLightMs = nowMs;
                return true;
            }
            case 6: { // selfdriveState
                if (len < 9) return false;
                boolean enabled = (buf[base + 8] & 0xFF) != 0;
                target.selfdriveSeen = true;
                target.enabledKnown = true;
                target.cruiseActive = enabled;
                String g = target.gearPos != null ? target.gearPos.trim().toUpperCase(Locale.US) : "";
                boolean nonDrive = "P".equals(g) || "R".equals(g) || "N".equals(g);
                target.cruiseKph = (enabled && !nonDrive && target.cruiseRawKph > 0) ? target.cruiseRawKph : 0;
                return true;
            }
            case 14: { // carControl
                if (len < 10) return false;
                target.carControlSeen = true;
                target.latActive = (buf[base + 8] & 0xFF) != 0;
                target.longActive = (buf[base + 9] & 0xFF) != 0;
                return true;
            }
            case 9: { // modelV2
                if (!ModelRoadGeometry.decodeModelV2Frame(buf, bb, base, len, scratch)) return false;
                if (scratch.pathValid || scratch.laneValid[1] || scratch.laneValid[2]
                        || scratch.edgeValid[0] || scratch.edgeValid[1]) {
                    target.curveC2 = scratch.curveC2;
                }
                target.laneConfPct = scratch.laneConfPct;
                target.modelFrameId = scratch.frameId;
                target.modelPathValid = scratch.pathValid;
                if (scratch.pathValid) {
                    System.arraycopy(scratch.pathY, 0, target.modelPathY, 0, ModelRoadGeometry.NUM_STATIONS);
                    System.arraycopy(scratch.pathZ, 0, target.modelPathZ, 0, ModelRoadGeometry.NUM_STATIONS);
                }
                for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                    target.modelLaneValid[li] = scratch.laneValid[li];
                    target.modelLaneProb[li] = scratch.laneProb[li];
                    if (scratch.laneValid[li]) {
                        System.arraycopy(scratch.laneY[li], 0, target.modelLaneY[li], 0, ModelRoadGeometry.NUM_STATIONS);
                        System.arraycopy(scratch.laneZ[li], 0, target.modelLaneZ[li], 0, ModelRoadGeometry.NUM_STATIONS);
                    }
                }
                for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                    target.modelEdgeValid[ei] = scratch.edgeValid[ei];
                    target.modelEdgeStd[ei] = scratch.edgeStd[ei];
                    if (scratch.edgeValid[ei]) {
                        System.arraycopy(scratch.edgeY[ei], 0, target.modelEdgeY[ei], 0, ModelRoadGeometry.NUM_STATIONS);
                        System.arraycopy(scratch.edgeZ[ei], 0, target.modelEdgeZ[ei], 0, ModelRoadGeometry.NUM_STATIONS);
                    }
                }
                if (ring != null && scratch.frameId > 0L) {
                    int idx = Math.abs(ringIdx) % ring.length;
                    ModelFrameEntry e = ring[idx];
                    if (e == null) {
                        e = new ModelFrameEntry();
                        ring[idx] = e;
                    }
                    e.frameId = scratch.frameId;
                    e.pathValid = scratch.pathValid;
                    System.arraycopy(scratch.pathY, 0, e.pathY, 0, ModelRoadGeometry.NUM_STATIONS);
                    System.arraycopy(scratch.pathZ, 0, e.pathZ, 0, ModelRoadGeometry.NUM_STATIONS);
                    for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                        e.laneValid[li] = scratch.laneValid[li];
                        e.laneProb[li] = scratch.laneProb[li];
                        System.arraycopy(scratch.laneY[li], 0, e.laneY[li], 0, ModelRoadGeometry.NUM_STATIONS);
                        System.arraycopy(scratch.laneZ[li], 0, e.laneZ[li], 0, ModelRoadGeometry.NUM_STATIONS);
                    }
                    for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                        e.edgeValid[ei] = scratch.edgeValid[ei];
                        e.edgeStd[ei] = scratch.edgeStd[ei];
                        System.arraycopy(scratch.edgeY[ei], 0, e.edgeY[ei], 0, ModelRoadGeometry.NUM_STATIONS);
                        System.arraycopy(scratch.edgeZ[ei], 0, e.edgeZ[ei], 0, ModelRoadGeometry.NUM_STATIONS);
                    }
                }
                target.modelValid = true;
                target.modelMs = nowMs;
                return true;
            }
            case 10: { // liveCalibration
                // header(8) + calStatus(u8) + calCycle(i32) + calPerc(i8) + validBlocks(i32) + rpyCalib(f32_list) + height(f32_list)
                if (len < 20) return false;
                int calStatus = buf[base + 8] & 0xFF;
                target.calibStatus = calStatus;
                int end = base + len;
                int rpyCnt = bb.getShort(base + 18) & 0xFFFF;
                int p = base + 20;
                if (p + rpyCnt * 4 > end) return false;
                if (calStatus == 1 && rpyCnt >= 3) {
                    float roll = bb.getFloat(p);
                    float pitch = bb.getFloat(p + 4);
                    float yaw = bb.getFloat(p + 8);
                    if (!Float.isNaN(roll) && !Float.isNaN(pitch) && !Float.isNaN(yaw)
                            && Math.abs(roll) < 1.0f && Math.abs(pitch) < 1.0f && Math.abs(yaw) < 1.0f) {
                        target.calibRoll = roll;
                        target.calibPitch = pitch;
                        target.calibYaw = yaw;
                        target.calibValid = true;
                    }
                }
                p += rpyCnt * 4;
                if (p + 2 <= end) {
                    int hCnt = bb.getShort(p) & 0xFFFF;
                    p += 2;
                    if (hCnt >= 1 && p + 4 <= end) {
                        float h = bb.getFloat(p);
                        if (!Float.isNaN(h) && h > 0.5f && h < 3.5f) {
                            target.calibHeight = h;
                        }
                    }
                }
                return true;
            }
            case 11: { // roadCameraState
                // header(8) + frameId(u32) + sensor(u8) + timestampEof(u64)
                if (len < 13) return false;
                int sensor = buf[base + 12] & 0xFF;
                if (sensor >= 0 && sensor <= 3) {
                    target.roadCamSensor = sensor;
                }
                return true;
            }
            case 13: { // radarState
                if (len < 50) return false;
                int leadSize = radarLeadStructSize(buf, base, len);
                float dRel = bb.getFloat(base + 8), yRel = bb.getFloat(base + 12), vRel = bb.getFloat(base + 16), aLead = bb.getFloat(base + 28);
                boolean status = (buf[base + 49] & 0xFF) != 0;
                if (status && !Float.isNaN(dRel) && dRel > 0.5f && dRel < 250f) {
                    target.leadDistM = dRel;
                    target.leadYRightM = (!Float.isNaN(yRel) && Math.abs(yRel) < 12f) ? -yRel : 0f;
                    target.leadAccelMps2 = (!Float.isNaN(aLead) && Math.abs(aLead) < 20f) ? aLead : 0f;
                    target.hasLead = true;
                    target.leadOneStatus = true;
                    target.leadOneDistM = dRel;
                    target.leadOneYRelM = (!Float.isNaN(yRel) && Math.abs(yRel) < 15f) ? yRel : 0f;
                    target.leadOneVRelMs = !Float.isNaN(vRel) ? vRel : 0f;
                    if (leadSize >= 55 && base + 8 + leadSize <= base + len) {
                        float prob = bb.getFloat(base + 8 + 46);
                        target.leadOneModelProb = !Float.isNaN(prob) ? prob : 0f;
                        target.leadOneRadar = buf[base + 8 + 50] != 0;
                        target.leadOneRadarTrackId = bb.getInt(base + 8 + 51);
                    } else {
                        target.leadOneModelProb = 0f;
                        target.leadOneRadar = false;
                        target.leadOneRadarTrackId = -1;
                    }
                } else {
                    target.hasLead = false;
                    target.leadOneStatus = false;
                    target.leadOneRadar = false;
                    target.leadOneRadarTrackId = -1;
                }
                int l2Base = base + 8 + leadSize;
                if (leadSize >= 55 && l2Base + leadSize <= base + len) {
                    float d2 = bb.getFloat(l2Base);
                    float y2 = bb.getFloat(l2Base + 4);
                    float v2 = bb.getFloat(l2Base + 8);
                    boolean s2 = buf[l2Base + 41] != 0;
                    boolean r2 = buf[l2Base + 50] != 0;
                    int tid2 = bb.getInt(l2Base + 51);
                    if (s2 && !Float.isNaN(d2) && d2 > 0.5f && d2 < 250f) {
                        target.leadTwoStatus = true;
                        target.leadTwoDistM = d2;
                        target.leadTwoYRelM = (!Float.isNaN(y2) && Math.abs(y2) < 15f) ? y2 : 0f;
                        target.leadTwoVRelMs = !Float.isNaN(v2) ? v2 : 0f;
                        target.leadTwoRadar = r2;
                        target.leadTwoRadarTrackId = tid2;
                    } else {
                        target.leadTwoStatus = false;
                        target.leadTwoRadar = false;
                        target.leadTwoRadarTrackId = -1;
                    }
                } else {
                    target.leadTwoStatus = false;
                    target.leadTwoRadar = false;
                    target.leadTwoRadarTrackId = -1;
                }
                if (leadSize > 0) {
                    target.trafficLeads = parseRadarSideLeads(buf, bb, base, len, leadSize);
                    target.trafficMs = nowMs;
                }
                return true;
            }
            default:
                return false;
        }
    }

    private static int walkRadarLeadLists(byte[] buf, int base, int end, int size) {
        int off = base + 8 + 4 * size;
        for (int i = 0; i < RADAR_LEAD_LISTS; i++) {
            if (off >= end) return -1;
            int n = buf[off] & 0xFF;
            off += 1 + n * size;
            if (off > end) return -1;
        }
        return off;
    }

    private static int radarLeadStructSize(byte[] buf, int base, int len) {
        int end = base + len;
        if (walkRadarLeadLists(buf, base, end, RADAR_LEAD_SIZE) == end) return RADAR_LEAD_SIZE;
        for (int s = 42; s <= 96; s++) {
            if (s != RADAR_LEAD_SIZE && walkRadarLeadLists(buf, base, end, s) == end) return s;
        }
        int w = walkRadarLeadLists(buf, base, end, RADAR_LEAD_SIZE);
        return (w > 0 && w <= end) ? RADAR_LEAD_SIZE : 0;
    }

    private static float[] parseRadarSideLeads(byte[] buf, ByteBuffer bb, int base, int len, int size) {
        int end = base + len, off = base + 8 + 4 * size;
        float[] out = new float[12 * TRAFFIC_STRIDE];
        int n = 0;
        for (int li = 0; li < RADAR_LEAD_LISTS && off < end; li++) {
            int cnt = buf[off] & 0xFF;
            off += 1;
            boolean side = li == 0 || li == 2 || li == 3 || li == 4;
            for (int k = 0; k < cnt && off + size <= end; k++, off += size) {
                if (!side || n >= 12) continue;
                float d = bb.getFloat(off), y = bb.getFloat(off + 4), a = bb.getFloat(off + 20);
                float v = size >= 36 ? bb.getFloat(off + 32) : (size >= 20 ? bb.getFloat(off + 16) : Float.NaN);
                boolean st = size <= 41 || buf[off + 41] != 0;
                if (!st || Float.isNaN(d) || Float.isNaN(y) || d < 1f || d > 160f || Math.abs(y) > 15f) continue;
                int o = n * TRAFFIC_STRIDE;
                out[o] = d; out[o + 1] = -y; out[o + 2] = Float.isNaN(a) ? 0f : a; out[o + 3] = v;
                n++;
            }
        }
        if (n == out.length / TRAFFIC_STRIDE) return out;
        float[] res = new float[n * TRAFFIC_STRIDE];
        System.arraycopy(out, 0, res, 0, res.length);
        return res;
    }

    private static String httpGetText(String urlStr, int timeoutMs) throws Exception {
        byte[] bytes = httpGetBytes(urlStr, timeoutMs);
        return bytes != null ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    private static byte[] httpGetBytes(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) return null;
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
