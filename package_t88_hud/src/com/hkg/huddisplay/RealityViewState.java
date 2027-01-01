package com.hkg.huddisplay;

import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Wire protocol model + decoders for CarrotPilot (grt-wip-test) Reality View v1.
 * Supports:
 * - RVB1 little-endian binary (UDP 7707): 32B header + 144B road + objects(16B) + arrows(8B)
 *   + signals(8B) + stopLines(2B) + optional EGO_EXT(16B when flags & 0x08).
 * - JSON format (UDP 7707 / HTTP SSE :7001 /api/reality_view/stream, navi_debug == 2).
 * - Animated built-in demo scenarios matching the real-drive Niro EV sample packets.
 */
public final class RealityViewState {

    public static final float[] X_GRID = {0f, 4f, 8f, 12f, 18f, 25f, 33f, 42f, 52f, 65f};
    public static final int GRID_N = 10;
    public static final int MAX_OBJS = 24;
    public static final int MAX_ARROWS = 20;
    public static final int MAX_SIGS = 6;
    public static final int MAX_STOPS = 4;

    // Header flags
    public static final int FLAG_JETSON = 0x01;
    public static final int FLAG_ACTIVE = 0x02;
    public static final int FLAG_BRAKE = 0x04;
    public static final int FLAG_EGO_EXT = 0x08;

    // Object classes
    public static final int CLS_UNKNOWN = 0;
    public static final int CLS_CAR = 1;
    public static final int CLS_BUS = 2;
    public static final int CLS_MOTO = 3;
    public static final int CLS_TRUCK = 4;
    public static final int CLS_PED = 5;
    public static final int CLS_BIKE = 6;
    public static final int CLS_SUV = 7;
    public static final int CLS_CONE = 8;

    // Floor arrow kinds
    public static final int ARR_NONE = 0;
    public static final int ARR_STRAIGHT = 1;
    public static final int ARR_LEFT = 2;
    public static final int ARR_RIGHT = 3;
    public static final int ARR_STRAIGHT_LEFT = 4;
    public static final int ARR_STRAIGHT_RIGHT = 5;
    public static final int ARR_UTURN = 6;
    public static final int ARR_LEFT_UTURN = 7;
    public static final int ARR_DIAMOND = 8;

    // Signal states
    public static final int SIG_UNKNOWN = 0;
    public static final int SIG_RED = 1;
    public static final int SIG_YELLOW = 2;
    public static final int SIG_GREEN = 3;
    public static final int SIG_LEFT_GREEN = 4;
    public static final int SIG_STRAIGHT_LEFT = 5;

    // Source codes
    public static final int SRC_RADAR = 0;
    public static final int SRC_CAM = 1;
    public static final int SRC_FUSION = 2;
    public static final int SRC_JETSON = 3;
    public static final int SRC_NAVI = 4;

    // 14-bit lamp_bits masks
    public static final int LAMP_HEAD_LOW = 0x0001;
    public static final int LAMP_HEAD_HIGH = 0x0002;
    public static final int LAMP_TAIL = 0x0004;
    public static final int LAMP_BRAKE = 0x0008;
    public static final int LAMP_LEFT_BLINKER = 0x0010;
    public static final int LAMP_RIGHT_BLINKER = 0x0020;
    public static final int LAMP_LEFT_ON = 0x0040;
    public static final int LAMP_RIGHT_ON = 0x0080;
    public static final int LAMP_HAZARD = 0x0100;
    public static final int LAMP_REVERSE = 0x0200;
    public static final int LAMP_FOG_FRONT = 0x0400;
    public static final int LAMP_FOG_REAR = 0x0800;
    public static final int LAMP_AUTO_SW = 0x1000;
    public static final int LAMP_AUTO_DARK = 0x2000;

    public static final class RvObject {
        public int id;
        public int cls;
        public float x;      // forward from ego front bumper (m)
        public float y;      // right-positive (m)
        public float yaw;    // radians (0=fwd, +pi/2=right, -pi/2=left, +-pi=oncoming)
        public float v;      // ground speed m/s (negative=oncoming)
        public float w;      // width (m)
        public float l;      // length (m)
        public boolean brk;
        public boolean lead;
        public int src;
        public float alpha = 1f; // interpolated visibility
    }

    public static final class RvArrow {
        public float x;
        public float y;
        public int kind;
        public boolean rec;
        public float yaw;
        public int src;
    }

    public static final class RvSignal {
        public float x;
        public float y;
        public int state;
        public int remainS;
        public int src;
    }

    public static final class RvEgoExt {
        public int lampBits;
        public int gearCode; // 0=U,1=P,2=R,3=N,4=D,5=S,6=L,7=B
        public int lightSw;
        public int wiper;
        public boolean steerPressed;
        public boolean standstill;
        public boolean charging;
        public boolean autoHold;
        public boolean epb;
        public boolean bsmLeft;
        public boolean bsmRight;
        public boolean beltUnlatched;
        public boolean gasPressed;
        public boolean brakePressed;
        public boolean regenBraking;
        public int doorMask; // bit0=FL,1=FR,2=RL,3=RR,4=trunk,5=hood,6=any
        public int cruiseGap;
        public int regenLevel;
        public float socPct = Float.NaN;
        public float accelMs2;
        public float hvKw = Float.NaN;
        public final int[] tpmsPsi = new int[4];
    }

    public static final class Beacon7705 {
        public long rxUptimeMs;
        public int rvPort;
        public int rvHttpPort;
        public boolean active;
        public int xState = -1;
        public int trafficState = HudState.TL_OFF;
        public boolean carrotRouteActive;
        public int vEgoKph;
        public boolean hasSpeed;
        public float vCruiseKph;
        public float steerDeg;
        public boolean hasSteer;
        public int roadLimitKph;
        public int lampBits;
        public boolean hasLampBits;
        public int lightSw = -1;

        public String gear = "";
        public boolean hasGear;
        public boolean brakePressed;
        public boolean regenBraking;
        public boolean autoHold;
        public boolean parkingBrake;
        public boolean hasParkingBrake;
        public boolean bsmLeft;
        public boolean bsmRight;
        public boolean hasBsm;
        public final boolean[] doors = new boolean[6];
        public boolean hasDoors;

        public float socPct;
        public boolean hasSoc;
        public float hvKw;
        public boolean hasHvKw;
        public boolean charging;
        public final float[] tpmsPsi = new float[4];
        public boolean hasTpms;
    }

    public static boolean decodeBeacon7705(JSONObject j, long rxUptimeMs, Beacon7705 out) {
        if (j == null || out == null) return false;
        out.rxUptimeMs = rxUptimeMs;
        int rp = j.optInt("rv_port", 0);
        out.rvPort = (rp >= 1024 && rp <= 65535) ? rp : 0;
        int hp = j.optInt("rv_http_port", 0);
        out.rvHttpPort = (hp >= 1024 && hp <= 65535) ? hp : 0;

        out.active = j.optBoolean("active", false);
        out.xState = j.has("xState") && !j.isNull("xState") ? j.optInt("xState", -1) : -1;
        int tf = j.optInt("trafficState", HudState.TL_OFF);
        out.trafficState = (tf >= HudState.TL_OFF && tf <= HudState.TL_LEFT) ? tf : HudState.TL_OFF;
        out.carrotRouteActive = j.optBoolean("CarrotRouteActive", false);

        double vc = j.optDouble("v_cruise_kph", 0.0);
        double cc = j.optDouble("carcruiseSpeed", 0.0);
        out.vCruiseKph = (vc > 0.5 && vc < 250.0) ? (float) vc
                : ((cc > 0.5 && cc < 250.0) ? (float) cc : 0f);

        out.hasSpeed = false;
        if (j.has("v_ego_kph") && !j.isNull("v_ego_kph")) {
            double vk = j.optDouble("v_ego_kph", Double.NaN);
            if (!Double.isNaN(vk) && vk >= 0.0 && vk <= 320.0) {
                out.vEgoKph = (int) Math.round(vk);
                out.hasSpeed = true;
            }
        }

        out.hasLampBits = j.has("lamp_bits") && !j.isNull("lamp_bits");
        out.lampBits = out.hasLampBits ? (j.optInt("lamp_bits", 0) & 0xFFFF) : 0;
        JSONObject lamps = j.optJSONObject("lamps");
        out.lightSw = (lamps != null && lamps.has("light_sw") && !lamps.isNull("light_sw"))
                ? lamps.optInt("light_sw", -1) : -1;

        out.hasGear = false;
        out.hasSteer = false;
        out.hasParkingBrake = false;
        out.hasBsm = false;
        out.hasDoors = false;
        out.hasSoc = false;
        out.hasHvKw = false;
        out.hasTpms = false;
        out.roadLimitKph = 0;

        JSONObject veh = j.optJSONObject("vehicle");
        if (veh != null) {
            if (!out.hasSpeed && veh.has("v_ms") && !veh.isNull("v_ms")) {
                double vm = veh.optDouble("v_ms", Double.NaN);
                if (!Double.isNaN(vm) && vm >= 0.0 && vm <= 90.0) {
                    out.vEgoKph = (int) Math.round(vm * 3.6);
                    out.hasSpeed = true;
                }
            }
            String g = veh.optString("gear", "");
            if (!g.isEmpty()) {
                int gc = parseGearChar(g);
                if (gc >= 1 && gc <= 7) {
                    out.gear = gearCodeToString(gc);
                    out.hasGear = true;
                }
            }
            if (veh.has("steer_deg") && !veh.isNull("steer_deg")) {
                double st = veh.optDouble("steer_deg", Double.NaN);
                if (!Double.isNaN(st) && Math.abs(st) < 600.0) {
                    out.steerDeg = (float) st;
                    out.hasSteer = true;
                }
            }
            out.brakePressed = veh.optBoolean("brake_pressed", false);
            out.regenBraking = veh.optBoolean("regen_braking", false);
            out.autoHold = veh.optBoolean("auto_hold", false);
            if (veh.has("parking_brake") && !veh.isNull("parking_brake")) {
                out.parkingBrake = veh.optBoolean("parking_brake", false);
                out.hasParkingBrake = true;
            }
            if (veh.has("road_limit_kph") && !veh.isNull("road_limit_kph")) {
                int rl = veh.optInt("road_limit_kph", 0);
                if (rl > 0 && rl < 200) out.roadLimitKph = rl;
            }
            if (veh.has("bsm_left") || veh.has("bsm_right")) {
                out.bsmLeft = veh.optBoolean("bsm_left", false);
                out.bsmRight = veh.optBoolean("bsm_right", false);
                out.hasBsm = true;
            }
            JSONObject dr = veh.optJSONObject("doors");
            if (dr != null) {
                out.doors[0] = dr.optBoolean("fl", false);
                out.doors[1] = dr.optBoolean("fr", false);
                out.doors[2] = dr.optBoolean("rl", false);
                out.doors[3] = dr.optBoolean("rr", false);
                out.doors[4] = dr.optBoolean("trunk", false);
                out.doors[5] = dr.optBoolean("hood", false);
                out.hasDoors = true;
            }
            JSONObject ev = veh.optJSONObject("ev");
            if (ev != null) {
                if (ev.has("soc_pct") && !ev.isNull("soc_pct")) {
                    double sp = ev.optDouble("soc_pct", Double.NaN);
                    if (!Double.isNaN(sp) && sp >= 0.0 && sp <= 100.0) {
                        out.socPct = (float) sp;
                        out.hasSoc = true;
                    }
                }
                if (ev.has("hv_kw") && !ev.isNull("hv_kw")) {
                    double kw = ev.optDouble("hv_kw", Double.NaN);
                    if (!Double.isNaN(kw) && Math.abs(kw) < 500.0) {
                        out.hvKw = (float) kw;
                        out.hasHvKw = true;
                    }
                }
                out.charging = ev.optBoolean("charging", false);
            }
            JSONObject tp = veh.optJSONObject("tpms_psi");
            if (tp != null) {
                float fl = (float) tp.optDouble("fl", 0.0);
                float fr = (float) tp.optDouble("fr", 0.0);
                float rl = (float) tp.optDouble("rl", 0.0);
                float rr = (float) tp.optDouble("rr", 0.0);
                out.tpmsPsi[0] = (!Float.isNaN(fl) && fl >= 10f && fl <= 80f) ? fl : 0f;
                out.tpmsPsi[1] = (!Float.isNaN(fr) && fr >= 10f && fr <= 80f) ? fr : 0f;
                out.tpmsPsi[2] = (!Float.isNaN(rl) && rl >= 10f && rl <= 80f) ? rl : 0f;
                out.tpmsPsi[3] = (!Float.isNaN(rr) && rr >= 10f && rr <= 80f) ? rr : 0f;
                out.hasTpms = (out.tpmsPsi[0] > 0f || out.tpmsPsi[1] > 0f || out.tpmsPsi[2] > 0f || out.tpmsPsi[3] > 0f);
            }
        }
        return true;
    }

    public static final class RvFrame {
        public int ver = 1;
        public int flags;
        public boolean jetson;
        public boolean active;
        public boolean egoBrake;
        public boolean hasEgoExt;
        public float vKph;
        public float vcKph;
        public int limKph;
        public float steerDeg;
        public long seq;
        public double tsSec;
        public long rxUptimeMs;

        public final float[][] laneY = new float[4][GRID_N];
        public final float[] laneProb = new float[4];
        public final float[][] edgeY = new float[2][GRID_N];
        public final float[] pathY = new float[GRID_N];

        public int nObj;
        public final RvObject[] objs = new RvObject[MAX_OBJS];
        public int nArr;
        public final RvArrow[] arrs = new RvArrow[MAX_ARROWS];
        public int nSig;
        public final RvSignal[] sigs = new RvSignal[MAX_SIGS];
        public int nStop;
        public final float[] stops = new float[MAX_STOPS];

        public final RvEgoExt egoExt = new RvEgoExt();

        public RvFrame() {
            for (int i = 0; i < MAX_OBJS; i++) objs[i] = new RvObject();
            for (int i = 0; i < MAX_ARROWS; i++) arrs[i] = new RvArrow();
            for (int i = 0; i < MAX_SIGS; i++) sigs[i] = new RvSignal();
        }
    }

    private RealityViewState() {}

    public static String gearCodeToString(int code) {
        switch (code) {
            case 1: return "P";
            case 2: return "R";
            case 3: return "N";
            case 4: case 5: case 6: case 7: return "D";
            default: return "D";
        }
    }

    private static int parseGearChar(String g) {
        if (g == null || g.isEmpty()) return 0;
        switch (g.charAt(0)) {
            case 'P': case 'p': return 1;
            case 'R': case 'r': return 2;
            case 'N': case 'n': return 3;
            case 'D': case 'd': return 4;
            case 'S': case 's': return 5;
            case 'L': case 'l': return 6;
            case 'B': case 'b': return 7;
            default: return 0;
        }
    }

    private static int parseSrcCode(String s) {
        if (s == null || s.isEmpty()) return SRC_RADAR;
        switch (s.charAt(0)) {
            case 'C': return SRC_CAM;
            case 'F': return SRC_FUSION;
            case 'J': return SRC_JETSON;
            case 'N': return SRC_NAVI;
            default: return SRC_RADAR;
        }
    }

    public static boolean decodeRvb1(byte[] data, int length, long rxUptimeMs, RvFrame out) {
        if (data == null || out == null || length < 176) return false;
        if (data[0] != 'R' || data[1] != 'V' || data[2] != 'B' || data[3] != '1') return false;

        ByteBuffer bb = ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(4);
        int ver = bb.get() & 0xFF;
        if (ver != 1) return false;
        int flags = bb.get() & 0xFF;
        float vKph = (bb.getShort() & 0xFFFF) * 0.1f;
        long seq = bb.getInt() & 0xFFFFFFFFL;
        double ts = bb.getDouble();
        int nObj = bb.get() & 0xFF;
        int nArr = bb.get() & 0xFF;
        int nSig = bb.get() & 0xFF;
        int nStop = bb.get() & 0xFF;
        float vcKph = bb.getShort() & 0xFFFF;
        int limKph = bb.getShort() & 0xFFFF;
        float steerDeg = bb.getFloat();

        int expectedBody = nObj * 16 + nArr * 8 + nSig * 8 + nStop * 2;
        if (bb.remaining() < 144 + expectedBody) return false;

        out.ver = ver;
        out.flags = flags;
        out.jetson = (flags & FLAG_JETSON) != 0;
        out.active = (flags & FLAG_ACTIVE) != 0;
        out.egoBrake = (flags & FLAG_BRAKE) != 0;
        out.vKph = vKph;
        out.vcKph = vcKph;
        out.limKph = limKph;
        out.steerDeg = Float.isNaN(steerDeg) ? 0f : steerDeg;
        out.seq = seq;
        out.tsSec = ts;
        out.rxUptimeMs = rxUptimeMs;

        // 144B road geometry: l[0..3](40*i16) + e[0..1](20*i16) + p(10*i16) + lp[0..3](4*u8)
        for (int li = 0; li < 4; li++) {
            for (int k = 0; k < GRID_N; k++) out.laneY[li][k] = bb.getShort() * 0.01f;
        }
        for (int ei = 0; ei < 2; ei++) {
            for (int k = 0; k < GRID_N; k++) out.edgeY[ei][k] = bb.getShort() * 0.01f;
        }
        for (int k = 0; k < GRID_N; k++) out.pathY[k] = bb.getShort() * 0.01f;
        for (int li = 0; li < 4; li++) out.laneProb[li] = (bb.get() & 0xFF) / 255f;

        // Objects (16B each)
        int useObj = Math.min(nObj, MAX_OBJS);
        out.nObj = useObj;
        for (int i = 0; i < nObj; i++) {
            int id = bb.getShort() & 0xFFFF;
            int cls = bb.get() & 0xFF;
            int oFlags = bb.get() & 0xFF;
            float x = bb.getShort() * 0.01f;
            float y = bb.getShort() * 0.01f;
            float yaw = bb.getShort() * 0.001f;
            float w = (bb.getShort() & 0xFFFF) * 0.01f;
            float l = (bb.get() & 0xFF) * 0.1f;
            bb.get(); // reserved
            float v = bb.get() * 0.5f;
            bb.get(); // reserved
            if (i < MAX_OBJS) {
                RvObject o = out.objs[i];
                o.id = id;
                o.cls = cls;
                o.x = x;
                o.y = y;
                o.yaw = yaw;
                o.w = w;
                o.l = l;
                o.v = v;
                o.brk = (oFlags & 0x01) != 0;
                o.lead = (oFlags & 0x02) != 0;
                o.src = (oFlags >> 2) & 0x07;
                o.alpha = 1f;
            }
        }

        // Floor arrows (8B each)
        int useArr = Math.min(nArr, MAX_ARROWS);
        out.nArr = useArr;
        for (int i = 0; i < nArr; i++) {
            float x = bb.getShort() * 0.01f;
            float y = bb.getShort() * 0.01f;
            int kind = bb.get() & 0xFF;
            int rec = bb.get() & 0xFF;
            float yaw = bb.getShort() * 0.001f;
            if (i < MAX_ARROWS) {
                RvArrow a = out.arrs[i];
                a.x = x;
                a.y = y;
                a.kind = kind;
                a.rec = rec != 0;
                a.yaw = yaw;
                a.src = SRC_NAVI;
            }
        }

        // Traffic signals (8B each)
        int useSig = Math.min(nSig, MAX_SIGS);
        out.nSig = useSig;
        for (int i = 0; i < nSig; i++) {
            float x = bb.getShort() * 0.01f;
            float y = bb.getShort() * 0.01f;
            int st = bb.get() & 0xFF;
            int rem = bb.get() & 0xFF;
            int src = bb.get() & 0xFF;
            bb.get(); // reserved
            if (i < MAX_SIGS) {
                RvSignal sg = out.sigs[i];
                sg.x = x;
                sg.y = y;
                sg.state = st;
                sg.remainS = rem;
                sg.src = src;
            }
        }

        // Stop lines (2B each)
        int useStop = Math.min(nStop, MAX_STOPS);
        out.nStop = useStop;
        for (int i = 0; i < nStop; i++) {
            float sx = bb.getShort() * 0.01f;
            if (i < MAX_STOPS) out.stops[i] = sx;
        }

        // Optional 16B EGO_EXT trailer
        if ((flags & FLAG_EGO_EXT) != 0 && bb.remaining() >= 16) {
            RvEgoExt ex = out.egoExt;
            ex.lampBits = bb.getShort() & 0xFFFF;
            ex.gearCode = bb.get() & 0xFF;
            int lw = bb.get() & 0xFF;
            ex.lightSw = lw & 0x03;
            ex.wiper = (lw >> 2) & 0x07;
            ex.steerPressed = (lw & 0x20) != 0;
            ex.standstill = (lw & 0x40) != 0;
            ex.charging = (lw & 0x80) != 0;
            int ch = bb.get() & 0xFF;
            ex.autoHold = (ch & 0x01) != 0;
            ex.epb = (ch & 0x02) != 0;
            ex.bsmLeft = (ch & 0x04) != 0;
            ex.bsmRight = (ch & 0x08) != 0;
            ex.beltUnlatched = (ch & 0x10) != 0;
            ex.gasPressed = (ch & 0x20) != 0;
            ex.brakePressed = (ch & 0x40) != 0;
            ex.regenBraking = (ch & 0x80) != 0;
            ex.doorMask = bb.get() & 0x7F;
            int cr = bb.get() & 0xFF;
            ex.cruiseGap = cr & 0x07;
            ex.regenLevel = (cr >> 3) & 0x07;
            int socRaw = bb.get() & 0xFF;
            ex.socPct = (socRaw == 255) ? Float.NaN : (socRaw * 0.5f);
            ex.accelMs2 = bb.getShort() * 0.01f;
            int kwRaw = bb.getShort();
            ex.hvKw = (kwRaw == -32768) ? Float.NaN : (kwRaw * 0.1f);
            for (int i = 0; i < 4; i++) ex.tpmsPsi[i] = bb.get() & 0xFF;
            out.hasEgoExt = true;
        } else {
            out.hasEgoExt = false;
        }
        return true;
    }

    public static boolean decodeJson(String jsonText, long rxUptimeMs, RvFrame out) {
        if (jsonText == null || out == null || jsonText.isEmpty()) return false;
        try {
            JSONObject j = new JSONObject(jsonText);
            if (!"reality_view".equals(j.optString("type"))) return false;
            out.ver = j.optInt("ver", 1);
            out.jetson = j.optInt("jetson", 0) != 0;
            out.seq = j.optLong("seq", 0L);
            out.tsSec = j.optDouble("ts", 0.0);
            out.rxUptimeMs = rxUptimeMs;

            JSONObject ego = j.optJSONObject("ego");
            out.hasEgoExt = false;
            if (ego != null) {
                out.vKph = (float) ego.optDouble("v", 0.0);
                out.vcKph = (float) ego.optDouble("vc", 0.0);
                out.steerDeg = (float) ego.optDouble("st", 0.0);
                out.egoBrake = ego.optInt("brk", 0) != 0;
                out.active = ego.optInt("act", 0) != 0;
                out.limKph = ego.optInt("lim", 0);
                out.flags = (out.jetson ? FLAG_JETSON : 0)
                        | (out.active ? FLAG_ACTIVE : 0)
                        | (out.egoBrake ? FLAG_BRAKE : 0);

                if (ego.has("lamps") || ego.has("g") || ego.has("soc")) {
                    RvEgoExt ex = out.egoExt;
                    ex.lampBits = ego.optInt("lamps", 0);
                    ex.lightSw = ego.optInt("lsw", 0);
                    ex.gearCode = parseGearChar(ego.optString("g", "U"));
                    ex.cruiseGap = ego.optInt("gap", 0);
                    ex.autoHold = ego.optInt("hold", 0) != 0;
                    ex.epb = ego.optInt("epb", 0) != 0;
                    int bsm = ego.optInt("bsm", 0);
                    ex.bsmLeft = (bsm & 1) != 0;
                    ex.bsmRight = (bsm & 2) != 0;
                    ex.doorMask = ego.optInt("door", 0) & 0x7F;
                    ex.beltUnlatched = ego.optInt("belt", 0) != 0;
                    ex.wiper = ego.optInt("wip", 0);
                    ex.gasPressed = ego.optInt("gp", 0) != 0;
                    ex.brakePressed = ego.optInt("bp", 0) != 0;
                    ex.regenBraking = ego.optInt("rb", 0) != 0;
                    ex.steerPressed = ego.optInt("sp", 0) != 0;
                    ex.standstill = ego.optInt("ss", 0) != 0;
                    ex.charging = ego.optInt("chg", 0) != 0;
                    ex.accelMs2 = (float) ego.optDouble("a", 0.0);
                    ex.socPct = ego.isNull("soc") ? Float.NaN : (float) ego.optDouble("soc", Float.NaN);
                    ex.hvKw = ego.isNull("kw") ? Float.NaN : (float) ego.optDouble("kw", Float.NaN);
                    ex.regenLevel = ego.optInt("rgn", 0);
                    JSONArray tp = ego.optJSONArray("tpms");
                    for (int i = 0; i < 4; i++) {
                        ex.tpmsPsi[i] = (tp != null && i < tp.length() && !tp.isNull(i))
                                ? Math.round((float) tp.optDouble(i, 0.0)) : 0;
                    }
                    out.hasEgoExt = true;
                    out.flags |= FLAG_EGO_EXT;
                }
            }

            JSONObject road = j.optJSONObject("road");
            if (road != null) {
                JSONArray ls = road.optJSONArray("l");
                for (int li = 0; li < 4; li++) {
                    JSONArray arr = (ls != null) ? ls.optJSONArray(li) : null;
                    for (int k = 0; k < GRID_N; k++) {
                        out.laneY[li][k] = (arr != null && k < arr.length()) ? (float) arr.optDouble(k, 0.0) : 0f;
                    }
                }
                JSONArray lps = road.optJSONArray("lp");
                for (int li = 0; li < 4; li++) {
                    out.laneProb[li] = (lps != null && li < lps.length()) ? (float) lps.optDouble(li, 0.0) : 0f;
                }
                JSONArray es = road.optJSONArray("e");
                for (int ei = 0; ei < 2; ei++) {
                    JSONArray arr = (es != null) ? es.optJSONArray(ei) : null;
                    for (int k = 0; k < GRID_N; k++) {
                        out.edgeY[ei][k] = (arr != null && k < arr.length()) ? (float) arr.optDouble(k, 0.0) : 0f;
                    }
                }
                JSONArray ps = road.optJSONArray("p");
                for (int k = 0; k < GRID_N; k++) {
                    out.pathY[k] = (ps != null && k < ps.length()) ? (float) ps.optDouble(k, 0.0) : 0f;
                }
            }

            JSONArray os = j.optJSONArray("o");
            out.nObj = (os != null) ? Math.min(os.length(), MAX_OBJS) : 0;
            for (int i = 0; i < out.nObj; i++) {
                JSONObject jo = os.getJSONObject(i);
                RvObject o = out.objs[i];
                o.id = jo.optInt("id", i + 1);
                o.cls = jo.optInt("cls", CLS_CAR);
                o.x = (float) jo.optDouble("x", 0.0);
                o.y = (float) jo.optDouble("y", 0.0);
                o.yaw = (float) jo.optDouble("yaw", 0.0);
                o.v = (float) jo.optDouble("v", 0.0);
                o.w = (float) jo.optDouble("w", 1.86);
                o.l = (float) jo.optDouble("l", 4.45);
                o.brk = jo.optInt("brk", 0) != 0;
                o.lead = jo.optInt("lead", 0) != 0;
                o.src = parseSrcCode(jo.optString("src", "R"));
                o.alpha = 1f;
            }

            JSONArray ars = j.optJSONArray("ar");
            out.nArr = (ars != null) ? Math.min(ars.length(), MAX_ARROWS) : 0;
            for (int i = 0; i < out.nArr; i++) {
                JSONObject ja = ars.getJSONObject(i);
                RvArrow a = out.arrs[i];
                a.x = (float) ja.optDouble("x", 0.0);
                a.y = (float) ja.optDouble("y", 0.0);
                a.kind = ja.optInt("t", 0);
                a.rec = ja.optInt("rec", 0) != 0;
                a.yaw = (float) ja.optDouble("yaw", 0.0);
                a.src = parseSrcCode(ja.optString("src", "N"));
            }

            JSONArray sgs = j.optJSONArray("sg");
            out.nSig = (sgs != null) ? Math.min(sgs.length(), MAX_SIGS) : 0;
            for (int i = 0; i < out.nSig; i++) {
                JSONObject js = sgs.getJSONObject(i);
                RvSignal sg = out.sigs[i];
                sg.x = (float) js.optDouble("x", 0.0);
                sg.y = (float) js.optDouble("y", 0.0);
                sg.state = js.optInt("st", 0);
                sg.remainS = js.optInt("rem", 0);
                sg.src = parseSrcCode(js.optString("src", "N"));
            }

            JSONArray sls = j.optJSONArray("sl");
            out.nStop = (sls != null) ? Math.min(sls.length(), MAX_STOPS) : 0;
            for (int i = 0; i < out.nStop; i++) {
                out.stops[i] = (float) sls.optDouble(i, 0.0);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Linearly evaluates lane/edge/path Y at forward distance x (m) along X_GRID. */
    public static float evalGridY(float[] gridY, float x) {
        if (x <= X_GRID[0]) return gridY[0];
        int last = GRID_N - 1;
        if (x >= X_GRID[last]) {
            float dx = X_GRID[last] - X_GRID[last - 1];
            float slope = (gridY[last] - gridY[last - 1]) / dx;
            return gridY[last] + slope * (x - X_GRID[last]);
        }
        for (int i = 0; i < last; i++) {
            float x0 = X_GRID[i], x1 = X_GRID[i + 1];
            if (x <= x1) {
                float t = (x - x0) / (x1 - x0);
                return gridY[i] + (gridY[i + 1] - gridY[i]) * t;
            }
        }
        return gridY[last];
    }

    public static float wrapPi(float rad) {
        while (rad > (float) Math.PI) rad -= (float) (2.0 * Math.PI);
        while (rad < -(float) Math.PI) rad += (float) (2.0 * Math.PI);
        return rad;
    }

    /**
     * Synthesizes smooth animated demo frames modeled after the 3 real-drive Niro EV samples:
     * 0 = intersection stop (left curve, arrows, red light 14s, stop line 26m, bus & cars)
     * 1 = lane change + oncoming traffic (right blinker, yaw~pi, +1.65m trajectory)
     * 2 = multilane + pedestrian + BSM alerts
     */
    public static void buildDemoFrame(double tSec, int scenario, RvFrame out) {
        int sc = ((scenario % 3) + 3) % 3;
        out.ver = 1;
        out.jetson = (sc == 0);
        out.active = true;
        out.hasEgoExt = true;
        out.seq = (long) (tSec * 20.0);
        out.tsSec = tSec;

        float curve;
        float pathShift = 0f;
        if (sc == 0) {
            curve = -0.0033f;
            out.vKph = 45f;
            out.vcKph = 60f;
            out.limKph = 60;
            out.steerDeg = 7.5f;
            out.egoBrake = true;
        } else if (sc == 1) {
            curve = 0.0005f;
            pathShift = 0.9f + 0.7f * (float) Math.sin(tSec * 0.6);
            out.vKph = 52f;
            out.vcKph = 80f;
            out.limKph = 80;
            out.steerDeg = -14.5f;
            out.egoBrake = false;
        } else {
            curve = -0.0008f;
            out.vKph = 62f;
            out.vcKph = 70f;
            out.limKph = 70;
            out.steerDeg = -2.4f;
            out.egoBrake = false;
        }
        out.flags = (out.jetson ? FLAG_JETSON : 0) | FLAG_ACTIVE
                | (out.egoBrake ? FLAG_BRAKE : 0) | FLAG_EGO_EXT;

        float[] baseL = {-4.75f, -1.55f, 1.75f, 5.05f};
        float[] probs = (sc == 1) ? new float[]{0.35f, 0.72f, 0.70f, 0.25f} : new float[]{0.82f, 0.97f, 0.93f, 0.42f};
        for (int k = 0; k < GRID_N; k++) {
            float x = X_GRID[k];
            float c = 0.5f * curve * x * x;
            for (int li = 0; li < 4; li++) out.laneY[li][k] = baseL[li] + c;
            out.edgeY[0][k] = (sc == 1 ? -10.2f : -8.2f) + c;
            out.edgeY[1][k] = 6.2f + c;
            float lc = (sc == 1) ? (pathShift * Math.min(1f, x / 35f)) : 0f;
            out.pathY[k] = c + lc;
        }
        System.arraycopy(probs, 0, out.laneProb, 0, 4);

        RvEgoExt ex = out.egoExt;
        boolean blinkTick = ((int) (tSec * 2.5) & 1) == 0;
        ex.lampBits = LAMP_HEAD_LOW | LAMP_TAIL | LAMP_AUTO_SW | LAMP_AUTO_DARK
                | (out.egoBrake ? LAMP_BRAKE : 0)
                | (sc == 1 ? (LAMP_HEAD_HIGH | LAMP_RIGHT_BLINKER | (blinkTick ? LAMP_RIGHT_ON : 0)) : 0)
                | (sc == 2 ? LAMP_FOG_FRONT : 0);
        ex.gearCode = 4;
        ex.lightSw = 3;
        ex.bsmLeft = (sc == 2);
        ex.bsmRight = (sc == 2);
        ex.socPct = 78.0f;
        ex.hvKw = (sc == 0) ? -6.2f : (sc == 1 ? 15.3f : 34.8f);
        ex.regenLevel = 3;
        ex.tpmsPsi[0] = 40; ex.tpmsPsi[1] = 39; ex.tpmsPsi[2] = 40; ex.tpmsPsi[3] = 35;

        if (sc == 0) {
            float osc = (float) Math.sin(tSec * 0.5);
            out.nObj = 6;
            setObj(out.objs[0], 33, CLS_CAR, 12.2f + osc * 1.1f, evalGridY(out.pathY, 12.2f), curve * 12.2f, 10.5f, 1.86f, 4.45f, true, true, SRC_FUSION);
            setObj(out.objs[1], 49, CLS_BUS, 23.5f + osc * 2.0f, evalGridY(out.laneY[0], 23.5f) + 1.55f, curve * 23.5f, 9.8f, 2.42f, 9.20f, true, false, SRC_JETSON);
            setObj(out.objs[2], 12, CLS_SUV, 8.2f, evalGridY(out.laneY[2], 8.2f) + 1.65f, curve * 8.2f, 11.2f, 2.02f, 4.55f, false, false, SRC_FUSION);
            setObj(out.objs[3], 18, CLS_CAR, 28.0f, evalGridY(out.laneY[3], 28.0f) - 1.5f, curve * 28.0f, 10.2f, 1.86f, 4.45f, true, false, SRC_RADAR);
            setObj(out.objs[4], 24, CLS_TRUCK, 39.0f, evalGridY(out.laneY[3], 39.0f) - 1.4f, curve * 39.0f, 9.0f, 2.28f, 6.80f, false, false, SRC_JETSON);
            setObj(out.objs[5], 77, CLS_CONE, 15.5f, evalGridY(out.edgeY[1], 15.5f) - 0.6f, 0f, 0f, 0.45f, 0.45f, false, false, SRC_JETSON);

            float stopX = 25.0f;
            out.nArr = 3;
            setArr(out.arrs[0], 14.0f, evalGridY(out.laneY[0], 14.0f) + 1.55f, ARR_LEFT, false, curve * 14f);
            setArr(out.arrs[1], 14.0f, evalGridY(out.pathY, 14.0f), ARR_STRAIGHT, true, curve * 14f);
            setArr(out.arrs[2], 14.0f, evalGridY(out.laneY[2], 14.0f) + 1.60f, ARR_STRAIGHT_RIGHT, false, curve * 14f);

            out.nSig = 1;
            int rem = Math.max(1, 16 - ((int) tSec % 16));
            int st = rem > 5 ? SIG_RED : (rem > 2 ? SIG_STRAIGHT_LEFT : SIG_GREEN);
            out.sigs[0].x = 31.0f;
            out.sigs[0].y = evalGridY(out.pathY, 31.0f) + 4.9f;
            out.sigs[0].state = st;
            out.sigs[0].remainS = rem;
            out.sigs[0].src = SRC_NAVI;

            out.nStop = 1;
            out.stops[0] = stopX;
        } else if (sc == 1) {
            float mv = (float) ((tSec * 9.0) % 44.0);
            out.nObj = 5;
            setObj(out.objs[0], 33, CLS_CAR, 13.5f, evalGridY(out.pathY, 13.5f), 0.06f, 11.7f, 1.86f, 4.45f, false, true, SRC_FUSION);
            setObj(out.objs[1], 114, CLS_CAR, 36f - mv * 0.85f, -7.2f, 3.09f, -6.2f, 1.86f, 4.45f, false, false, SRC_RADAR);
            setObj(out.objs[2], 101, CLS_SUV, 48f - mv * 0.85f, -7.3f, 3.02f, -6.0f, 2.02f, 4.55f, false, false, SRC_RADAR);
            setObj(out.objs[3], 103, CLS_CAR, 26f - (mv % 28f), -7.4f, 3.05f, -6.4f, 1.86f, 4.45f, false, false, SRC_CAM);
            setObj(out.objs[4], 107, CLS_MOTO, 19.0f, 3.5f, 0.04f, 12.1f, 0.72f, 1.90f, false, false, SRC_CAM);
            out.nArr = 0;
            out.nSig = 0;
            out.nStop = 0;
        } else {
            float bob = (float) Math.sin(tSec * 0.8) * 1.4f;
            out.nObj = 6;
            setObj(out.objs[0], 37, CLS_CAR, 18.0f + bob, 0.18f, 0.02f, 11.6f, 1.86f, 4.45f, false, true, SRC_FUSION);
            setObj(out.objs[1], 2, CLS_SUV, 12.2f, 3.35f, 0.05f, 10.2f, 2.02f, 4.55f, false, false, SRC_FUSION);
            setObj(out.objs[2], 33, CLS_CAR, 21.0f, -3.20f, 0.01f, 11.8f, 1.86f, 4.45f, false, false, SRC_FUSION);
            setObj(out.objs[3], 31, CLS_BUS, 33.5f, 3.40f, -0.02f, 10.5f, 2.42f, 9.20f, false, false, SRC_FUSION);
            setObj(out.objs[4], 32, CLS_PED, 23.0f, -6.2f, -0.03f, 0.6f, 0.55f, 0.55f, false, false, SRC_CAM);
            setObj(out.objs[5], 38, CLS_PED, 25.0f, -6.9f, 0.05f, 0.4f, 0.55f, 0.55f, false, false, SRC_CAM);
            out.nArr = 1;
            setArr(out.arrs[0], 12.0f, 0f, ARR_DIAMOND, false, 0f);
            out.nSig = 0;
            out.nStop = 0;
        }
    }

    private static void setObj(RvObject o, int id, int cls, float x, float y, float yaw, float v,
                               float w, float l, boolean brk, boolean lead, int src) {
        o.id = id; o.cls = cls; o.x = x; o.y = y; o.yaw = yaw; o.v = v;
        o.w = w; o.l = l; o.brk = brk; o.lead = lead; o.src = src; o.alpha = 1f;
    }

    private static void setArr(RvArrow a, float x, float y, int kind, boolean rec, float yaw) {
        a.x = x; a.y = y; a.kind = kind; a.rec = rec; a.yaw = yaw; a.src = SRC_NAVI;
    }
}
