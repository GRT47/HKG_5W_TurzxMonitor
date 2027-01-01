package com.hkg.huddisplay;

import android.os.SystemClock;
import android.util.Log;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Reality View v1 receiver for CarrotPilot (grt-wip-test):
 * 1) Passive UDP 7705 discovery beacon listener (uses sender_ip over payload.ip for Tailscale safety)
 * 2) Primary LAN unicast UDP 7707 RVB1 subscriber (20 Hz, 2.5s keepalive, clean unsubscribe)
 * 3) Automatic HTTP SSE fallback (:7001/api/reality_view/stream?hz=20) when on Tailscale or UDP times out
 * 4) Frame-to-frame temporal interpolator (lerp x/y + shortest-angle wrapPi yaw) for smooth 60-120 fps rendering
 */
public final class RealityViewClient {

    private static final String TAG = "HudRealityView";
    public static final int BEACON_PORT = 7705;
    public static final int DEFAULT_RV_PORT = 7707;
    public static final int DEFAULT_RV_HTTP_PORT = 7001;
    private static final long KEEPALIVE_MS = 2500L;
    private static final long STALE_MS = 2000L;
    private static final long UDP_FALLBACK_TO_SSE_MS = 3500L;
    private static final byte[] SUB_CMD =
            "{\"cmd\":\"subscribe\",\"format\":\"rvb1\",\"hz\":20,\"reply_port\":0}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UNSUB_CMD =
            "{\"cmd\":\"unsubscribe\",\"reply_port\":0}".getBytes(StandardCharsets.UTF_8);

    private final Object lock = new Object();
    private final RealityViewState.RvFrame prevFrame = new RealityViewState.RvFrame();
    private final RealityViewState.RvFrame currFrame = new RealityViewState.RvFrame();
    private final RealityViewState.RvFrame rxScratch = new RealityViewState.RvFrame();
    private boolean hasPrev = false;
    private boolean hasCurr = false;

    private volatile boolean running = false;
    private volatile boolean enabled = true;
    private volatile boolean paused = false;
    private volatile boolean demoMode = false;
    private volatile String configuredCommaIp = "";
    private volatile String discoveredCommaIp = "";
    private volatile int rvPort = DEFAULT_RV_PORT;
    private volatile int rvHttpPort = DEFAULT_RV_HTTP_PORT;
    private volatile String transportMode = "대기";
    private volatile double rxHz = 0.0;

    // Full UDP 7705 beacon telemetry snapshot (always received even when Reality View 3D scene is off)
    private final Object beaconLock = new Object();
    private final RealityViewState.Beacon7705 latestBeacon = new RealityViewState.Beacon7705();
    private boolean hasBeacon = false;
    private final RealityViewState.Beacon7705 beaconScratch = new RealityViewState.Beacon7705();
    private static final long BEACON_STALE_MS = 3500L;

    private long hzWinStartMs = 0L;
    private int hzWinCount = 0;

    private Thread tBeacon;
    private Thread tSub;

    public void configure(boolean enabled, String commaIp, boolean demoMode) {
        this.enabled = enabled;
        this.configuredCommaIp = commaIp != null ? commaIp.trim() : "";
        this.demoMode = demoMode;
        if (!enabled || demoMode) {
            synchronized (lock) {
                hasPrev = false;
                hasCurr = false;
                rxHz = 0.0;
            }
        }
    }

    public void setCommaIpFallback(String commaIp) {
        String clean = commaIp != null ? commaIp.trim() : "";
        if (configuredCommaIp.isEmpty() && isAllowedRvHost(clean) && discoveredCommaIp.isEmpty()) {
            discoveredCommaIp = clean;
        }
    }

    public void onResume() {
        paused = false;
    }

    public void onPause() {
        paused = true;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        tBeacon = new Thread(this::runBeaconLoop, "Hud-RvBeacon7705");
        tBeacon.setDaemon(true);
        tBeacon.start();

        tSub = new Thread(this::runSubscriberLoop, "Hud-RvSub7707");
        tSub.setDaemon(true);
        tSub.start();
    }

    public synchronized void stop() {
        running = false;
        if (tBeacon != null) tBeacon.interrupt();
        if (tSub != null) tSub.interrupt();
    }

    public boolean isLive() {
        if (!enabled || demoMode) return false;
        long now = SystemClock.uptimeMillis();
        synchronized (lock) {
            return hasCurr && (now - currFrame.rxUptimeMs) <= STALE_MS;
        }
    }

    public String getStatusText() {
        if (!enabled) return "꺼짐";
        if (demoMode) return "데모 시나리오";
        long now = SystemClock.uptimeMillis();
        synchronized (lock) {
            if (hasCurr && (now - currFrame.rxUptimeMs) <= STALE_MS) {
                return String.format(java.util.Locale.US, "%s · %.0fHz · %d객체%s",
                        transportMode, rxHz, currFrame.nObj, currFrame.jetson ? " · Jetson" : "");
            }
        }
        String ip = activeCommaIp();
        if (ip.isEmpty()) return "탐색 대기 (UDP :7705)";
        return "구독 대기 (" + ip + ":" + rvPort + ")";
    }

    public String getActiveIp() {
        return activeCommaIp();
    }

    /**
     * Applies UDP 7705 beacon telemetry as the primary source for vehicle/driving/EV/TPMS/lamp data.
     * Leaves Headunit-owned Climate, Media, TBT, and SDI enforcement fields untouched (roadLimitKph fills only if SDI limit is 0).
     * When direct Comma WS (:7000) is live, keeps higher-rate WS driving fields while filling 7705-only fields.
     */
    public boolean applyBeacon7705(HudState s, long nowUptimeMs) {
        if (demoMode || s == null) return false;
        long nowWall = System.currentTimeMillis();
        boolean wsFresh = s.commaDirectConnected;
        synchronized (beaconLock) {
            if (!hasBeacon || (nowUptimeMs - latestBeacon.rxUptimeMs) > BEACON_STALE_MS) return false;
            RealityViewState.Beacon7705 b = latestBeacon;
            s.commaConnected = true;
            s.commaLastRxMs = nowWall;

            // Always 7705-sourced fields (not present in :7000 WS CVS1)
            if (b.hasLampBits) {
                int lb = b.lampBits;
                s.lampBits = lb;
                s.hasLampBits = true;
                if (b.lightSw >= 0) s.lightSw = b.lightSw;
                s.headLamp = (lb & (RealityViewState.LAMP_HEAD_LOW | RealityViewState.LAMP_HEAD_HIGH | RealityViewState.LAMP_TAIL)) != 0;
                s.brakeLamp = s.brakeLamp || (lb & RealityViewState.LAMP_BRAKE) != 0 || b.brakePressed;
                if (!wsFresh) {
                    s.leftBlinker = (lb & (RealityViewState.LAMP_LEFT_BLINKER | RealityViewState.LAMP_HAZARD)) != 0;
                    s.rightBlinker = (lb & (RealityViewState.LAMP_RIGHT_BLINKER | RealityViewState.LAMP_HAZARD)) != 0;
                }
            } else if (b.brakePressed) {
                s.brakeLamp = true;
            }
            if (b.hasDoors) {
                System.arraycopy(b.doors, 0, s.doors, 0, 6);
            }
            if (b.hasParkingBrake) {
                s.pbrake = b.parkingBrake;
            }
            if (b.hasSoc) {
                s.socPct = b.socPct;
            }
            if (b.hasHvKw) {
                s.totalKw = b.hvKw;
            }

            // Fill driving/TPMS/BSM/traffic from 7705 whenever :7000 WS is not live
            if (!wsFresh) {
                if (b.hasSpeed) s.speedKph = b.vEgoKph;
                if (b.hasGear) s.gearPos = b.gear;
                if (b.hasSteer) s.steerDeg = b.steerDeg;
                String g = s.gearPos != null ? s.gearPos.trim().toUpperCase(java.util.Locale.US) : "";
                s.recordDriveSample(nowWall, "D".equals(g) && b.hasSpeed && b.vEgoKph > 0 && b.vEgoKph <= 324);
                boolean nonDrive = "P".equals(g) || "R".equals(g) || "N".equals(g);
                if (nonDrive) {
                    s.cruiseActive = false;
                    s.cruiseKph = 0;
                    s.latActive = false;
                    s.longActive = false;
                } else {
                    s.cruiseActive = b.active;
                    s.latActive = b.active;
                    s.longActive = b.active;
                    s.cruiseRawKph = Math.round(b.vCruiseKph);
                    s.cruiseKph = (b.active && b.vCruiseKph > 0f) ? Math.round(b.vCruiseKph) : 0;
                }
                if (b.hasBsm) {
                    s.leftBlindspot = b.bsmLeft;
                    s.rightBlindspot = b.bsmRight;
                }
                if (b.hasTpms) {
                    if (b.tpmsPsi[0] > 0f) s.tpmsFlPsi = b.tpmsPsi[0];
                    if (b.tpmsPsi[1] > 0f) s.tpmsFrPsi = b.tpmsPsi[1];
                    if (b.tpmsPsi[2] > 0f) s.tpmsRlPsi = b.tpmsPsi[2];
                    if (b.tpmsPsi[3] > 0f) s.tpmsRrPsi = b.tpmsPsi[3];
                }
                if (b.xState >= 0) s.longXState = b.xState;
                if (b.trafficState >= HudState.TL_OFF && b.trafficState <= HudState.TL_LEFT) {
                    s.trafficState = b.trafficState;
                    s.trafficLightMs = nowWall;
                }
            }
            // SDI enforcement remains Headunit-owned; road_limit_kph only fills when Headunit has no limit
            if (s.sdiSpeedLimit <= 0 && b.roadLimitKph > 0) {
                s.sdiSpeedLimit = b.roadLimitKph;
            }
            return true;
        }
    }

    /** Copies temporally interpolated frame into out; returns false if no live RV frame is available. */
    public boolean sampleInterpolated(long nowUptimeMs, RealityViewState.RvFrame out) {
        if (!enabled || demoMode || out == null) return false;
        synchronized (lock) {
            if (!hasCurr || (nowUptimeMs - currFrame.rxUptimeMs) > STALE_MS) return false;
            float t = 1f;
            if (hasPrev && currFrame.rxUptimeMs > prevFrame.rxUptimeMs) {
                long span = Math.max(20L, Math.min(200L, currFrame.rxUptimeMs - prevFrame.rxUptimeMs));
                long age = nowUptimeMs - currFrame.rxUptimeMs;
                // Slightly lead up to 1.0 over the packet interval so 60-120fps motion glides cleanly
                t = Math.max(0f, Math.min(1f, (age + span * 0.5f) / span));
            }
            copyInterpolatedLocked(prevFrame, currFrame, hasPrev ? t : 1f, out);
            return true;
        }
    }

    private static void copyInterpolatedLocked(RealityViewState.RvFrame a, RealityViewState.RvFrame b,
                                               float t, RealityViewState.RvFrame out) {
        out.ver = b.ver;
        out.flags = b.flags;
        out.jetson = b.jetson;
        out.active = b.active;
        out.egoBrake = b.egoBrake;
        out.hasEgoExt = b.hasEgoExt;
        out.seq = b.seq;
        out.tsSec = b.tsSec;
        out.rxUptimeMs = b.rxUptimeMs;
        out.limKph = b.limKph;
        out.vcKph = b.vcKph;
        out.vKph = lerp(a.vKph, b.vKph, t);
        out.steerDeg = lerp(a.steerDeg, b.steerDeg, t);

        for (int li = 0; li < 4; li++) {
            out.laneProb[li] = lerp(a.laneProb[li], b.laneProb[li], t);
            for (int k = 0; k < RealityViewState.GRID_N; k++) {
                out.laneY[li][k] = lerp(a.laneY[li][k], b.laneY[li][k], t);
            }
        }
        for (int ei = 0; ei < 2; ei++) {
            for (int k = 0; k < RealityViewState.GRID_N; k++) {
                out.edgeY[ei][k] = lerp(a.edgeY[ei][k], b.edgeY[ei][k], t);
            }
        }
        for (int k = 0; k < RealityViewState.GRID_N; k++) {
            out.pathY[k] = lerp(a.pathY[k], b.pathY[k], t);
        }

        out.nObj = b.nObj;
        for (int i = 0; i < b.nObj; i++) {
            RealityViewState.RvObject bo = b.objs[i];
            RealityViewState.RvObject oo = out.objs[i];
            oo.id = bo.id;
            oo.cls = bo.cls;
            oo.v = bo.v;
            oo.w = bo.w;
            oo.l = bo.l;
            oo.brk = bo.brk;
            oo.lead = bo.lead;
            oo.src = bo.src;

            RealityViewState.RvObject ao = null;
            if (t < 0.999f) {
                for (int j = 0; j < a.nObj; j++) {
                    if (a.objs[j].id == bo.id && a.objs[j].id != 0) {
                        ao = a.objs[j];
                        break;
                    }
                }
            }
            if (ao != null && Math.abs(bo.x - ao.x) < 12f && Math.abs(bo.y - ao.y) < 8f) {
                oo.x = lerp(ao.x, bo.x, t);
                oo.y = lerp(ao.y, bo.y, t);
                oo.yaw = ao.yaw + RealityViewState.wrapPi(bo.yaw - ao.yaw) * t;
                oo.alpha = 1f;
            } else {
                oo.x = bo.x;
                oo.y = bo.y;
                oo.yaw = bo.yaw;
                oo.alpha = (t < 0.999f && ao == null) ? Math.min(1f, 0.35f + 0.65f * t) : 1f;
            }
        }

        out.nArr = b.nArr;
        for (int i = 0; i < b.nArr; i++) {
            RealityViewState.RvArrow ba = b.arrs[i];
            RealityViewState.RvArrow oa = out.arrs[i];
            oa.x = ba.x; oa.y = ba.y; oa.kind = ba.kind; oa.rec = ba.rec; oa.yaw = ba.yaw; oa.src = ba.src;
        }
        out.nSig = b.nSig;
        for (int i = 0; i < b.nSig; i++) {
            RealityViewState.RvSignal bs = b.sigs[i];
            RealityViewState.RvSignal os = out.sigs[i];
            os.x = bs.x; os.y = bs.y; os.state = bs.state; os.remainS = bs.remainS; os.src = bs.src;
        }
        out.nStop = b.nStop;
        System.arraycopy(b.stops, 0, out.stops, 0, b.nStop);

        if (b.hasEgoExt) {
            RealityViewState.RvEgoExt be = b.egoExt, oe = out.egoExt;
            oe.lampBits = be.lampBits; oe.gearCode = be.gearCode;
            oe.lightSw = be.lightSw; oe.wiper = be.wiper;
            oe.steerPressed = be.steerPressed; oe.standstill = be.standstill; oe.charging = be.charging;
            oe.autoHold = be.autoHold; oe.epb = be.epb;
            oe.bsmLeft = be.bsmLeft; oe.bsmRight = be.bsmRight;
            oe.beltUnlatched = be.beltUnlatched; oe.gasPressed = be.gasPressed;
            oe.brakePressed = be.brakePressed; oe.regenBraking = be.regenBraking;
            oe.doorMask = be.doorMask; oe.cruiseGap = be.cruiseGap; oe.regenLevel = be.regenLevel;
            oe.socPct = be.socPct; oe.accelMs2 = be.accelMs2; oe.hvKw = be.hvKw;
            System.arraycopy(be.tpmsPsi, 0, oe.tpmsPsi, 0, 4);
        }
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private String activeCommaIp() {
        if (isAllowedRvHost(configuredCommaIp)) return configuredCommaIp;
        return isAllowedRvHost(discoveredCommaIp) ? discoveredCommaIp : "";
    }

    private static boolean isTailscaleIp(String ip) {
        if (ip == null) return false;
        String[] p = ip.trim().split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isAllowedRvHost(String ip) {
        if (ip == null) return false;
        String s = ip.trim();
        if (s.isEmpty() || s.endsWith(".255")) return false;
        String[] p = s.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            if (a == 127) return true;
            if (a == 192 && b == 168) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            return a == 100 && b >= 64 && b <= 127;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private void commitFrame(RealityViewState.RvFrame parsed, String mode) {
        long now = parsed.rxUptimeMs;
        synchronized (lock) {
            if (hasCurr && (now - currFrame.rxUptimeMs) <= 600L) {
                copyInterpolatedLocked(currFrame, currFrame, 1f, prevFrame);
                hasPrev = true;
            } else {
                hasPrev = false;
            }
            copyInterpolatedLocked(parsed, parsed, 1f, currFrame);
            hasCurr = true;
            transportMode = mode;
            if (hzWinStartMs == 0L) hzWinStartMs = now;
            hzWinCount++;
            long dt = now - hzWinStartMs;
            if (dt >= 1500L) {
                rxHz = (hzWinCount * 1000.0) / dt;
                hzWinCount = 0;
                hzWinStartMs = now;
            }
        }
    }

    private void runBeaconLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket(null);
                sock.setReuseAddress(true);
                sock.bind(new InetSocketAddress(BEACON_PORT));
                sock.setSoTimeout(1500);
                while (running) {
                    try {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        sock.receive(pkt);
                        String txt = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                        if (!txt.startsWith("{")) continue;
                        JSONObject j = new JSONObject(txt);
                        int dbg = j.optInt("navi_debug", -1);
                        if (dbg != 0 && dbg != 1) continue;
                        String senderIp = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "";
                        if (isAllowedRvHost(senderIp)) {
                            // Prefer RFC1918 LAN IP over Tailscale if sender is RFC1918
                            if (discoveredCommaIp.isEmpty() || !isTailscaleIp(senderIp)) {
                                discoveredCommaIp = senderIp;
                            }
                        }
                        if (dbg == 0) {
                            long rxNow = SystemClock.uptimeMillis();
                            if (RealityViewState.decodeBeacon7705(j, rxNow, beaconScratch)) {
                                if (beaconScratch.rvPort > 0) rvPort = beaconScratch.rvPort;
                                if (beaconScratch.rvHttpPort > 0) rvHttpPort = beaconScratch.rvHttpPort;
                                synchronized (beaconLock) {
                                    copyBeacon(beaconScratch, latestBeacon);
                                    hasBeacon = true;
                                }
                            }
                        }
                    } catch (SocketTimeoutException ignored) {
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "UDP 7705 beacon listener unavailable: " + t.getMessage());
            } finally {
                if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
            }
            sleepQuiet(2500L);
        }
    }

    private void runSubscriberLoop() {
        while (running) {
            if (!enabled || paused || demoMode) {
                sleepQuiet(400L);
                continue;
            }
            String ip = activeCommaIp();
            if (ip.isEmpty()) {
                sleepQuiet(800L);
                continue;
            }
            if (isTailscaleIp(ip)) {
                runSseSession(ip);
            } else {
                boolean gotUdp = runUdpSession(ip);
                if (!gotUdp && running && enabled && !paused && !demoMode) {
                    runSseSession(ip);
                }
            }
            sleepQuiet(800L);
        }
    }

    private boolean runUdpSession(String ip) {
        DatagramSocket sock = null;
        InetAddress dest;
        boolean everReceived = false;
        try {
            dest = InetAddress.getByName(ip);
            sock = new DatagramSocket();
            sock.setSoTimeout(500);
            byte[] buf = new byte[1600];
            long nextPingMs = 0L;
            long startMs = SystemClock.uptimeMillis();
            long lastRxMs = 0L;
            String activeIpSnapshot = ip;
            int port = rvPort;

            while (running && enabled && !paused && !demoMode && activeIpSnapshot.equals(activeCommaIp())) {
                long now = SystemClock.uptimeMillis();
                if (now >= nextPingMs) {
                    sock.send(new DatagramPacket(SUB_CMD, SUB_CMD.length, dest, port));
                    nextPingMs = now + KEEPALIVE_MS;
                }
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    int off = pkt.getOffset();
                    int len = pkt.getLength();
                    if (len >= 176 && buf[off] == 'R' && buf[off + 1] == 'V' && buf[off + 2] == 'B' && buf[off + 3] == '1') {
                        byte[] payload = (off == 0) ? buf : java.util.Arrays.copyOfRange(buf, off, off + len);
                        if (RealityViewState.decodeRvb1(payload, len, SystemClock.uptimeMillis(), rxScratch)) {
                            everReceived = true;
                            lastRxMs = SystemClock.uptimeMillis();
                            commitFrame(rxScratch, "RVB1 :" + port);
                        }
                    } else if (len > 40 && buf[off] == '{') {
                        String txt = new String(buf, off, len, StandardCharsets.UTF_8);
                        if (RealityViewState.decodeJson(txt, SystemClock.uptimeMillis(), rxScratch)) {
                            everReceived = true;
                            lastRxMs = SystemClock.uptimeMillis();
                            commitFrame(rxScratch, "JSON :" + port);
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                }
                if (!everReceived && (SystemClock.uptimeMillis() - startMs) > UDP_FALLBACK_TO_SSE_MS) {
                    return false;
                }
                if (everReceived && (SystemClock.uptimeMillis() - lastRxMs) > 6000L) {
                    return true;
                }
            }
            return everReceived;
        } catch (Throwable t) {
            Log.w(TAG, "UDP 7707 session error: " + t.getMessage());
            return everReceived;
        } finally {
            if (sock != null) {
                try {
                    InetAddress d = InetAddress.getByName(ip);
                    sock.send(new DatagramPacket(UNSUB_CMD, UNSUB_CMD.length, d, rvPort));
                } catch (Throwable ignored) {}
                try { sock.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private void runSseSession(String ip) {
        HttpURLConnection conn = null;
        BufferedReader br = null;
        String activeIpSnapshot = ip;
        int port = rvHttpPort;
        try {
            URL url = new URL("http://" + ip + ":" + port + "/api/reality_view/stream?hz=20");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(8000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "text/event-stream");
            if (conn.getResponseCode() != 200) return;
            br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8), 4096);
            String line;
            while (running && enabled && !paused && !demoMode
                    && activeIpSnapshot.equals(activeCommaIp())
                    && (line = br.readLine()) != null) {
                if (line.startsWith("data:")) {
                    String payload = line.substring(5).trim();
                    if (!payload.isEmpty() && RealityViewState.decodeJson(payload, SystemClock.uptimeMillis(), rxScratch)) {
                        commitFrame(rxScratch, "SSE :" + port);
                    }
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "SSE fallback ended: " + t.getMessage());
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private static void copyBeacon(RealityViewState.Beacon7705 src, RealityViewState.Beacon7705 dst) {
        dst.rxUptimeMs = src.rxUptimeMs;
        dst.rvPort = src.rvPort;
        dst.rvHttpPort = src.rvHttpPort;
        dst.active = src.active;
        dst.xState = src.xState;
        dst.trafficState = src.trafficState;
        dst.carrotRouteActive = src.carrotRouteActive;
        dst.vEgoKph = src.vEgoKph;
        dst.hasSpeed = src.hasSpeed;
        dst.vCruiseKph = src.vCruiseKph;
        dst.steerDeg = src.steerDeg;
        dst.hasSteer = src.hasSteer;
        dst.roadLimitKph = src.roadLimitKph;
        dst.lampBits = src.lampBits;
        dst.hasLampBits = src.hasLampBits;
        dst.lightSw = src.lightSw;
        dst.gear = src.gear;
        dst.hasGear = src.hasGear;
        dst.brakePressed = src.brakePressed;
        dst.regenBraking = src.regenBraking;
        dst.autoHold = src.autoHold;
        dst.parkingBrake = src.parkingBrake;
        dst.hasParkingBrake = src.hasParkingBrake;
        dst.bsmLeft = src.bsmLeft;
        dst.bsmRight = src.bsmRight;
        dst.hasBsm = src.hasBsm;
        System.arraycopy(src.doors, 0, dst.doors, 0, 6);
        dst.hasDoors = src.hasDoors;
        dst.socPct = src.socPct;
        dst.hasSoc = src.hasSoc;
        dst.hvKw = src.hvKw;
        dst.hasHvKw = src.hasHvKw;
        dst.charging = src.charging;
        System.arraycopy(src.tpmsPsi, 0, dst.tpmsPsi, 0, 4);
        dst.hasTpms = src.hasTpms;
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
