package com.hkg.huddisplay;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.opengl.Matrix;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Direct GPU-accelerated 1920x720 Tesla HUD renderer matching TurzxFrameRenderer.TeslaHud v1.5.16
 * with 60 FPS exponential smoothing and zero reflection overhead.
 */
public final class HudRenderer {

    public static final float HUD_W = 1920f;
    public static final float HUD_H = 720f;

    private static final float EGO_CAR_W = 114f, EGO_CAR_H = 123f, EGO_MARGIN = 12f;
    private static final float EGO_IMG_W = EGO_CAR_W + 2f * EGO_MARGIN;
    private static final float EGO_IMG_H = EGO_CAR_H + 2f * EGO_MARGIN;
    private static final float EGO_PITCH_DEG = 8f, EGO_LEN_M = 4.3f;
    private static final float PARK_W = 1440f, PARK_H = 880f;
    private static final float PARK_TRANS_SEC = 1.05f;
    private static final float OPEN_RGB_R = 0.2f;
    private static final int OPEN_RGB = 0xFFA630;
    private static final int TT_OFF = 0xFF45484F, TT_PBRAKE = 0xFFFF4D4D, TT_MIL = 0xFFF5A623;
    private static final float[][] DOOR_GEO = {
            {1.16f, 1.08f, -1f}, {1.16f, 1.08f, 1f}, {0.06f, 0.98f, -1f}, {0.06f, 0.98f, 1f}
    };

    private static final class Field {
        float x, y, size, maxW, unitSize, gap;
        boolean bold, unitBold;
        int color, unitColor;
        char align = 'L';
        String unit = "";
    }

    private static final class Layout {
        final Map<String, Field> fields = new HashMap<>();
        final Map<String, float[]> rects = new HashMap<>();
        final Map<String, Float> sizes = new HashMap<>();

        float[] rect(String k) {
            return rects.get(k);
        }
    }

    private static final class NavSprite {
        final String asset;
        final float pitch, w, h, ax, ay, ppm;
        Bitmap bmp, lamp;
        boolean tried;

        NavSprite(String asset, float pitch, float w, float h, float ax, float ay, float ppm) {
            this.asset = asset;
            this.pitch = pitch;
            this.w = w;
            this.h = h;
            this.ax = ax;
            this.ay = ay;
            this.ppm = ppm;
        }
    }

    private final AssetManager assets;
    private boolean initialized = false;
    private boolean assetsOk = false;

    private Layout layoutEv, layoutIce, curL;
    private Bitmap baseEv, baseIce, activeDark, baseEvLight, baseIceLight, activeLight, curBase, curActive;
    private Bitmap egoOff, egoTail, egoBrake, leadCar, parkCar;
    private Bitmap topHead, topTail;
    private Bitmap parkCache;
    private Canvas parkCanvas;
    private String parkKey = "";
    private int parkCacheW = 0, parkCacheH = 0;

    private NavSprite[][] navSets;
    private NavSprite navEgo, navTop;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pShade = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBmp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint pAdd = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pIcon = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStatus = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Paint pTintEgo, pTintLead, pTintOther, pLamp, pLampHead;
    private Paint pTintEgoLight, pTintLeadLight, pTintOtherLight, pLampLight, pLampHeadLight;
    private Paint pPubBold, pPubMed, pSysBold, pSysMed;

    private final RectF rf = new RectF();
    private final Rect rs = new Rect();
    private final Rect rd = new Rect();
    private final Path path = new Path();

    private boolean lineShadersBuilt = false;
    private boolean lineShadersLight = false;
    private final LinearGradient[] lineShaders = new LinearGradient[3];
    private LinearGradient roadShader;
    private final float[] roadXs = new float[25];
    private LinearGradient apShader;
    private int apShaderRgb = -1, apShaderA0 = -1;
    private float apShaderTopY = -1f;
    private RadialGradient shadowUnitDark, shadowUnitLight;

    private boolean lightTheme = false;
    private boolean lastStandby = false;
    private boolean lastIceMode = false;
    private long lastNs = 0L;
    private float phase = 0f;
    private float smoothSpeed = 0f;
    private float smoothSteer = 0f;
    private float smoothCurve = 0f;
    private float smoothCamCurve = 0f;
    private float curEffCurve = 0f;
    private float curChaseYawDeg = 0f;
    private float smoothLeadDist = 0f;
    private float smoothLeadY = 0f;
    private float smoothLeadAccel = 0f;
    private boolean prevHasLead = false;
    private float leadCoastSec = 0f;
    private float leadAlpha = 0f;
    private boolean leadBrakeOn = false;
    private int leadNavIdx = -1;
    private int leadPitchIdx = -1;
    private final TrafficTracker trafficTracker = new TrafficTracker(3.5f);
    private final TrafficTracker.Track[] visTracks = new TrafficTracker.Track[16];
    private int trafficMode = HudState.TRAFFIC_CLEAN;
    private final IntersectionTracker intersectionTracker = new IntersectionTracker();
    private final IntersectionTracker.VirtualIntersection[] visIntersections = new IntersectionTracker.VirtualIntersection[IntersectionTracker.MAX_VISIBLE];
    private int visIntersectionCount = 0;
    private float[] navPitches = null;

    // Smoothed Comma modelV2 road geometry state (0 = fixed fallback, 1 = live modelV2)
    private float modelRoadBlend = 0f;
    private boolean modelSmoothInit = false;
    private final float[] smoothPathY = new float[ModelRoadGeometry.NUM_STATIONS];
    private final float[][] smoothLaneY = new float[ModelRoadGeometry.NUM_LANES][ModelRoadGeometry.NUM_STATIONS];
    private final float[] smoothLaneProb = new float[ModelRoadGeometry.NUM_LANES];
    private final float[][] smoothEdgeY = new float[ModelRoadGeometry.NUM_EDGES][ModelRoadGeometry.NUM_STATIONS];
    private final float[] smoothEdgeConf = new float[ModelRoadGeometry.NUM_EDGES];

    public void setTrafficMode(int mode) {
        this.trafficMode = (mode == HudState.TRAFFIC_WIDE) ? HudState.TRAFFIC_WIDE : HudState.TRAFFIC_CLEAN;
    }
    private float smoothKw = 0f;
    private float smoothRpm = 0f;
    private boolean smoothInit = false;
    private final float[] doorAnim = new float[6];
    private final float[] doorEased = new float[6];
    private float curDoorBlink = 0f;
    private final float[][] doorPlaced = new float[6][4];
    private boolean lastTbtActive = false;
    private float lastTbtX0, lastTbtY0, lastTbtX1, lastTbtY1;
    private float parkHeadAnim = 0f;
    private float parkBrakeAnim = 0f;
    private float parkFade = 0f;
    private boolean parkAnimInit = false;
    private float blinkerCycleSec = 0f;
    private boolean prevAnyBlinker = false;
    private float turnLeftAnim = 0f, turnRightAnim = 0f;
    private float blindLeftFade = 0f, blindRightFade = 0f;
    private float blindLeftDanger = 0f, blindRightDanger = 0f;
    private float blindLeftAnim = 0f, blindRightAnim = 0f;
    private float pdwCamBlend = 0f;
    private static final float PDW_TOP_OVERVIEW_DIST = 12.6f;
    private float pdwFocusX = 0f, pdwFocusZ = 0f, pdwFocusDist = PDW_TOP_OVERVIEW_DIST;
    private final float[] pdwFocusTmp = new float[3];
    private float curPdwPulse = 0f;
    private float rccaLeftAnim = 0f, rccaRightAnim = 0f;
    private volatile boolean forceParkView = false;
    private volatile String availableUpdateVer = "";

    public void setAvailableUpdateVersion(String ver) {
        this.availableUpdateVer = ver != null ? ver.trim() : "";
    }

    private final Object camLock = new Object();
    private static final float ORBIT_AUTO_RESET_SEC = 5.0f;
    private float parkYawDeg = 0f, parkPitchDeg = 0f, parkZoom = 1f;
    private float driveYawDeg = 0f, drivePitchDeg = 0f, driveZoom = 1f;
    private boolean driveResetting = false;
    private boolean driveAutoReturnArmed = false;
    private boolean parkAutoReturnArmed = false;
    private boolean orbitTouchActive = false;
    private float camOrbitIdleSec = 99f, driveOrbitIdleSec = 99f, camSimTimeSec = 0f;
    private boolean lastParkedState = false;
    private int prevDoorFocusMask = -1;
    private boolean doorFocusActive = false;
    private boolean doorFocusSuppressed = false;
    private float doorFocusParkYaw = 0f, doorFocusParkPitch = 0f, doorFocusParkZoom = 1f;

    private static final float[] DOOR_CAM_YAW   = {-114f, 114f, -64f, 64f, -18f, -168f};
    private static final float[] DOOR_CAM_PITCH = {  23f,  23f,  23f, 23f,  24f,   28f};
    private static final float[] DOOR_CAM_ZOOM  = {0.92f, 0.92f, 0.92f, 0.92f, 0.94f, 0.91f};
    private final float[] camViewMat = new float[16];
    private final float[] camProjMat = new float[16];
    private final float[] camVpMat = new float[16];
    private float camEyeX, camEyeY, camEyeZ, camProjScaleX;
    private final float[][] clipIn = new float[6][3];
    private final float[][] clipOut = new float[6][3];

    private static final int RIBBON_MAX_PTS = 2400;
    private static final float[] PATH_LAT_X = {-1.72f, -1.46f, -1.10f, 0.0f, 1.10f, 1.46f, 1.72f};
    private static final float[] PATH_LAT_A = {0.00f, 0.30f, 0.86f, 1.00f, 0.86f, 0.30f, 0.00f};
    private static final float[] PATH_LAT_C = {0.00f, 0.15f, 0.55f, 1.00f, 0.55f, 0.15f, 0.00f};
    private static final float[] PATH_BASE_S = {-24f, -15f, -8f, -3f, 0f, 3f, 7f, 12f, 18f, 25f, 33f, 42f, 52f, 66f, 82f};
    private final float[] ribbonVerts = new float[RIBBON_MAX_PTS * 2];
    private final int[] ribbonColors = new int[RIBBON_MAX_PTS];
    private final float[][] rClipIn = new float[6][5];
    private final float[][] rClipOut = new float[6][5];
    private final float[] pathS = new float[32];

    private static float wrapDeg180(float deg) {
        return ((deg + 180f) % 360f + 360f) % 360f - 180f;
    }

    public void setOrbitTouchActive(boolean active) {
        synchronized (camLock) {
            orbitTouchActive = active;
            if (!active) {
                if (driveAutoReturnArmed) driveOrbitIdleSec = 0f;
                if (parkAutoReturnArmed) camOrbitIdleSec = 0f;
            }
        }
    }

    public void addOrbitDelta(boolean parked, float dYawDeg, float dPitchDeg) {
        synchronized (camLock) {
            if (parked) {
                parkYawDeg = wrapDeg180(parkYawDeg + dYawDeg);
                parkPitchDeg = Math.max(-20f, Math.min(36f, parkPitchDeg + dPitchDeg));
                camOrbitIdleSec = 0f;
                parkAutoReturnArmed = true;
                doorFocusActive = false;
                doorFocusSuppressed = true;
            } else {
                driveResetting = false;
                driveYawDeg = wrapDeg180(driveYawDeg + dYawDeg);
                drivePitchDeg = Math.max(-2.5f, Math.min(56f, drivePitchDeg + dPitchDeg));
                driveOrbitIdleSec = 0f;
                driveAutoReturnArmed = true;
            }
        }
    }

    public void multiplyOrbitZoom(boolean parked, float scaleFactor) {
        if (scaleFactor <= 0.01f) return;
        synchronized (camLock) {
            if (parked) {
                parkZoom = Math.max(0.72f, Math.min(1.45f, parkZoom / scaleFactor));
                camOrbitIdleSec = 0f;
                parkAutoReturnArmed = true;
                doorFocusActive = false;
                doorFocusSuppressed = true;
            } else {
                driveResetting = false;
                driveZoom = Math.max(0.55f, Math.min(1.50f, driveZoom / scaleFactor));
                driveOrbitIdleSec = 0f;
                driveAutoReturnArmed = true;
            }
        }
    }

    public void setOrbitAngles(boolean parked, float yawDeg, float pitchDeg) {
        synchronized (camLock) {
            if (parked) {
                parkYawDeg = wrapDeg180(yawDeg);
                parkPitchDeg = Math.max(-20f, Math.min(36f, pitchDeg));
                parkZoom = 1f;
                camOrbitIdleSec = 0f;
                parkAutoReturnArmed = false;
                doorFocusActive = false;
                doorFocusSuppressed = (Math.abs(parkYawDeg) > 0.1f || Math.abs(parkPitchDeg) > 0.1f);
            } else {
                driveResetting = false;
                driveAutoReturnArmed = false;
                driveOrbitIdleSec = 0f;
                driveYawDeg = wrapDeg180(yawDeg);
                drivePitchDeg = Math.max(-2.5f, Math.min(56f, pitchDeg));
                driveZoom = 1f;
            }
        }
    }

    private void computeDoorFocusTarget(int doorMask) {
        float sumSin = 0f, sumCos = 0f, sumPitch = 0f, sumZoom = 0f;
        int cnt = 0;
        for (int i = 0; i < 6; i++) {
            if ((doorMask & (1 << i)) != 0) {
                double rad = Math.toRadians(DOOR_CAM_YAW[i]);
                sumSin += (float) Math.sin(rad);
                sumCos += (float) Math.cos(rad);
                sumPitch += DOOR_CAM_PITCH[i];
                sumZoom += DOOR_CAM_ZOOM[i];
                cnt++;
            }
        }
        if (cnt == 0) {
            doorFocusParkYaw = 0f;
            doorFocusParkPitch = 0f;
            doorFocusParkZoom = 1f;
            return;
        }
        float mag = (float) Math.hypot(sumSin, sumCos) / cnt;
        if (mag >= 0.48f) {
            float tgtWorldYaw = (float) Math.toDegrees(Math.atan2(sumSin, sumCos));
            doorFocusParkYaw = wrapDeg180(tgtWorldYaw + 146.0f);
            doorFocusParkPitch = Math.max(-20f, Math.min(36f, (sumPitch / cnt) - 27.0f));
            doorFocusParkZoom = Math.max(0.72f, Math.min(1.45f, sumZoom / cnt));
        } else {
            // Opposite-side or all-doors open: elevated 3/4 overview showing both sides + hood + trunk
            doorFocusParkYaw = 0f;
            doorFocusParkPitch = 17.0f;
            doorFocusParkZoom = 1.08f;
        }
    }

    private static float pdwZoneWeight(int lvl) {
        if (lvl >= 3) return 5.0f;
        if (lvl == 2) return 2.4f;
        if (lvl == 1) return 1.0f;
        return 0f;
    }

    private static void computePdwTopFocus(HudState s, float[] outXZD) {
        if (s == null) {
            outXZD[0] = 0f;
            outXZD[1] = 0f;
            outXZD[2] = PDW_TOP_OVERVIEW_DIST;
            return;
        }
        float sumW = 0f, sumWX = 0f, sumWZ = 0f;
        int[] lvls = {s.pdwFl, s.pdwFc, s.pdwFr, s.pdwRl, s.pdwRc, s.pdwRr};
        float[] zx = {-0.95f, 0.0f, 0.95f, -0.95f, 0.0f, 0.95f};
        float[] zz = {-2.05f, -2.20f, -2.05f, 2.05f, 2.20f, 2.05f};
        for (int i = 0; i < 6; i++) {
            float w = pdwZoneWeight(lvls[i]);
            if (w > 0f) {
                sumW += w;
                sumWX += w * zx[i];
                sumWZ += w * zz[i];
            }
        }
        if (s.rccaLeft) {
            sumW += 5.5f;
            sumWX += 5.5f * -1.65f;
            sumWZ += 5.5f * 2.35f;
        }
        if (s.rccaRight) {
            sumW += 5.5f;
            sumWX += 5.5f * 1.65f;
            sumWZ += 5.5f * 2.35f;
        }
        int fMax = Math.max(s.pdwFl, Math.max(s.pdwFc, s.pdwFr));
        int rMax = Math.max(s.pdwRl, Math.max(s.pdwRc, s.pdwRr));
        boolean hasFront = fMax > 0;
        boolean hasRear = rMax > 0 || s.rccaLeft || s.rccaRight;
        int effMax = (s.rccaLeft || s.rccaRight) ? 3 : Math.max(fMax, rMax);

        if (sumW <= 0f) {
            outXZD[0] = 0f;
            outXZD[1] = 0f;
            outXZD[2] = PDW_TOP_OVERVIEW_DIST;
            return;
        }
        float wx = sumWX / sumW;
        float wz = sumWZ / sumW;
        if (hasFront && hasRear) {
            outXZD[0] = Math.max(-0.60f, Math.min(0.60f, wx * 0.50f));
            outXZD[1] = Math.max(-0.35f, Math.min(0.35f, wz * 0.25f));
            outXZD[2] = (effMax >= 3) ? 10.8f : 11.4f;
        } else {
            outXZD[0] = Math.max(-1.25f, Math.min(1.25f, wx * 0.72f));
            outXZD[1] = (wz >= 0f)
                    ? Math.max(0f, Math.min(1.72f, wz * 0.78f))
                    : Math.max(-1.52f, Math.min(0f, wz * 0.72f));
            if (effMax >= 3) outXZD[2] = (s.rccaLeft || s.rccaRight) ? 7.2f : 6.5f;
            else if (effMax == 2) outXZD[2] = 7.6f;
            else outXZD[2] = 9.0f;
        }
    }

    public void resetDriveOrbit() {
        synchronized (camLock) {
            driveResetting = true;
            driveAutoReturnArmed = false;
        }
    }

    public boolean isDriveOrbitActive() {
        synchronized (camLock) {
            return !lastParkedState && (Math.abs(driveYawDeg) > 1.5f
                    || Math.abs(drivePitchDeg) > 1.5f || Math.abs(driveZoom - 1f) > 0.04f);
        }
    }

    public boolean isLastParked() {
        synchronized (camLock) {
            return lastParkedState;
        }
    }

    public boolean isLastStandby() {
        return lastStandby;
    }

    public boolean toggleForceParkView() {
        forceParkView = !forceParkView;
        return forceParkView;
    }

    public boolean isForceParkView() {
        return forceParkView;
    }

    public boolean isInTpmsRect(float nx, float ny) {
        if (curL == null) return false;
        float[] vz = curL.rect("viz");
        float[] tr = curL.rect("tpms");
        float vx = vz != null ? vz[0] : 16f, vy = vz != null ? vz[1] : 16f;
        float vw = vz != null ? vz[2] : 864f, vh = vz != null ? vz[3] : 576f;
        float tx = tr != null ? tr[0] : 679.8f, ty = tr != null ? tr[1] : 450.0f;
        float tw = tr != null ? tr[2] : 184.3f, th = tr != null ? tr[3] : 126.0f;
        float x = vx + nx * vw;
        float y = vy + ny * vh;
        return x >= tx - 6f && x <= tx + tw + 6f && y >= ty - 6f && y <= ty + th + 6f;
    }

    public HudRenderer(AssetManager assets) {
        this.assets = assets;
    }

    private void ensureInit() {
        if (initialized) return;
        initialized = true;

        pFill.setStyle(Paint.Style.FILL);
        pShade.setStyle(Paint.Style.FILL);
        pStroke.setStyle(Paint.Style.STROKE);
        pAdd.setStyle(Paint.Style.FILL);
        pAdd.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        pIcon.setStyle(Paint.Style.STROKE);
        pIcon.setStrokeCap(Paint.Cap.ROUND);
        pIcon.setStrokeJoin(Paint.Join.ROUND);

        Typeface pubBold = loadTypeface("PublicSans-Bold.ttf", Typeface.DEFAULT_BOLD);
        Typeface pubMed = loadTypeface("PublicSans-Medium.ttf", Typeface.SANS_SERIF);
        pPubBold = makeTextPaint(pubBold, true);
        pPubMed = makeTextPaint(pubMed, false);
        pSysBold = makeTextPaint(Typeface.DEFAULT_BOLD, true);
        pSysMed = makeTextPaint(Typeface.DEFAULT, false);

        pTintEgo = makeTintPaint(236, 239, 244, 1.12f);
        pTintLead = makeTintPaint(214, 219, 227, 1.08f);
        pTintOther = makeTintPaint(150, 156, 166, 0.92f);
        pLamp = makeLampPaint(0xFFFF2638, true);
        pLampHead = makeLampPaint(0xFFE1EEFF, true);

        pTintEgoLight = makeTintPaint(210, 218, 232, 0.88f);
        pTintLeadLight = makeTintPaint(168, 178, 194, 0.82f);
        pTintOtherLight = makeTintPaint(132, 142, 158, 0.72f);
        pLampLight = makeLampPaint(0xFFE11D48, false);
        pLampHeadLight = makeLampPaint(0xFF2563EB, false);

        layoutEv = parseLayout(readAssetText("design_tesla/tesla_layout_123.txt"));
        layoutIce = parseLayout(readAssetText("design_tesla/tesla_layout_ice_123.txt"));
        baseEv = loadAssetBitmap("design_tesla/tesla_base_720.png");
        baseIce = loadAssetBitmap("design_tesla/tesla_base_ice_720.png");
        activeDark = loadAssetBitmap("design_tesla/tesla_active_720.png");
        egoOff = loadAssetBitmap("design_tesla/tesla_ego_off.png");
        egoTail = loadAssetBitmap("design_tesla/tesla_ego_tail.png");
        egoBrake = loadAssetBitmap("design_tesla/tesla_ego_brake.png");
        leadCar = loadAssetBitmap("design_tesla/tesla_lead.png");
        parkCar = loadAssetBitmap("design_tesla/tesla_park.png");

        parseNavMeta(readAssetText("design_tesla/navdy_meta.txt"));
        assetsOk = (layoutEv != null && baseEv != null && activeDark != null);
    }

    public void render(Canvas c, int viewW, int viewH, HudState s, int themePref, int ptPref,
                       boolean standbyOnScreenOff, boolean showStatusPill, double fps, boolean demoMode) {
        renderBase(c, viewW, viewH, s, themePref, ptPref, standbyOnScreenOff, false, 0, demoMode, null);
        renderOverlays(c, viewW, viewH, s, fps, demoMode, showStatusPill, false, null);
    }

    public boolean renderBase(Canvas c, int viewW, int viewH, HudState s, int themePref, int ptPref,
                              boolean standbyOnScreenOff, boolean external3dCar, int bodyColorId,
                              boolean demoMode, Car3dState out3dState) {
        boolean active = stepSimulation(s, themePref, ptPref, standbyOnScreenOff, external3dCar, bodyColorId, demoMode, out3dState);
        renderDashboardOnly(c, viewW, viewH, s);
        if (active && curL != null) {
            float[] vz = curL.rect("viz");
            if (vz != null) {
                int sc = c.save();
                c.scale(viewW / HUD_W, viewH / HUD_H);
                int scVz = c.save();
                path.reset();
                rf.set(vz[0], vz[1], vz[0] + vz[2], vz[1] + vz[3]);
                float rad = vz.length > 4 ? vz[4] : 28f;
                path.addRoundRect(rf, rad, rad, Path.Direction.CW);
                c.clipPath(path);
                drawVizBgContent(c, s, vz, external3dCar);
                c.restoreToCount(scVz);
                c.restoreToCount(sc);
            }
        }
        return active;
    }

    public boolean isLightThemeActive() {
        return lightTheme;
    }

    public boolean isIceModeActive() {
        return lastIceMode;
    }

    public boolean isParkTransitioning() {
        return parkFade > 0.001f && parkFade < 0.999f;
    }

    public boolean stepSimulation(HudState s, int themePref, int ptPref, boolean standbyOnScreenOff,
                                  boolean external3dCar, int bodyColorId, boolean demoMode, Car3dState out3dState) {
        return stepSimulation(0L, s, themePref, ptPref, standbyOnScreenOff, external3dCar, bodyColorId, demoMode, out3dState);
    }

    public boolean stepSimulation(long frameTimeNanos, HudState s, int themePref, int ptPref,
                                  boolean standbyOnScreenOff, boolean external3dCar, int bodyColorId,
                                  boolean demoMode, Car3dState out3dState) {
        ensureInit();
        if (!assetsOk) {
            lastStandby = true;
            if (out3dState != null) out3dState.visible = false;
            return false;
        }

        long nowNs = frameTimeNanos > 0L ? frameTimeNanos : System.nanoTime();
        float dt = (lastNs == 0L) ? 0.016f : Math.min(0.1f, Math.max(0.001f, (nowNs - lastNs) / 1e9f));
        lastNs = nowNs;

        if (standbyOnScreenOff && s.screenOff) {
            lastStandby = true;
            smoothCamCurve = 0f;
            intersectionTracker.reset();
            visIntersectionCount = 0;
            if (out3dState != null) out3dState.visible = false;
            return false;
        }
        lastStandby = false;

        if (!smoothInit) {
            smoothInit = true;
            smoothSpeed = s.speedKph;
            smoothSteer = s.steerDeg;
            smoothCurve = s.curveC2;
            smoothLeadDist = s.leadDistM;
            smoothLeadY = s.leadYRightM;
            smoothLeadAccel = s.leadAccelMps2;
            prevHasLead = s.hasLead && s.leadDistM > 0.5f;
            leadAlpha = prevHasLead ? 1f : 0f;
            leadCoastSec = 0f;
            leadBrakeOn = prevHasLead && s.leadAccelMps2 < -1.6f;
            smoothKw = (float) s.totalKw;
            smoothRpm = Math.max(0, s.rpm);
        } else {
            float aFast = 1f - (float) Math.exp(-dt * 14f);
            float aMed = 1f - (float) Math.exp(-dt * 9f);
            smoothSpeed += (s.speedKph - smoothSpeed) * aFast;
            smoothSteer += (s.steerDeg - smoothSteer) * aFast;
            smoothCurve += (s.curveC2 - smoothCurve) * aMed;
            if (s.hasLead && s.leadDistM > 0.5f) {
                if (!prevHasLead || Math.abs(s.leadDistM - smoothLeadDist) > 15f) {
                    smoothLeadDist = s.leadDistM;
                    smoothLeadY = s.leadYRightM;
                    smoothLeadAccel = s.leadAccelMps2;
                } else {
                    float aLeadD = 1f - (float) Math.exp(-dt * 8.0f);
                    float aLeadY = 1f - (float) Math.exp(-dt * 5.5f);
                    float aLeadA = 1f - (float) Math.exp(-dt * 6.0f);
                    smoothLeadDist += (s.leadDistM - smoothLeadDist) * aLeadD;
                    float ldy = s.leadYRightM - smoothLeadY;
                    if (Math.abs(ldy) > 0.08f) {
                        smoothLeadY += Math.signum(ldy) * (Math.abs(ldy) - 0.04f) * aLeadY;
                    }
                    smoothLeadAccel += (s.leadAccelMps2 - smoothLeadAccel) * aLeadA;
                }
                if (smoothLeadAccel < -1.6f) leadBrakeOn = true;
                else if (smoothLeadAccel > -0.9f) leadBrakeOn = false;
                leadCoastSec = 0f;
                leadAlpha = Math.min(1f, leadAlpha + dt / 0.22f);
                prevHasLead = true;
            } else {
                leadCoastSec += dt;
                if (leadCoastSec > 0.25f) {
                    leadAlpha = Math.max(0f, leadAlpha - dt / 0.22f);
                }
                if (leadAlpha <= 0.005f) {
                    prevHasLead = false;
                    leadNavIdx = -1;
                    leadPitchIdx = -1;
                }
            }
            smoothKw += ((float) s.totalKw - smoothKw) * aMed;
            if (s.rpm >= 0) smoothRpm += (s.rpm - smoothRpm) * aMed;
        }
        String gearNow = (s.gearPos != null && !s.gearPos.isEmpty()) ? s.gearPos : "D";
        boolean parkedNow = "P".equals(gearNow) || forceParkView;
        long wallNowMs = System.currentTimeMillis();
        if (parkedNow) {
            trafficTracker.reset();
            intersectionTracker.reset();
            visIntersectionCount = 0;
            prevHasLead = false;
            leadAlpha = 0f;
            leadCoastSec = 0f;
            leadNavIdx = -1;
            leadPitchIdx = -1;
            modelRoadBlend = 0f;
            modelSmoothInit = false;
            smoothCamCurve = 0f;
        } else {
            trafficTracker.update(
                    dt,
                    wallNowMs,
                    Math.max(0, Math.round(smoothSpeed)),
                    gearNow,
                    leadAlpha > 0.01f && smoothLeadDist > 0.5f,
                    smoothLeadDist,
                    smoothLeadY,
                    s.trafficLeads,
                    s.trafficMs,
                    s.commaConnected || s.commaDirectConnected,
                    trafficMode
            );
            boolean hasModel = s.modelValid && (wallNowMs - s.modelMs) < 1500L;
            if (hasModel) {
                modelRoadBlend = Math.min(1f, modelRoadBlend + dt / 0.45f);
                float aGeom = 1f - (float) Math.exp(-dt * 8.5f);
                float aProb = 1f - (float) Math.exp(-dt * 5.0f);
                if (!modelSmoothInit) {
                    modelSmoothInit = true;
                    if (s.modelPathValid) {
                        System.arraycopy(s.modelPathY, 0, smoothPathY, 0, ModelRoadGeometry.NUM_STATIONS);
                    } else {
                        for (int si = 0; si < ModelRoadGeometry.NUM_STATIONS; si++) {
                            float x = ModelRoadGeometry.STATIONS_X[si];
                            smoothPathY[si] = 0.5f * curEffCurve * x * x;
                        }
                    }
                    for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                        if (s.modelLaneValid[li]) {
                            System.arraycopy(s.modelLaneY[li], 0, smoothLaneY[li], 0, ModelRoadGeometry.NUM_STATIONS);
                            smoothLaneProb[li] = s.modelLaneProb[li];
                        } else {
                            smoothLaneProb[li] = 0f;
                        }
                    }
                    for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                        if (s.modelEdgeValid[ei]) {
                            System.arraycopy(s.modelEdgeY[ei], 0, smoothEdgeY[ei], 0, ModelRoadGeometry.NUM_STATIONS);
                            smoothEdgeConf[ei] = ModelRoadGeometry.edgeConfidenceFromStd(s.modelEdgeStd[ei]);
                        } else {
                            smoothEdgeConf[ei] = 0f;
                        }
                    }
                } else {
                    if (s.modelPathValid) {
                        for (int si = 0; si < ModelRoadGeometry.NUM_STATIONS; si++) {
                            smoothPathY[si] += (s.modelPathY[si] - smoothPathY[si]) * aGeom;
                        }
                    }
                    for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                        float tgtP = s.modelLaneValid[li] ? s.modelLaneProb[li] : 0f;
                        boolean snapGeo = s.modelLaneValid[li] && smoothLaneProb[li] < 0.05f;
                        if (s.modelLaneValid[li]) {
                            for (int si = 0; si < ModelRoadGeometry.NUM_STATIONS; si++) {
                                if (snapGeo) smoothLaneY[li][si] = s.modelLaneY[li][si];
                                else smoothLaneY[li][si] += (s.modelLaneY[li][si] - smoothLaneY[li][si]) * aGeom;
                            }
                        }
                        smoothLaneProb[li] += (tgtP - smoothLaneProb[li]) * aProb;
                    }
                    for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                        float tgtC = s.modelEdgeValid[ei] ? ModelRoadGeometry.edgeConfidenceFromStd(s.modelEdgeStd[ei]) : 0f;
                        boolean snapGeo = s.modelEdgeValid[ei] && smoothEdgeConf[ei] < 0.05f;
                        if (s.modelEdgeValid[ei]) {
                            for (int si = 0; si < ModelRoadGeometry.NUM_STATIONS; si++) {
                                if (snapGeo) smoothEdgeY[ei][si] = s.modelEdgeY[ei][si];
                                else smoothEdgeY[ei][si] += (s.modelEdgeY[ei][si] - smoothEdgeY[ei][si]) * aGeom;
                            }
                        }
                        smoothEdgeConf[ei] += (tgtC - smoothEdgeConf[ei]) * aProb;
                    }
                }
            } else {
                modelRoadBlend = Math.max(0f, modelRoadBlend - dt / 0.65f);
                if (modelRoadBlend <= 0.001f) {
                    modelSmoothInit = false;
                }
            }
            int maxPdwSim = Math.max(Math.max(s.pdwFl, Math.max(s.pdwFc, s.pdwFr)),
                    Math.max(s.pdwRl, Math.max(s.pdwRc, s.pdwRr)));
            boolean pdwHideNow = pdwCamBlend > 0.15f || s.pdwActive || "R".equals(gearNow)
                    || maxPdwSim > 0 || s.rccaLeft || s.rccaRight;
            intersectionTracker.update(
                    dt,
                    wallNowMs,
                    Math.max(0, Math.round(smoothSpeed)),
                    gearNow,
                    false,
                    pdwHideNow,
                    s.tbtDistM,
                    s.resolveTbtTurnKind(),
                    s.tbtSideMask,
                    s.ehStubs,
                    s.ehMs
            );
            visIntersectionCount = intersectionTracker.getVisible(visIntersections);
        }
        if (!parkAnimInit) {
            parkAnimInit = true;
            for (int i = 0; i < 6; i++) {
                doorAnim[i] = s.doors[i] ? 1f : 0f;
                doorEased[i] = doorAnim[i];
            }
            parkHeadAnim = s.headLamp ? 1f : 0f;
            parkBrakeAnim = s.brakeLamp ? 1f : 0f;
            parkFade = parkedNow ? 1f : 0f;
        } else {
            float doorStep = dt / 0.38f;
            float lampStep = dt / 0.28f;
            float parkStep = dt / PARK_TRANS_SEC;
            for (int i = 0; i < 6; i++) {
                float tgt = s.doors[i] ? 1f : 0f;
                float cur = doorAnim[i];
                if (cur < tgt) cur = Math.min(tgt, cur + doorStep);
                else if (cur > tgt) cur = Math.max(tgt, cur - doorStep);
                doorAnim[i] = cur;
                doorEased[i] = cur * cur * (3f - 2f * cur);
            }
            float hTgt = s.headLamp ? 1f : 0f;
            if (parkHeadAnim < hTgt) parkHeadAnim = Math.min(hTgt, parkHeadAnim + lampStep);
            else if (parkHeadAnim > hTgt) parkHeadAnim = Math.max(hTgt, parkHeadAnim - lampStep);
            float bTgt = s.brakeLamp ? 1f : 0f;
            if (parkBrakeAnim < bTgt) parkBrakeAnim = Math.min(bTgt, parkBrakeAnim + lampStep);
            else if (parkBrakeAnim > bTgt) parkBrakeAnim = Math.max(bTgt, parkBrakeAnim - lampStep);
            float pTgt = parkedNow ? 1f : 0f;
            if (parkFade < pTgt) parkFade = Math.min(pTgt, parkFade + parkStep);
            else if (parkFade > pTgt) parkFade = Math.max(pTgt, parkFade - parkStep);
        }

        boolean anyBlinker = s.leftBlinker || s.rightBlinker;
        if (anyBlinker) {
            if (!prevAnyBlinker) blinkerCycleSec = 0f;
            else blinkerCycleSec = (blinkerCycleSec + dt) % 0.72f;
        } else {
            blinkerCycleSec = 0f;
        }
        prevAnyBlinker = anyBlinker;
        boolean flashOn = anyBlinker && (blinkerCycleSec < 0.37f);
        float turnRise = dt / 0.045f;
        float turnFall = dt / 0.065f;
        float tLTgt = (s.leftBlinker && flashOn) ? 1f : 0f;
        if (turnLeftAnim < tLTgt) turnLeftAnim = Math.min(tLTgt, turnLeftAnim + turnRise);
        else if (turnLeftAnim > tLTgt) turnLeftAnim = Math.max(tLTgt, turnLeftAnim - turnFall);
        float tRTgt = (s.rightBlinker && flashOn) ? 1f : 0f;
        if (turnRightAnim < tRTgt) turnRightAnim = Math.min(tRTgt, turnRightAnim + turnRise);
        else if (turnRightAnim > tRTgt) turnRightAnim = Math.max(tRTgt, turnRightAnim - turnFall);

        boolean bsdAllowed = !"P".equals(gearNow);
        boolean bsdL = bsdAllowed && s.leftBlindspot;
        boolean bsdR = bsdAllowed && s.rightBlindspot;
        float bsdUp = dt / 0.16f;
        float bsdDown = dt / 0.24f;
        if (blindLeftFade < (bsdL ? 1f : 0f)) blindLeftFade = Math.min(1f, blindLeftFade + bsdUp);
        else if (blindLeftFade > (bsdL ? 1f : 0f)) blindLeftFade = Math.max(0f, blindLeftFade - bsdDown);
        if (blindRightFade < (bsdR ? 1f : 0f)) blindRightFade = Math.min(1f, blindRightFade + bsdUp);
        else if (blindRightFade > (bsdR ? 1f : 0f)) blindRightFade = Math.max(0f, blindRightFade - bsdDown);
        float dngStep = dt / 0.10f;
        float dLTgt = (bsdL && s.leftBlinker) ? 1f : 0f;
        if (blindLeftDanger < dLTgt) blindLeftDanger = Math.min(dLTgt, blindLeftDanger + dngStep);
        else if (blindLeftDanger > dLTgt) blindLeftDanger = Math.max(dLTgt, blindLeftDanger - dngStep);
        float dRTgt = (bsdR && s.rightBlinker) ? 1f : 0f;
        if (blindRightDanger < dRTgt) blindRightDanger = Math.min(dRTgt, blindRightDanger + dngStep);
        else if (blindRightDanger > dRTgt) blindRightDanger = Math.max(dRTgt, blindRightDanger - dngStep);

        float speedSign = "R".equals(gearNow) ? -1f : 1f;
        phase = ((phase + speedSign * (Math.max(0f, smoothSpeed) / 3.6f) * dt) % 7000f + 7000f) % 7000f;

        boolean light = s.isLightTheme(themePref);
        lightTheme = light;
        boolean iceMode = s.isIceMode(ptPref);
        lastIceMode = iceMode;
        curL = (iceMode && layoutIce != null && !layoutIce.fields.isEmpty()) ? layoutIce : layoutEv;

        if (light) {
            if (iceMode) {
                if (baseIceLight == null && baseIce != null) baseIceLight = deriveLightBitmap(baseIce, false, curL);
            } else {
                if (baseEvLight == null && baseEv != null) baseEvLight = deriveLightBitmap(baseEv, false, layoutEv);
            }
            if (activeLight == null && activeDark != null) activeLight = deriveLightBitmap(activeDark, true, layoutEv);
            curBase = (iceMode && baseIceLight != null) ? baseIceLight
                    : (baseEvLight != null ? baseEvLight : ((iceMode && baseIce != null) ? baseIce : baseEv));
            curActive = activeLight != null ? activeLight : activeDark;
        } else {
            curBase = (iceMode && baseIce != null) ? baseIce : baseEv;
            curActive = activeDark;
        }

        String gear = (s.gearPos != null && !s.gearPos.isEmpty()) ? s.gearPos : "D";
        boolean parked = "P".equals(gear) || forceParkView;

        float baseRoadCurve = Math.max(-0.0040f, Math.min(0.0040f, smoothCurve));
        float roadCurveNow = baseRoadCurve;
        if (modelSmoothInit && modelRoadBlend > 0.005f) {
            float dynRoadCurve = ModelRoadGeometry.estimateRoadCurvature(
                    smoothLaneY, smoothLaneProb, smoothEdgeY, smoothEdgeConf, smoothPathY, s.modelPathValid);
            dynRoadCurve = Math.max(-0.0040f, Math.min(0.0040f, dynRoadCurve));
            roadCurveNow = baseRoadCurve + (dynRoadCurve - baseRoadCurve) * modelRoadBlend;
        }
        curEffCurve = roadCurveNow;

        boolean chaseActive = !parked && !"R".equals(gear);
        float absCurve = Math.abs(roadCurveNow);
        float camCurveGoal = (!chaseActive || absCurve <= 0.00010f)
                ? 0f
                : Math.signum(roadCurveNow) * (absCurve - 0.00010f);
        float aCam = 1f - (float) Math.exp(-dt * 3.2f);
        smoothCamCurve += (camCurveGoal - smoothCamCurve) * aCam;
        if (!chaseActive && Math.abs(smoothCamCurve) < 1e-5f) smoothCamCurve = 0f;
        curChaseYawDeg = chaseActive
                ? (float) (9.0 * Math.tanh((smoothCamCurve / 0.0016f) * 0.85))
                : 0f;

        float pb = parkFade * parkFade * parkFade * (parkFade * (parkFade * 6f - 15f) + 10f);
        synchronized (camLock) {
            camSimTimeSec += dt;
            if (!orbitTouchActive) {
                camOrbitIdleSec = Math.min(99f, camOrbitIdleSec + dt);
                driveOrbitIdleSec = Math.min(99f, driveOrbitIdleSec + dt);
            }
            int doorMask = 0;
            for (int i = 0; i < 6; i++) {
                if (s.doors[i]) doorMask |= (1 << i);
            }
            if (prevDoorFocusMask < 0) {
                prevDoorFocusMask = doorMask;
                if (doorMask != 0 && parked) {
                    computeDoorFocusTarget(doorMask);
                    doorFocusActive = true;
                }
            } else if (doorMask != prevDoorFocusMask) {
                prevDoorFocusMask = doorMask;
                doorFocusSuppressed = false;
                parkAutoReturnArmed = false;
                if (doorMask == 0) {
                    doorFocusParkYaw = 0f;
                    doorFocusParkPitch = 0f;
                    doorFocusParkZoom = 1f;
                    doorFocusActive = true;
                } else {
                    computeDoorFocusTarget(doorMask);
                    doorFocusActive = true;
                }
            } else if (!lastParkedState && parked && doorMask != 0 && !doorFocusSuppressed) {
                computeDoorFocusTarget(doorMask);
                doorFocusActive = true;
            }
            if (parkAutoReturnArmed && !orbitTouchActive && camOrbitIdleSec >= ORBIT_AUTO_RESET_SEC) {
                parkAutoReturnArmed = false;
                doorFocusSuppressed = false;
                computeDoorFocusTarget(doorMask);
                doorFocusActive = true;
            }
            if (doorFocusActive && !doorFocusSuppressed) {
                float k = 1f - (float) Math.exp(-dt * 4.8f);
                float dYaw = wrapDeg180(doorFocusParkYaw - parkYawDeg);
                parkYawDeg = wrapDeg180(parkYawDeg + dYaw * k);
                parkPitchDeg = Math.max(-20f, Math.min(36f, parkPitchDeg + (doorFocusParkPitch - parkPitchDeg) * k));
                parkZoom = Math.max(0.72f, Math.min(1.45f, parkZoom + (doorFocusParkZoom - parkZoom) * k));
                if (Math.abs(dYaw) < 0.15f && Math.abs(doorFocusParkPitch - parkPitchDeg) < 0.15f
                        && Math.abs(doorFocusParkZoom - parkZoom) < 0.005f) {
                    parkYawDeg = doorFocusParkYaw;
                    parkPitchDeg = doorFocusParkPitch;
                    parkZoom = doorFocusParkZoom;
                    doorFocusActive = false;
                }
            }
            lastParkedState = parked;
            float doorHz = parked ? 1.55f : 2.25f;
            float rawB = 0.5f + 0.5f * (float) Math.sin(camSimTimeSec * Math.PI * 2.0 * doorHz);
            float bt = Math.max(0f, Math.min(1f, (rawB - 0.18f) / 0.64f));
            curDoorBlink = bt * bt * (3f - 2f * bt);
            float bsdCalm = 0.65f + 0.35f * (0.5f + 0.5f * (float) Math.sin(camSimTimeSec * Math.PI * 2.0 * 1.55));
            float rawUrg = 0.5f + 0.5f * (float) Math.sin(camSimTimeSec * Math.PI * 2.0 * 3.4);
            float ut = Math.max(0f, Math.min(1f, (rawUrg - 0.15f) / 0.70f));
            float bsdUrg = 0.25f + 0.75f * (ut * ut * (3f - 2f * ut));
            blindLeftAnim = blindLeftFade * (bsdCalm + (bsdUrg - bsdCalm) * blindLeftDanger);
            blindRightAnim = blindRightFade * (bsdCalm + (bsdUrg - bsdCalm) * blindRightDanger);

            int maxPdw = Math.max(Math.max(s.pdwFl, Math.max(s.pdwFc, s.pdwFr)),
                    Math.max(s.pdwRl, Math.max(s.pdwRc, s.pdwRr)));
            boolean pdwEngage = !parked && (s.pdwActive || "R".equals(gear) || maxPdw > 0 || s.rccaLeft || s.rccaRight);
            float pdwStep = dt / 0.65f;
            if (pdwEngage) pdwCamBlend = Math.min(1f, pdwCamBlend + pdwStep);
            else pdwCamBlend = Math.max(0f, pdwCamBlend - pdwStep);
            float pe = pdwCamBlend * pdwCamBlend * pdwCamBlend * (pdwCamBlend * (pdwCamBlend * 6f - 15f) + 10f);

            if (pdwEngage || pdwCamBlend > 0.001f) {
                computePdwTopFocus(s, pdwFocusTmp);
                float kFocus = 1f - (float) Math.exp(-dt * 4.6f);
                pdwFocusX += (pdwFocusTmp[0] - pdwFocusX) * kFocus;
                pdwFocusZ += (pdwFocusTmp[1] - pdwFocusZ) * kFocus;
                pdwFocusDist += (pdwFocusTmp[2] - pdwFocusDist) * kFocus;
            } else {
                pdwFocusX = 0f;
                pdwFocusZ = 0f;
                pdwFocusDist = PDW_TOP_OVERVIEW_DIST;
            }

            float rawPdwP = 0.5f + 0.5f * (float) Math.sin(camSimTimeSec * Math.PI * 2.0 * 3.6);
            float ptNorm = Math.max(0f, Math.min(1f, (rawPdwP - 0.14f) / 0.72f));
            curPdwPulse = ptNorm * ptNorm * (3f - 2f * ptNorm);

            float rccaUp = dt / 0.14f;
            float rccaDown = dt / 0.22f;
            boolean rccaLOn = !parked && s.rccaLeft;
            boolean rccaROn = !parked && s.rccaRight;
            if (rccaLeftAnim < (rccaLOn ? 1f : 0f)) rccaLeftAnim = Math.min(1f, rccaLeftAnim + rccaUp);
            else if (rccaLeftAnim > (rccaLOn ? 1f : 0f)) rccaLeftAnim = Math.max(0f, rccaLeftAnim - rccaDown);
            if (rccaRightAnim < (rccaROn ? 1f : 0f)) rccaRightAnim = Math.min(1f, rccaRightAnim + rccaUp);
            else if (rccaRightAnim > (rccaROn ? 1f : 0f)) rccaRightAnim = Math.max(0f, rccaRightAnim - rccaDown);

            if (driveAutoReturnArmed && !orbitTouchActive && driveOrbitIdleSec >= ORBIT_AUTO_RESET_SEC) {
                driveAutoReturnArmed = false;
                driveResetting = true;
            }
            if (driveResetting) {
                float dec = (float) Math.exp(-dt * 5.2f);
                driveYawDeg *= dec;
                drivePitchDeg *= dec;
                driveZoom = 1f + (driveZoom - 1f) * dec;
                if (Math.abs(driveYawDeg) < 0.15f && Math.abs(drivePitchDeg) < 0.15f && Math.abs(driveZoom - 1f) < 0.005f) {
                    driveYawDeg = 0f;
                    drivePitchDeg = 0f;
                    driveZoom = 1f;
                    driveResetting = false;
                }
            }

            float omRaw = Math.min(1f, (float) Math.hypot(driveYawDeg / 35f, drivePitchDeg / 18f));
            float om = omRaw * omRaw * (3f - 2f * omRaw);
            float pdwW = pe * (1f - om);
            float curvePanX = 0.45f * (curChaseYawDeg / 9.0f) * (1f - pdwW);
            float dTgtX = (-0.24f + curvePanX) * (1f - om);
            float dTgtY = 3.10f + (0.65f - 3.10f) * om;
            float dTgtZ = 0.0f;
            float birdExtra = Math.max(0f, drivePitchDeg - 18f) * 0.22f;
            float dDist = (float) (23.0 * Math.pow((12.5 + birdExtra) / 23.0, om)) * driveZoom;
            float dYawDeg = wrapDeg180(driveYawDeg - curChaseYawDeg * (1f - om * 0.7f));
            float dPitchDeg = 3.60f + drivePitchDeg;
            float dFov = 20.0f + (32.0f - 20.0f) * om;

            if (pdwW > 0.001f) {
                dTgtX = dTgtX + (pdwFocusX - dTgtX) * pdwW;
                dTgtY = dTgtY + (0.20f - dTgtY) * pdwW;
                dTgtZ = dTgtZ + (pdwFocusZ - dTgtZ) * pdwW;
                float pdwDistGoal = Math.max(4.8f, pdwFocusDist * driveZoom);
                dDist = (float) (dDist * Math.pow(pdwDistGoal / Math.max(1f, dDist), pdwW));
                dYawDeg = wrapDeg180(dYawDeg + wrapDeg180(driveYawDeg - dYawDeg) * pdwW);
                float topPitch = Math.min(86.0f, 83.0f + drivePitchDeg * 0.25f);
                dPitchDeg = dPitchDeg + (topPitch - dPitchDeg) * pdwW;
                dFov = dFov + (34.0f - dFov) * pdwW;
            }

            float demoSway = (demoMode && doorMask == 0 && !doorFocusActive
                    && !parkAutoReturnArmed && !orbitTouchActive && camOrbitIdleSec > 3.5f)
                    ? (float) Math.sin(camSimTimeSec * 0.55) * 14f
                    : 0f;
            float pTgtX = -0.14f, pTgtY = 0.44f, pTgtZ = 0.02f;
            float pDist = 6.35f * parkZoom;
            float pYawDeg = wrapDeg180(-146.0f + parkYawDeg + demoSway);
            float pPitchDeg = 27.0f + parkPitchDeg;
            float pFov = 34.0f;

            float tgtX = dTgtX + (pTgtX - dTgtX) * pb;
            float tgtY = dTgtY + (pTgtY - dTgtY) * pb;
            float tgtZ = dTgtZ + (pTgtZ - dTgtZ) * pb;
            float yawDelta = wrapDeg180(pYawDeg - dYawDeg);
            double yawRad = Math.toRadians(dYawDeg + yawDelta * pb);
            double pitchRad = Math.toRadians(dPitchDeg + (pPitchDeg - dPitchDeg) * pb);
            float dist = (float) (dDist * Math.pow(pDist / dDist, pb));
            camEyeX = tgtX + (float) (dist * Math.cos(pitchRad) * Math.sin(yawRad));
            camEyeY = tgtY + (float) (dist * Math.sin(pitchRad));
            camEyeZ = tgtZ + (float) (dist * Math.cos(pitchRad) * Math.cos(yawRad));
            float fov = dFov + (pFov - dFov) * pb;

            Matrix.setLookAtM(camViewMat, 0, camEyeX, camEyeY, camEyeZ, tgtX, tgtY, tgtZ, 0f, 1f, 0f);
            Matrix.perspectiveM(camProjMat, 0, fov, 864f / 576f, 0.8f, 220f);
            Matrix.multiplyMM(camVpMat, 0, camProjMat, 0, camViewMat, 0);
            camProjScaleX = camProjMat[0];

            if (out3dState != null) {
                System.arraycopy(camVpMat, 0, out3dState.vpMat, 0, 16);
                out3dState.eyeX = camEyeX;
                out3dState.eyeY = camEyeY;
                out3dState.eyeZ = camEyeZ;
                out3dState.parkBlend = pb;
                out3dState.hasSharedCamera = true;
            }
        }

        if (out3dState != null) {
            out3dState.speedKph = smoothSpeed;
            out3dState.steerDeg = smoothSteer;
            out3dState.curveC2 = curEffCurve;
            out3dState.chaseYawDeg = curChaseYawDeg;
            out3dState.parked = parked;
            out3dState.reverse = "R".equals(gear);
            out3dState.lightTheme = light;
            out3dState.headAnim = parkHeadAnim * parkHeadAnim * (3f - 2f * parkHeadAnim);
            out3dState.brakeAnim = parkBrakeAnim * parkBrakeAnim * (3f - 2f * parkBrakeAnim);
            out3dState.turnLeftAnim = turnLeftAnim;
            out3dState.turnRightAnim = turnRightAnim;
            out3dState.blindLeftAnim = blindLeftAnim;
            out3dState.blindRightAnim = blindRightAnim;
            out3dState.blindLeftDanger = blindLeftDanger;
            out3dState.blindRightDanger = blindRightDanger;
            boolean pdwArmed = !parked && (s.pdwActive || "R".equals(gear));
            out3dState.pdwActive = pdwArmed;
            out3dState.pdwLevel[0] = parked ? 0f : s.pdwFl;
            out3dState.pdwLevel[1] = parked ? 0f : s.pdwFc;
            out3dState.pdwLevel[2] = parked ? 0f : s.pdwFr;
            out3dState.pdwLevel[3] = parked ? 0f : s.pdwRl;
            out3dState.pdwLevel[4] = parked ? 0f : s.pdwRc;
            out3dState.pdwLevel[5] = parked ? 0f : s.pdwRr;
            out3dState.pdwPulse = curPdwPulse;
            out3dState.rccaLeftAnim = rccaLeftAnim;
            out3dState.rccaRightAnim = rccaRightAnim;
            System.arraycopy(doorEased, 0, out3dState.doorEased, 0, 6);
            out3dState.doorBlink = curDoorBlink;
            out3dState.bodyColorId = bodyColorId;
            out3dState.demoMode = demoMode;
            out3dState.visible = external3dCar;
            out3dState.frameTimeNanos = nowNs;
        }
        return true;
    }

    public int computeDashboardHash(HudState s) {
        if (s == null) return 0;
        int h = 17;
        h = 31 * h + (lastStandby ? 1 : 0);
        h = 31 * h + (lightTheme ? 1 : 0);
        h = 31 * h + (lastIceMode ? 1 : 0);
        if (lastIceMode) {
            h = 31 * h + s.fuelPct;
            h = 31 * h + s.iceDteKm;
            h = 31 * h + Math.round(smoothRpm / 50f);
            h = 31 * h + s.coolantC;
            h = 31 * h + (int) Math.round(s.odoKm);
            h = 31 * h + (int) Math.round(s.tripKm * 10.0);
        } else {
            h = 31 * h + (int) Math.round(s.socPct * 10.0);
            h = 31 * h + s.dteKm;
            h = 31 * h + Math.round(smoothKw * 5f);
            h = 31 * h + (int) Math.round(s.remainKwh * 10.0);
            h = 31 * h + (int) Math.round(s.battTempC * 2.0);
        }
        h = 31 * h + (s.mediaTitle != null ? s.mediaTitle.hashCode() : 0);
        h = 31 * h + (s.mediaArtist != null ? s.mediaArtist.hashCode() : 0);
        h = 31 * h + s.mediaPosSec + 31 * s.mediaDurSec + (s.mediaPlaying ? 1 : 0);
        h = 31 * h + (s.hasAlbumArt ? 1 : 0);
        h = 31 * h + s.albumArtSeq;
        h = 31 * h + System.identityHashCode(s.albumArt);
        h = 31 * h + s.hvacBlowerStep + 16 * s.hvacBlowerMode;
        h = 31 * h + (s.hvacAc ? 1 : 0) + (s.hvacAuto ? 2 : 0) + (s.hvacHeat ? 4 : 0)
                + (s.hvacFrontDefog ? 8 : 0) + (s.hvacRearDefog ? 16 : 0) + (s.hvacRecirc ? 32 : 0);
        h = 31 * h + (int) Math.round(s.hvacDrTempC * 2.0)
                + 100 * (int) Math.round(s.inCarTempC * 2.0)
                + 10000 * (int) Math.round(s.outdoorTempC * 2.0);
        return h;
    }

    public void renderDashboardOnly(Canvas c, int viewW, int viewH, HudState s) {
        ensureInit();
        if (viewW <= 0 || viewH <= 0) return;
        if (!assetsOk) {
            c.drawColor(0xFF0A0B0D);
            pStatus.setColor(0xFFF5F5F7);
            pStatus.setTextSize(32f);
            c.drawText("HUD assets missing", 40f, 80f, pStatus);
            return;
        }
        if (lastStandby) {
            c.drawColor(0xFF000000);
            pStatus.setColor(0xFF3E434E);
            pStatus.setTextSize(22f);
            pStatus.setTextAlign(Paint.Align.CENTER);
            c.drawText("시동 OFF · 절전 대기 중 (화면 탭하여 설정)", viewW * 0.5f, viewH * 0.52f, pStatus);
            pStatus.setTextAlign(Paint.Align.LEFT);
            return;
        }
        if (curL == null || curBase == null || s == null) return;
        int sc = c.save();
        c.scale(viewW / HUD_W, viewH / HUD_H);
        c.drawBitmap(curBase, 0f, 0f, null);
        if (lastIceMode) drawIceFuel(c, s);
        else drawBattery(c, s);
        drawMedia(c, s);
        drawClimate(c, s);
        c.restoreToCount(sc);
    }

    public void renderVizBg(Canvas c, int viewW, int viewH, HudState s, boolean external3dCar) {
        ensureInit();
        if (lastStandby || !assetsOk || curL == null || curBase == null || viewW <= 0 || viewH <= 0 || s == null) return;
        float[] vz = curL.rect("viz");
        if (vz == null) return;
        int sc = c.save();
        c.scale(viewW / vz[2], viewH / vz[3]);
        c.translate(-vz[0], -vz[1]);
        int x0 = Math.round(vz[0]), y0 = Math.round(vz[1]);
        int x1 = Math.round(vz[0] + vz[2]), y1 = Math.round(vz[1] + vz[3]);
        rs.set(x0, y0, x1, y1);
        rf.set(vz[0], vz[1], vz[0] + vz[2], vz[1] + vz[3]);
        c.drawBitmap(curBase, rs, rf, pBmp);
        drawVizBgContent(c, s, vz, external3dCar);
        c.restoreToCount(sc);
    }

    private void drawVizBgContent(Canvas c, HudState s, float[] vz, boolean external3dCar) {
        String gear = (s.gearPos != null && !s.gearPos.isEmpty()) ? s.gearPos : "D";
        boolean parked = "P".equals(gear) || forceParkView;
        int spdDisp = Math.max(0, Math.round(smoothSpeed));
        if (external3dCar) {
            float pb = parkFade * parkFade * parkFade * (parkFade * (parkFade * 6f - 15f) + 10f);
            float pe = pdwCamBlend * pdwCamBlend * pdwCamBlend * (pdwCamBlend * (pdwCamBlend * 6f - 15f) + 10f);
            float topHide = Math.max(pb, pe);
            if (topHide > 0.01f && !lightTheme) {
                glow(c, vz[0] + vz[2] * 0.54f, vz[1] + vz[3] * 0.56f, vz[2] * 0.54f, 0xFFFFFF, 0.08f * topHide);
            }
            float roadAlpha = Math.max(0f, Math.min(1f, 1f - topHide * 1.45f));
            if (roadAlpha >= 0.995f) {
                drawRoad3d(c, s, vz, gear, spdDisp);
            } else if (roadAlpha > 0.01f) {
                int sc = c.saveLayerAlpha(vz[0], vz[1], vz[0] + vz[2], vz[1] + vz[3], Math.round(roadAlpha * 255f));
                drawRoad3d(c, s, vz, gear, spdDisp);
                c.restoreToCount(sc);
            }
        } else if (parked) {
            drawParkedCached(c, vz, s.headLamp, s.brakeLamp, lastIceMode, s.doors);
        } else {
            drawRoad(c, s, vz, gear, spdDisp, true);
        }
    }

    public void renderOverlays(Canvas c, int viewW, int viewH, HudState s, double fps,
                               boolean demoMode, boolean showStatusPill, boolean external3dCar, float[] doorMarkersUv) {
        renderOverlays(c, viewW, viewH, 0f, 0f, HUD_W, HUD_H, s, fps, demoMode, showStatusPill, external3dCar, doorMarkersUv);
    }

    public void renderOverlays(Canvas c, int viewW, int viewH,
                               float hudOffX, float hudOffY, float hudSpanW, float hudSpanH,
                               HudState s, double fps, boolean demoMode, boolean showStatusPill,
                               boolean external3dCar, float[] doorMarkersUv) {
        ensureInit();
        if (lastStandby || !assetsOk || curL == null || viewW <= 0 || viewH <= 0 || s == null) return;
        int sc = c.save();
        c.scale(viewW / hudSpanW, viewH / hudSpanH);
        c.translate(-hudOffX, -hudOffY);
        String gear = (s.gearPos != null && !s.gearPos.isEmpty()) ? s.gearPos : "D";
        boolean drivingGear = !"P".equals(gear);
        int spdDisp = Math.max(0, Math.round(smoothSpeed));
        float[] vz = curL.rect("viz");

        boolean anyDoor = hasAnyOpenDoor();
        boolean driveOrbit = external3dCar && isDriveOrbitActive();
        boolean anyBlinker = s.leftBlinker || s.rightBlinker || turnLeftAnim > 0.01f || turnRightAnim > 0.01f;
        if (vz != null && (blindLeftFade > 0.01f || blindRightFade > 0.01f)) {
            drawBlindspotOverlay(c, vz);
        }
        drawVizOverlays(c, s, vz, gear, spdDisp, !drivingGear, lastIceMode);
        if (vz != null && anyBlinker) {
            drawTurnSignals(c, s, vz);
        }
        if (anyDoor && external3dCar && vz != null && doorMarkersUv != null) {
            drawDoorMarkers3d(c, vz, doorMarkersUv, drivingGear);
        }
        if (driveOrbit && vz != null) {
            drawDriveResetPill(c, vz, anyBlinker);
        }
        if (anyDoor && vz != null) {
            drawDoorAlertBanner(c, vz, drivingGear, driveOrbit, anyBlinker);
        }
        if (vz != null && drivingGear) {
            drawPdwAlertBanner(c, s, vz);
        }
        if (showStatusPill || (!demoMode && !s.hubConnected)) {
            drawStatusPill(c, s, fps, demoMode);
        }
        c.restoreToCount(sc);
    }

    private void drawTurnSignals(Canvas c, HudState s, float[] vz) {
        float cx = vz[0] + vz[2] * 0.50f;
        float cy = vz[1] + 54f;
        int arrowOnRgb = lightTheme ? 0x15803D : 0x22C55E;
        int arrowOffRgb = lightTheme ? 0x94A3B8 : 0x2E3833;
        int bgCol = lightTheme ? 0xD8FFFFFF : 0xBA10141C;

        for (int side = -1; side <= 1; side += 2) {
            boolean active = side < 0 ? s.leftBlinker : s.rightBlinker;
            float anim = side < 0 ? turnLeftAnim : turnRightAnim;
            if (!active && anim <= 0.01f) continue;

            float ax = cx + side * 44f;
            roundRect(c, ax - 22f, cy - 15f, ax + 22f, cy + 15f, 12f, bgCol);
            pStroke.setColor(withAlpha(blendRgb(arrowOffRgb, arrowOnRgb, anim), 0.35f + 0.55f * anim));
            pStroke.setStrokeWidth(1.4f);
            rf.set(ax - 22f, cy - 15f, ax + 22f, cy + 15f);
            c.drawRoundRect(rf, 12f, 12f, pStroke);

            if (anim > 0.02f) {
                glow(c, ax, cy, 28f, arrowOnRgb, (lightTheme ? 0.30f : 0.45f) * anim);
            }

            path.reset();
            path.moveTo(ax + side * 12f, cy);
            path.lineTo(ax, cy - 9.5f);
            path.lineTo(ax, cy - 4.5f);
            path.lineTo(ax - side * 11f, cy - 4.5f);
            path.lineTo(ax - side * 11f, cy + 4.5f);
            path.lineTo(ax, cy + 4.5f);
            path.lineTo(ax, cy + 9.5f);
            path.close();

            int onFillRgb = lightTheme ? arrowOnRgb : blendRgb(arrowOnRgb, 0xBBF7D0, 0.35f);
            int fillRgb = blendRgb(arrowOffRgb, onFillRgb, anim);
            pFill.setShader(null);
            pFill.setColor(withAlpha(fillRgb, active ? (0.28f + 0.72f * anim) : anim));
            c.drawPath(path, pFill);
        }
    }

    private void drawBlindspotOverlay(Canvas c, float[] vz) {
        if (vz == null || (blindLeftFade <= 0.01f && blindRightFade <= 0.01f)) return;
        float vx = vz[0], vy = vz[1], vw = vz[2], vh = vz[3];
        float vrad = vz.length > 4 ? vz[4] : 28f;

        int scClip = c.save();
        rf.set(vx, vy, vx + vw, vy + vh);
        path.reset();
        path.addRoundRect(rf, vrad, vrad, Path.Direction.CW);
        c.clipPath(path);

        Paint.Cap prevCap = pStroke.getStrokeCap();
        for (int side = -1; side <= 1; side += 2) {
            float fade = side < 0 ? blindLeftFade : blindRightFade;
            float anim = side < 0 ? blindLeftAnim : blindRightAnim;
            float dng = side < 0 ? blindLeftDanger : blindRightDanger;
            if (fade <= 0.01f) continue;

            int amberRgb = lightTheme ? 0xEA580C : 0xFF8C1A;
            int redRgb = lightTheme ? 0xDC2626 : 0xFF2438;
            int colRgb = blendRgb(amberRgb, redRgb, dng);
            int brightRgb = blendRgb(0xFFD080, 0xFF9AA2, dng);

            float yTop = vy + 225f;
            float yBot = vy + 445f;
            float yMid = (yTop + yBot) * 0.5f;
            float edgeX = side < 0 ? vx : (vx + vw);
            float inDir = -side;

            float bandW = 72f + 36f * dng;
            float peakA = Math.min(0.88f, (lightTheme ? 0.46f : 0.62f) * (0.45f + 0.55f * anim) * (1.0f + 0.28f * dng));
            int scGlow = c.save();
            c.translate(edgeX, yMid);
            c.scale(bandW, (yBot - yTop) * 0.56f);
            pFill.setShader(new RadialGradient(0f, 0f, 1f,
                    new int[]{withAlpha(colRgb, peakA), withAlpha(colRgb, peakA * 0.44f), withAlpha(colRgb, 0f)},
                    new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
            c.drawCircle(0f, 0f, 1f, pFill);
            pFill.setShader(null);
            c.restoreToCount(scGlow);

            pStroke.setStrokeCap(Paint.Cap.ROUND);
            pStroke.setColor(withAlpha(blendRgb(colRgb, brightRgb, 0.45f * anim), Math.min(1f, 0.55f + 0.45f * anim) * fade));
            pStroke.setStrokeWidth(3.5f + 1.5f * dng);
            c.drawLine(edgeX + inDir * 3.5f, yTop + 18f, edgeX + inDir * 3.5f, yBot - 18f, pStroke);

            float bx = edgeX + inDir * 44f;
            float by = yMid - 8f;
            int cardBg = blendRgb(lightTheme ? 0xFFFFFF : 0x161922, colRgb, 0.22f + 0.42f * dng * anim);
            roundRect(c, bx - 22f, by - 19f, bx + 22f, by + 19f, 11f, withAlpha(cardBg, 0.90f * fade));
            pStroke.setColor(withAlpha(colRgb, (0.65f + 0.35f * anim) * fade));
            pStroke.setStrokeWidth(1.6f + 0.6f * dng);
            rf.set(bx - 22f, by - 19f, bx + 22f, by + 19f);
            c.drawRoundRect(rf, 11f, 11f, pStroke);

            float tx = bx + inDir * 6.5f;
            path.reset();
            path.moveTo(tx, by - 7.5f);
            path.lineTo(tx + 7.5f, by + 6.5f);
            path.lineTo(tx - 7.5f, by + 6.5f);
            path.close();
            pFill.setShader(null);
            pFill.setColor(withAlpha(blendRgb(colRgb, 0xFFFFFF, 0.45f * anim), fade));
            c.drawPath(path, pFill);
            pFill.setColor(withAlpha(cardBg, fade));
            c.drawRect(tx - 0.9f, by - 3.2f, tx + 0.9f, by + 1.8f, pFill);
            c.drawCircle(tx, by + 4.0f, 1.0f, pFill);

            float ax = bx + inDir * 1.5f;
            float startDeg = (side < 0) ? 142f : -38f;
            pStroke.setColor(withAlpha(brightRgb, (0.55f + 0.45f * anim) * fade));
            pStroke.setStrokeWidth(1.9f);
            rf.set(ax - 10.5f, by - 10.5f, ax + 10.5f, by + 10.5f);
            c.drawArc(rf, startDeg, 76f, false, pStroke);
            rf.set(ax - 15.5f, by - 15.5f, ax + 15.5f, by + 15.5f);
            c.drawArc(rf, startDeg + 5f, 66f, false, pStroke);

            if (dng > 0.25f) {
                float df = fade * Math.min(1f, (dng - 0.25f) / 0.75f);
                String msg = side < 0 ? "좌측 후측방" : "우측 후측방";
                float tw = measure(msg, 12.5f, true);
                float pw = tw + 20f;
                float ph = 24f;
                float px0 = Math.max(vx + 10f, Math.min(vx + vw - pw - 10f, (edgeX + inDir * 56f) - pw * 0.5f));
                float py0 = yMid + 20f;
                int pillBg = blendRgb(0x7F1D1D, 0xDC2626, anim);
                roundRect(c, px0, py0, px0 + pw, py0 + ph, 12f, withAlpha(pillBg, 0.94f * df));
                pStroke.setColor(withAlpha(0xFF9AA2, (0.6f + 0.4f * anim) * df));
                pStroke.setStrokeWidth(1.5f);
                rf.set(px0, py0, px0 + pw, py0 + ph);
                c.drawRoundRect(rf, 12f, 12f, pStroke);
                text(c, msg, px0 + 10f, py0 + 16.5f, 12.5f, true, withAlpha(0xFFFFFF, df));
            }
        }
        pStroke.setStrokeCap(prevCap);
        c.restoreToCount(scClip);
    }

    private void drawDriveResetPill(Canvas c, float[] vz, boolean belowBlinkers) {
        String txt = "↺ 기본 시점";
        pStatus.setTypeface(Typeface.DEFAULT_BOLD);
        pStatus.setTextSize(14f);
        float tw = pStatus.measureText(txt);
        float cx = vz[0] + vz[2] * 0.50f;
        float bx0 = cx - tw * 0.5f - 14f;
        float bx1 = cx + tw * 0.5f + 14f;
        float by0 = vz[1] + (belowBlinkers ? 78f : 40f);
        float by1 = by0 + 28f;
        roundRect(c, bx0, by0, bx1, by1, 14f, lightTheme ? 0xEBFFFFFF : 0xD4141822);
        pStroke.setColor(lightTheme ? 0xFF3B82F6 : 0xFF4F7FFF);
        pStroke.setStrokeWidth(1.5f);
        rf.set(bx0, by0, bx1, by1);
        c.drawRoundRect(rf, 14f, 14f, pStroke);
        pStatus.setColor(lightTheme ? 0xFF1D4ED8 : 0xFF93B4FF);
        c.drawText(txt, bx0 + 14f, by0 + 19f, pStatus);
    }

    private static final String[] DOOR_LABELS = {"운전석", "조수석", "좌후석", "우후석", "트렁크", "후드"};

    private boolean hasAnyOpenDoor() {
        for (int i = 0; i < 6; i++) {
            if (doorEased[i] > 0.03f) return true;
        }
        return false;
    }

    private static boolean rectsOverlap(float x0, float y0, float w, float h, float[] b) {
        return x0 < b[2] + 4f && (x0 + w) > b[0] - 4f && y0 < b[3] + 4f && (y0 + h) > b[1] - 4f;
    }

    private void drawDoorMarkers3d(Canvas c, float[] vz, float[] uv, boolean driving) {
        if (uv.length < 18) return;
        float vx = vz[0], vy = vz[1], vw = vz[2], vh = vz[3];
        float blink = curDoorBlink;
        float rate = driving ? 1.45f : 1.05f;
        float r1 = (camSimTimeSec * rate) % 1f;
        float r2 = (r1 + 0.5f) % 1f;

        int warnCore = driving ? 0xFF2D3D : 0xFF6B1A;
        int warnPeak = driving ? 0xFF5A36 : 0xFFB020;
        int pillOff = driving ? 0x26121A : 0x1A1E2B;
        int pillOn = driving ? 0xDC2626 : 0xE64A19;

        int placedCount = 0;
        for (int i = 0; i < 6; i++) {
            float open = doorEased[i];
            if (open <= 0.03f || uv[i * 3 + 2] < 0.5f) continue;
            float px = Math.max(vx + 56f, Math.min(vx + vw - 56f, vx + uv[i * 3] * vw));
            float py = Math.max(vy + 30f, Math.min(vy + vh - 30f, vy + uv[i * 3 + 1] * vh));
            if (px < vx + 205f && py < vy + 300f) {
                px = vx + 210f;
            }
            float fade = Math.min(1f, open * 1.6f);

            // 1. Two staggered expanding radar shockwave rings
            for (int rIdx = 0; rIdx < 2; rIdx++) {
                float r = (rIdx == 0) ? r1 : r2;
                float rad = 10f + 26f * r;
                float ra = (1f - r) * (1f - r) * 0.78f * fade;
                if (ra > 0.02f) {
                    pStroke.setColor(withAlpha(warnPeak, ra));
                    pStroke.setStrokeWidth(2.4f - 1.0f * r);
                    rf.set(px - rad, py - rad, px + rad, py + rad);
                    c.drawOval(rf, pStroke);
                }
            }

            // 2. Pulsing filled glow halo
            float haloR = 13f + 7f * blink;
            pFill.setShader(null);
            pFill.setColor(withAlpha(warnPeak, (0.12f + 0.32f * blink) * fade));
            c.drawCircle(px, py, haloR, pFill);

            // 3. Crisp blinking beacon ring & bright core dot
            float ringR = 9.5f + 2.5f * blink;
            pStroke.setColor(withAlpha(blendRgb(warnCore, 0xFFE0B2, blink * 0.65f), fade));
            pStroke.setStrokeWidth(2.8f);
            rf.set(px - ringR, py - ringR, px + ringR, py + ringR);
            c.drawOval(rf, pStroke);

            pFill.setColor(withAlpha(blendRgb(warnCore, 0xFFFFFF, blink * 0.85f), fade));
            c.drawCircle(px, py, 3.8f + 1.2f * blink, pFill);

            // 4. Label pill with vertical anti-overlap nudging
            String lbl = DOOR_LABELS[i];
            float tSize = 15.5f;
            float tw = measure(lbl, tSize, true);
            float bw = tw + 28f;
            float bh = 28f;
            float bx0 = Math.max(vx + 10f, Math.min(vx + vw - bw - 10f, px - bw * 0.5f));
            float byBase = py - ringR - bh - 6f;
            if (byBase < vy + 78f) byBase = py + ringR + 6f;
            byBase = Math.max(vy + 78f, Math.min(vy + vh - bh - 10f, byBase));
            if (lastTbtActive && (bx0 + bw) > lastTbtX0 - 6f && byBase < lastTbtY1 + 6f) {
                bx0 = Math.max(vx + 10f, lastTbtX0 - bw - 8f);
            }

            float by0 = byBase;
            float stepY = bh + 5f;
            float[] tries = {0f, stepY, -stepY, stepY * 2f, -stepY * 2f, stepY * 3f};
            for (float dy : tries) {
                float cand = byBase + dy;
                if (cand < vy + 78f || cand + bh > vy + vh - 8f) continue;
                boolean hit = false;
                for (int p = 0; p < placedCount; p++) {
                    if (rectsOverlap(bx0, cand, bw, bh, doorPlaced[p])) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    by0 = cand;
                    break;
                }
            }
            if (placedCount < 6) {
                doorPlaced[placedCount][0] = bx0;
                doorPlaced[placedCount][1] = by0;
                doorPlaced[placedCount][2] = bx0 + bw;
                doorPlaced[placedCount][3] = by0 + bh;
                placedCount++;
            }

            // 5. Connector stem from anchor to pill
            float stemX = Math.max(bx0 + 6f, Math.min(bx0 + bw - 6f, px));
            float stemY = (by0 + bh * 0.5f < py) ? (by0 + bh) : by0;
            pStroke.setColor(withAlpha(warnPeak, (0.45f + 0.55f * blink) * fade));
            pStroke.setStrokeWidth(1.8f);
            c.drawLine(px, py, stemX, stemY, pStroke);

            // Outer pill glow halo
            if (blink > 0.15f) {
                roundRect(c, bx0 - 3f, by0 - 3f, bx0 + bw + 3f, by0 + bh + 3f, 16f,
                        withAlpha(warnPeak, 0.34f * blink * fade));
            }
            int bgCol = blendRgb(pillOff, pillOn, blink);
            roundRect(c, bx0, by0, bx0 + bw, by0 + bh, 14f,
                    withAlpha(bgCol, (0.88f + 0.10f * blink) * fade));
            pStroke.setColor(withAlpha(blendRgb(warnCore, 0xFFE0B2, blink * 0.65f), fade));
            pStroke.setStrokeWidth(1.8f + 0.6f * blink);
            rf.set(bx0, by0, bx0 + bw, by0 + bh);
            c.drawRoundRect(rf, 14f, 14f, pStroke);

            pFill.setShader(null);
            pFill.setColor(withAlpha(blendRgb(warnCore, 0xFFFFFF, blink), fade));
            c.drawCircle(bx0 + 11f, by0 + bh * 0.5f, 4.0f, pFill);

            text(c, lbl, bx0 + 19f, by0 + bh * 0.5f + 5.4f, tSize, true,
                    withAlpha(0xFFFFFF, fade));
        }
    }

    private void drawPdwAlertBanner(Canvas c, HudState s, float[] vz) {
        int fMax = Math.max(s.pdwFl, Math.max(s.pdwFc, s.pdwFr));
        int rMax = Math.max(s.pdwRl, Math.max(s.pdwRc, s.pdwRr));
        int maxL = Math.max(fMax, rMax);
        boolean rcca = s.rccaLeft || s.rccaRight;
        if (maxL <= 0 && !rcca) return;

        String msg;
        if (rcca) {
            msg = (s.rccaLeft && s.rccaRight) ? "후방 좌·우 교차 위험"
                    : (s.rccaLeft ? "후방 좌측 교차 위험" : "후방 우측 교차 위험");
        } else if (fMax > 0 && rMax > 0) {
            msg = "전·후방 주차센서 감지";
        } else if (fMax > 0) {
            int fCnt = (s.pdwFl > 0 ? 1 : 0) + (s.pdwFc > 0 ? 1 : 0) + (s.pdwFr > 0 ? 1 : 0);
            if (fCnt == 1) {
                msg = (s.pdwFl > 0) ? "전방 좌측 감지" : (s.pdwFc > 0 ? "전방 중앙 감지" : "전방 우측 감지");
            } else {
                msg = "전방 주차센서 감지";
            }
        } else {
            int rCnt = (s.pdwRl > 0 ? 1 : 0) + (s.pdwRc > 0 ? 1 : 0) + (s.pdwRr > 0 ? 1 : 0);
            if (rCnt == 1) {
                msg = (s.pdwRl > 0) ? "후방 좌측 감지" : (s.pdwRc > 0 ? "후방 중앙 감지" : "후방 우측 감지");
            } else {
                msg = "후방 주차센서 감지";
            }
        }

        int effL = rcca ? 3 : maxL;
        int coreRgb;
        if (effL >= 3) coreRgb = 0xEF4444;
        else if (effL == 2) coreRgb = 0xF97316;
        else coreRgb = 0xEAB308;

        float blink = (effL >= 3) ? curPdwPulse : 0.7f;
        float tSize = 14.5f;
        float tw = measure(msg, tSize, true);
        float bw = tw + 38f;
        float bh = 28f;
        float bx0 = vz[0] + vz[2] * 0.50f - bw * 0.5f;
        float by0 = vz[1] + vz[3] - bh - 16f;

        if (effL >= 3 && blink > 0.15f) {
            roundRect(c, bx0 - 3f, by0 - 3f, bx0 + bw + 3f, by0 + bh + 3f, 16f,
                    withAlpha(coreRgb, 0.30f * blink));
        }
        int bgOff = lightTheme ? 0xF5FFFFFF : 0xEB111620;
        int bgCol = (effL >= 3) ? blendRgb(bgOff, 0xDC2626, blink * 0.85f) : bgOff;
        roundRect(c, bx0, by0, bx0 + bw, by0 + bh, 14f, bgCol);
        pStroke.setColor(withAlpha(coreRgb, 0.72f + 0.28f * blink));
        pStroke.setStrokeWidth(1.8f);
        rf.set(bx0, by0, bx0 + bw, by0 + bh);
        c.drawRoundRect(rf, 14f, 14f, pStroke);

        pFill.setShader(null);
        pFill.setColor(coreRgb);
        c.drawCircle(bx0 + 13f, by0 + bh * 0.5f, 4.2f, pFill);

        int txtCol = (effL >= 3 || !lightTheme) ? 0xFFFFFFFF : 0xFF0F172A;
        text(c, msg, bx0 + 23f, by0 + bh * 0.5f + 5.2f, tSize, true, txtCol);
    }

    private void drawDoorAlertBanner(Canvas c, float[] vz, boolean driving, boolean belowResetPill, boolean belowBlinkers) {
        int cnt = 0;
        int firstIdx = -1;
        float maxOpen = 0f;
        for (int i = 0; i < 6; i++) {
            float o = doorEased[i];
            if (o > 0.03f) {
                if (firstIdx < 0) firstIdx = i;
                if (o > maxOpen) maxOpen = o;
                cnt++;
            }
        }
        if (cnt == 0) return;

        String msg;
        if (cnt == 1) {
            if (firstIdx == 4) msg = "트렁크 열림";
            else if (firstIdx == 5) msg = "후드 열림";
            else msg = "도어 열림 · " + DOOR_LABELS[firstIdx];
        } else if (cnt == 6) {
            msg = "전체 도어 · 트렁크 · 후드 열림";
        } else {
            msg = "도어 열림 · " + DOOR_LABELS[firstIdx] + " 외 " + (cnt - 1) + "곳";
        }

        float blink = curDoorBlink;
        float fade = Math.min(1f, maxOpen * 1.6f);
        int warnCore = driving ? 0xFF2D3D : 0xFF6B1A;
        int warnPeak = driving ? 0xFF5A36 : 0xFFB020;
        int pillOff = driving ? 0x26121A : 0x1A1E2B;
        int pillOn = driving ? 0xDC2626 : 0xE64A19;

        float tSize = 15f;
        float tw = measure(msg, tSize, true);
        float bw = tw + 42f;
        float bh = 30f;
        float cx = vz[0] + vz[2] * 0.45f;
        float bx0 = Math.max(vz[0] + 12f, Math.min(vz[0] + vz[2] - bw - 12f, cx - bw * 0.5f));
        float by0 = vz[1] + 40f + (belowBlinkers ? 38f : 0f) + (belowResetPill ? 34f : 0f);

        if (blink > 0.15f) {
            roundRect(c, bx0 - 3.5f, by0 - 3.5f, bx0 + bw + 3.5f, by0 + bh + 3.5f, 18f,
                    withAlpha(warnPeak, 0.36f * blink * fade));
        }
        int bgCol = blendRgb(pillOff, pillOn, blink);
        roundRect(c, bx0, by0, bx0 + bw, by0 + bh, 15f,
                withAlpha(bgCol, (0.90f + 0.08f * blink) * fade));
        pStroke.setColor(withAlpha(blendRgb(warnCore, 0xFFE0B2, blink * 0.65f), fade));
        pStroke.setStrokeWidth(1.8f + 0.6f * blink);
        rf.set(bx0, by0, bx0 + bw, by0 + bh);
        c.drawRoundRect(rf, 15f, 15f, pStroke);

        // Warning triangle icon on left
        float ix = bx0 + 16f;
        float iy = by0 + bh * 0.5f;
        path.reset();
        path.moveTo(ix, iy - 6.5f);
        path.lineTo(ix + 6.5f, iy + 5.5f);
        path.lineTo(ix - 6.5f, iy + 5.5f);
        path.close();
        pFill.setShader(null);
        pFill.setColor(withAlpha(blendRgb(warnPeak, 0xFFFFFF, blink * 0.85f), fade));
        c.drawPath(path, pFill);
        pFill.setColor(withAlpha(bgCol, fade));
        c.drawRect(ix - 0.9f, iy - 2.6f, ix + 0.9f, iy + 1.8f, pFill);
        c.drawCircle(ix, iy + 3.6f, 0.95f, pFill);

        text(c, msg, bx0 + 28f, by0 + bh * 0.5f + 5.2f, tSize, true,
                withAlpha(0xFFFFFF, fade));
    }

    private void drawStatusPill(Canvas c, HudState s, double fps, boolean demoMode) {
        String txt;
        int dotCol;
        String upd = availableUpdateVer;
        if (demoMode) {
            txt = String.format(Locale.US, "DEMO · %.0f FPS", fps);
            dotCol = 0xFF6E95FF;
        } else if (s.hubConnected) {
            txt = String.format(Locale.US, "HUD %.0f FPS · HUB%s", fps,
                    s.commaDirectConnected ? " · 직결" : (s.commaConnected ? " · 경유" : ""));
            dotCol = !upd.isEmpty() ? 0xFF6E95FF : 0xFF3DD68C;
        } else {
            txt = (s.hubIp != null && !s.hubIp.isEmpty())
                    ? ("연결 대기 " + s.hubIp + " (미디어 탭 설정)")
                    : "헤드유닛 자동탐색 중 (:8767) · 미디어 탭 설정";
            dotCol = 0xFFF5A623;
        }
        if (!upd.isEmpty()) {
            txt = txt + " · 업데이트 v" + upd;
        }
        pStatus.setTypeface(Typeface.DEFAULT_BOLD);
        pStatus.setTextSize(15f);
        float tw = pStatus.measureText(txt);
        float px = 492f - tw * 0.5f;
        float py = 26f;
        roundRect(c, px - 22f, py - 11f, px + tw + 12f, py + 14f, 12f,
                lightTheme ? 0xD9FFFFFF : 0xB8111318);
        pFill.setShader(null);
        pFill.setColor(dotCol);
        c.drawCircle(px - 10f, py + 1.5f, 4.5f, pFill);
        pStatus.setColor(themeColor(0xFF8E9099, lightTheme));
        c.drawText(txt, px, py + 6.5f, pStatus);
    }

    // ---- Driving & Parked 3D Visualization ----

    private float camU0, camKx, camH, camHorizon, camEgoD, camCurve, camBendPivot, camChaseSlope;

    private float camBend(float x) {
        float r = (camChaseSlope == 0f) ? Math.max(0f, x - camBendPivot) : (x - camBendPivot);
        return camChaseSlope * r + camCurve * r * r * 0.5f;
    }

    private float camU(float x, float y) {
        return camU0 + camKx * ((y + camBend(x)) / x);
    }

    private float camV(float x) {
        return camHorizon + camKx * camH / x;
    }

    private static float camX(float egoD, float d) {
        return egoD + EGO_LEN_M + (d <= 30f ? d : 30f + (d - 30f) * 0.7f);
    }

    private static final float[] ROAD_3D_S = {
            -48f, -36f, -26f, -18f, -12f, -7f, -3f, 0f, 3f, 7f, 12f,
            18f, 25f, 33f, 42f, 52f, 64f, 78f, 94f, 110f, 128f
    };

    private boolean clipAddQuad(Path dst, float[] m, float vx, float vy, float vw, float vh,
                                float x0, float y0, float z0, float x1, float y1, float z1,
                                float x2, float y2, float z2, float x3, float y3, float z3) {
        final float nearW = 0.85f;
        clipIn[0][0] = m[0]*x0 + m[4]*y0 + m[8]*z0 + m[12];
        clipIn[0][1] = m[1]*x0 + m[5]*y0 + m[9]*z0 + m[13];
        clipIn[0][2] = m[3]*x0 + m[7]*y0 + m[11]*z0 + m[15];
        clipIn[1][0] = m[0]*x1 + m[4]*y1 + m[8]*z1 + m[12];
        clipIn[1][1] = m[1]*x1 + m[5]*y1 + m[9]*z1 + m[13];
        clipIn[1][2] = m[3]*x1 + m[7]*y1 + m[11]*z1 + m[15];
        clipIn[2][0] = m[0]*x2 + m[4]*y2 + m[8]*z2 + m[12];
        clipIn[2][1] = m[1]*x2 + m[5]*y2 + m[9]*z2 + m[13];
        clipIn[2][2] = m[3]*x2 + m[7]*y2 + m[11]*z2 + m[15];
        clipIn[3][0] = m[0]*x3 + m[4]*y3 + m[8]*z3 + m[12];
        clipIn[3][1] = m[1]*x3 + m[5]*y3 + m[9]*z3 + m[13];
        clipIn[3][2] = m[3]*x3 + m[7]*y3 + m[11]*z3 + m[15];

        boolean allIn = clipIn[0][2] >= nearW && clipIn[1][2] >= nearW && clipIn[2][2] >= nearW && clipIn[3][2] >= nearW;
        int outN;
        if (allIn) {
            outN = 4;
            for (int i = 0; i < 4; i++) {
                clipOut[i][0] = clipIn[i][0];
                clipOut[i][1] = clipIn[i][1];
                clipOut[i][2] = clipIn[i][2];
            }
        } else {
            if (clipIn[0][2] < nearW && clipIn[1][2] < nearW && clipIn[2][2] < nearW && clipIn[3][2] < nearW) {
                return false;
            }
            outN = 0;
            for (int i = 0; i < 4; i++) {
                float[] a = clipIn[i], b = clipIn[(i + 1) & 3];
                boolean ain = a[2] >= nearW, bin = b[2] >= nearW;
                if (ain) {
                    clipOut[outN][0] = a[0]; clipOut[outN][1] = a[1]; clipOut[outN][2] = a[2];
                    outN++;
                }
                if (ain != bin && outN < 6) {
                    float t = (nearW - a[2]) / (b[2] - a[2]);
                    clipOut[outN][0] = a[0] + (b[0] - a[0]) * t;
                    clipOut[outN][1] = a[1] + (b[1] - a[1]) * t;
                    clipOut[outN][2] = nearW;
                    outN++;
                }
            }
        }
        if (outN < 3) return false;
        for (int i = 0; i < outN; i++) {
            float iw = 1f / clipOut[i][2];
            float sx = vx + vw * (0.5f + 0.5f * clipOut[i][0] * iw);
            float sy = vy + vh * (0.5f - 0.5f * clipOut[i][1] * iw);
            if (i == 0) dst.moveTo(sx, sy);
            else dst.lineTo(sx, sy);
        }
        dst.close();
        return true;
    }

    private void fillRoadBand(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                              float curve, float sA, float sB, float hw0, float hw1, int color, float stepM) {
        if (sB <= sA + 0.05f || ((color >>> 24) & 0xFF) == 0) return;
        path.reset();
        boolean any = false;
        float s = sA;
        while (s < sB - 0.01f) {
            float sn = Math.min(sB, s + stepM);
            float cx0 = 0.5f * curve * s * s, cx1 = 0.5f * curve * sn * sn;
            float cos0 = (float) Math.cos(curve * s), sin0 = (float) Math.sin(curve * s);
            float cos1 = (float) Math.cos(curve * sn), sin1 = (float) Math.sin(curve * sn);
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    cx0 + hw0 * cos0, 0f, -s + hw0 * sin0,
                    cx0 + hw1 * cos0, 0f, -s + hw1 * sin0,
                    cx1 + hw1 * cos1, 0f, -sn + hw1 * sin1,
                    cx1 + hw0 * cos1, 0f, -sn + hw0 * sin1)) {
                any = true;
            }
            s = sn;
        }
        if (any) {
            pFill.setShader(null);
            pFill.setColor(color);
            c.drawPath(path, pFill);
        }
    }

    private int emitClippedGradientQuad(float[] m, float vx, float vy, float vw, float vh,
                                        float x0, float z0, float a0, float c0,
                                        float x1, float z1, float a1, float c1,
                                        float x2, float z2, float a2, float c2,
                                        float x3, float z3, float a3, float c3,
                                        int edgeRgb, int coreRgb, int nPts) {
        final float nearW = 0.35f;
        rClipIn[0][0] = m[0]*x0 + m[8]*z0 + m[12];
        rClipIn[0][1] = m[1]*x0 + m[9]*z0 + m[13];
        rClipIn[0][2] = m[3]*x0 + m[11]*z0 + m[15];
        rClipIn[0][3] = a0; rClipIn[0][4] = c0;

        rClipIn[1][0] = m[0]*x1 + m[8]*z1 + m[12];
        rClipIn[1][1] = m[1]*x1 + m[9]*z1 + m[13];
        rClipIn[1][2] = m[3]*x1 + m[11]*z1 + m[15];
        rClipIn[1][3] = a1; rClipIn[1][4] = c1;

        rClipIn[2][0] = m[0]*x2 + m[8]*z2 + m[12];
        rClipIn[2][1] = m[1]*x2 + m[9]*z2 + m[13];
        rClipIn[2][2] = m[3]*x2 + m[11]*z2 + m[15];
        rClipIn[2][3] = a2; rClipIn[2][4] = c2;

        rClipIn[3][0] = m[0]*x3 + m[8]*z3 + m[12];
        rClipIn[3][1] = m[1]*x3 + m[9]*z3 + m[13];
        rClipIn[3][2] = m[3]*x3 + m[11]*z3 + m[15];
        rClipIn[3][3] = a3; rClipIn[3][4] = c3;

        int outN;
        if (rClipIn[0][2] >= nearW && rClipIn[1][2] >= nearW && rClipIn[2][2] >= nearW && rClipIn[3][2] >= nearW) {
            for (int i = 0; i < 4; i++) {
                rClipOut[i][0] = rClipIn[i][0];
                rClipOut[i][1] = rClipIn[i][1];
                rClipOut[i][2] = rClipIn[i][2];
                rClipOut[i][3] = rClipIn[i][3];
                rClipOut[i][4] = rClipIn[i][4];
            }
            outN = 4;
        } else {
            if (rClipIn[0][2] < nearW && rClipIn[1][2] < nearW && rClipIn[2][2] < nearW && rClipIn[3][2] < nearW) {
                return nPts;
            }
            outN = 0;
            for (int i = 0; i < 4; i++) {
                float[] a = rClipIn[i], b = rClipIn[(i + 1) & 3];
                boolean ain = a[2] >= nearW, bin = b[2] >= nearW;
                if (ain && outN < 6) {
                    rClipOut[outN][0] = a[0]; rClipOut[outN][1] = a[1]; rClipOut[outN][2] = a[2];
                    rClipOut[outN][3] = a[3]; rClipOut[outN][4] = a[4];
                    outN++;
                }
                if (ain != bin && outN < 6) {
                    float t = (nearW - a[2]) / (b[2] - a[2]);
                    rClipOut[outN][0] = a[0] + (b[0] - a[0]) * t;
                    rClipOut[outN][1] = a[1] + (b[1] - a[1]) * t;
                    rClipOut[outN][2] = nearW;
                    rClipOut[outN][3] = a[3] + (b[3] - a[3]) * t;
                    rClipOut[outN][4] = a[4] + (b[4] - a[4]) * t;
                    outN++;
                }
            }
        }
        if (outN < 3) return nPts;

        float iw0 = 1f / rClipOut[0][2];
        float sx0 = vx + vw * (0.5f + 0.5f * rClipOut[0][0] * iw0);
        float sy0 = vy + vh * (0.5f - 0.5f * rClipOut[0][1] * iw0);
        int col0 = (Math.max(0, Math.min(255, Math.round(rClipOut[0][3]))) << 24) | blendRgb(edgeRgb, coreRgb, rClipOut[0][4]);

        for (int i = 1; i < outN - 1; i++) {
            if (nPts + 3 > RIBBON_MAX_PTS) break;
            float iwA = 1f / rClipOut[i][2];
            float sxA = vx + vw * (0.5f + 0.5f * rClipOut[i][0] * iwA);
            float syA = vy + vh * (0.5f - 0.5f * rClipOut[i][1] * iwA);
            int colA = (Math.max(0, Math.min(255, Math.round(rClipOut[i][3]))) << 24) | blendRgb(edgeRgb, coreRgb, rClipOut[i][4]);

            float iwB = 1f / rClipOut[i + 1][2];
            float sxB = vx + vw * (0.5f + 0.5f * rClipOut[i + 1][0] * iwB);
            float syB = vy + vh * (0.5f - 0.5f * rClipOut[i + 1][1] * iwB);
            int colB = (Math.max(0, Math.min(255, Math.round(rClipOut[i + 1][3]))) << 24) | blendRgb(edgeRgb, coreRgb, rClipOut[i + 1][4]);

            int p = nPts * 2;
            ribbonVerts[p]     = sx0; ribbonVerts[p + 1] = sy0;
            ribbonVerts[p + 2] = sxA; ribbonVerts[p + 3] = syA;
            ribbonVerts[p + 4] = sxB; ribbonVerts[p + 5] = syB;
            ribbonColors[nPts]     = col0;
            ribbonColors[nPts + 1] = colA;
            ribbonColors[nPts + 2] = colB;
            nPts += 3;
        }
        return nPts;
    }

    private static float pathLongAlpha(float s, float fadeStart, float sEnd) {
        if (s <= -24f || s >= sEnd) return 0f;
        if (s < -2f) {
            float u = (s + 24f) / 22f;
            return u * u * (3f - 2f * u);
        }
        if (s <= fadeStart) return 1f;
        float u = (sEnd - s) / Math.max(0.1f, sEnd - fadeStart);
        return u * u;
    }

    private float dynPathCenterX(float s, float curve) {
        float fixedX = 0.5f * curve * s * s;
        if (modelRoadBlend <= 0.005f || !modelSmoothInit) return fixedX;
        float dynX = ModelRoadGeometry.evalY(smoothPathY, s, curve);
        return fixedX + (dynX - fixedX) * modelRoadBlend;
    }

    private float dynPathYawRad(float s, float curve) {
        float fixedYaw = curve * s;
        if (modelRoadBlend <= 0.005f || !modelSmoothInit) return fixedYaw;
        float dynYaw = (float) Math.atan(ModelRoadGeometry.evalSlope(smoothPathY, s));
        return fixedYaw + (dynYaw - fixedYaw) * modelRoadBlend;
    }

    private float dynPathLatScale() {
        if (modelRoadBlend <= 0.05f || !modelSmoothInit) return 1f;
        if (smoothLaneProb[1] > 0.45f && smoothLaneProb[2] > 0.45f) {
            float egoW = smoothLaneY[2][2] - smoothLaneY[1][2];
            float targetScale = Math.max(0.62f, Math.min(1.0f, (egoW - 0.35f) / 3.44f));
            return 1f + (targetScale - 1f) * modelRoadBlend;
        }
        return 1f;
    }

    private static float smoothRange01(float edge0, float edge1, float x) {
        if (edge1 <= edge0) return x >= edge1 ? 1f : 0f;
        float t = Math.max(0f, Math.min(1f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    private float dynAsphaltBoundY(float s, float curve, boolean rightSide) {
        int ei = rightSide ? 1 : 0;
        int outerIdx = rightSide ? 3 : 0;
        int innerIdx = rightSide ? 2 : 1;
        float sign = rightSide ? 1f : -1f;
        boolean hasEdge = smoothEdgeConf[ei] > 0.15f;
        boolean hasOuter = smoothLaneProb[outerIdx] > 0.25f;
        boolean hasInner = smoothLaneProb[innerIdx] > 0.25f;

        if (hasEdge && hasOuter) {
            float ey = ModelRoadGeometry.evalY(smoothEdgeY[ei], s, curve);
            float oy = ModelRoadGeometry.evalY(smoothLaneY[outerIdx], s, curve) + sign * 0.25f;
            return rightSide ? Math.max(ey, oy) : Math.min(ey, oy);
        }
        if (hasEdge) {
            return ModelRoadGeometry.evalY(smoothEdgeY[ei], s, curve);
        }
        if (hasOuter) {
            return ModelRoadGeometry.evalY(smoothLaneY[outerIdx], s, curve) + sign * 0.45f;
        }
        if (hasInner) {
            return ModelRoadGeometry.evalY(smoothLaneY[innerIdx], s, curve) + sign * 2.1f;
        }
        return 0.5f * curve * s * s + sign * 5.8f;
    }

    private void fillDynamicRoadBand(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                     float curve, float sA, float sB, int color, float stepM) {
        if (sB <= sA + 0.05f || ((color >>> 24) & 0xFF) == 0) return;
        path.reset();
        boolean any = false;
        float s = sA;
        while (s < sB - 0.01f) {
            float sn = Math.min(sB, s + stepM);
            float l0 = dynAsphaltBoundY(s, curve, false), r0 = dynAsphaltBoundY(s, curve, true);
            if (r0 < l0 + 2.0f) { float mid = 0.5f * (l0 + r0); l0 = mid - 1.0f; r0 = mid + 1.0f; }
            float l1 = dynAsphaltBoundY(sn, curve, false), r1 = dynAsphaltBoundY(sn, curve, true);
            if (r1 < l1 + 2.0f) { float mid = 0.5f * (l1 + r1); l1 = mid - 1.0f; r1 = mid + 1.0f; }
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    l0, 0f, -s,
                    r0, 0f, -s,
                    r1, 0f, -sn,
                    l1, 0f, -sn)) {
                any = true;
            }
            s = sn;
        }
        if (any) {
            pFill.setShader(null);
            pFill.setColor(color);
            c.drawPath(path, pFill);
        }
    }

    private void addDynamicSegmentQuad(Path dst, float[] m, float vx, float vy, float vw, float vh,
                                       float curve, float[] stationY, float s0, float s1, float halfW, float yElev) {
        if (s1 <= s0 + 0.02f) return;
        float y0 = ModelRoadGeometry.evalY(stationY, s0, curve);
        float y1 = ModelRoadGeometry.evalY(stationY, s1, curve);
        float ds = s1 - s0, dy = y1 - y0;
        float segLen = Math.max(0.01f, (float) Math.hypot(ds, dy));
        float nx = (ds / segLen) * halfW, nz = (dy / segLen) * halfW;
        clipAddQuad(dst, m, vx, vy, vw, vh,
                y0 - nx, yElev, -s0 - nz,
                y0 + nx, yElev, -s0 + nz,
                y1 + nx, yElev, -s1 + nz,
                y1 - nx, yElev, -s1 - nz);
    }

    private boolean findIntersectingGap(float s0, float s1, int gapSideFilter, float[] outBounds) {
        for (int ii = 0; ii < visIntersectionCount; ii++) {
            IntersectionTracker.VirtualIntersection vi = visIntersections[ii];
            if (vi == null || vi.alpha <= 0.25f) continue;
            boolean ap;
            if (gapSideFilter == 0) {
                ap = vi.hasStopLine || vi.type == IntersectionTracker.TYPE_ROUNDABOUT;
            } else if (gapSideFilter < 0) {
                ap = vi.hasLeft;
            } else {
                ap = vi.hasRight;
            }
            if (!ap) continue;
            float margin;
            if (vi.type == IntersectionTracker.TYPE_ROUNDABOUT) {
                margin = vi.halfLenM;
            } else if (gapSideFilter != 0) {
                float armAng = (gapSideFilter < 0) ? vi.leftAngleDeg : vi.rightAngleDeg;
                float sinA = Math.max(0.55f, Math.abs((float) Math.sin(Math.toRadians(armAng))));
                margin = vi.halfLenM / sinA + 0.35f;
            } else {
                margin = vi.halfLenM + 0.6f;
            }
            float g0 = vi.distM - margin, g1 = vi.distM + margin;
            if (s1 > g0 && s0 < g1) {
                outBounds[0] = g0;
                outBounds[1] = g1;
                return true;
            }
        }
        return false;
    }

    private final float[] interGapTmp = new float[2];

    private void drawDynamicLine3d(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                   float curve, float[] stationY, float halfW, boolean dashed,
                                   float yElev, int baseRgb, int baseAlpha, float[] bandFade, float[][] bands,
                                   int gapSideFilter) {
        if (baseAlpha <= 1) return;
        for (int b = 0; b < bands.length; b++) {
            int col = (Math.max(0, Math.min(255, Math.round(baseAlpha * bandFade[b]))) << 24) | (baseRgb & 0xFFFFFF);
            if (((col >>> 24) & 0xFF) <= 1) continue;
            path.reset();
            if (!dashed) {
                for (int i = 0; i < ROAD_3D_S.length - 1; i++) {
                    float s0 = Math.max(bands[b][0], ROAD_3D_S[i]);
                    float s1 = Math.min(bands[b][1], ROAD_3D_S[i + 1]);
                    if (s1 <= s0 + 0.01f) continue;
                    if (findIntersectingGap(s0, s1, gapSideFilter, interGapTmp)) {
                        addDynamicSegmentQuad(path, m, vx, vy, vw, vh, curve, stationY, s0, Math.min(s1, interGapTmp[0]), halfW, yElev);
                        addDynamicSegmentQuad(path, m, vx, vy, vw, vh, curve, stationY, Math.max(s0, interGapTmp[1]), s1, halfW, yElev);
                    } else {
                        addDynamicSegmentQuad(path, m, vx, vy, vw, vh, curve, stationY, s0, s1, halfW, yElev);
                    }
                }
            } else {
                float dashLen = 3.5f, period = 7.0f;
                float shift = phase % period;
                float sStart = (float) Math.floor((bands[b][0] + shift) / period) * period - shift;
                for (float ds0 = sStart; ds0 < bands[b][1]; ds0 += period) {
                    float s0 = Math.max(bands[b][0], ds0);
                    float s1 = Math.min(bands[b][1], ds0 + dashLen);
                    if (s1 <= s0 + 0.05f) continue;
                    if (findIntersectingGap(s0, s1, gapSideFilter, interGapTmp)) {
                        addDynamicSegmentQuad(path, m, vx, vy, vw, vh, curve, stationY, s0, Math.min(s1, interGapTmp[0]), halfW, yElev);
                        addDynamicSegmentQuad(path, m, vx, vy, vw, vh, curve, stationY, Math.max(s0, interGapTmp[1]), s1, halfW, yElev);
                    } else {
                        addDynamicSegmentQuad(path, m, vx, vy, vw, vh, curve, stationY, s0, s1, halfW, yElev);
                    }
                }
            }
            if (!path.isEmpty()) {
                pFill.setShader(null);
                pFill.setColor(col);
                c.drawPath(path, pFill);
            }
        }
    }

    private void drawVirtualIntersectionArm(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                            float ox, float oz, float fx, float fz, float rx, float rz,
                                            float angleDeg, float halfLenM, float visA, boolean useEdgeColor) {
        double rad = Math.toRadians(angleDeg);
        float cA = (float) Math.cos(rad), sA = (float) Math.sin(rad);
        float dx = cA * fx + sA * rx;
        float dz = cA * fz + sA * rz;
        float px = -dz, pz = dx; // perpendicular in XZ plane

        int baseAsphaltRgb = lightTheme ? 0x334155 : 0xFFFFFF;
        int baseAsphaltAlpha = lightTheme ? 30 : 22;
        int curbRgb = useEdgeColor ? (lightTheme ? 0xDC2626 : 0xEE4B4B) : (lightTheme ? 0x64748B : 0xB8BCC6);
        int curbBaseAlpha = useEdgeColor ? (lightTheme ? 200 : 215) : (lightTheme ? 140 : 145);
        int centerRgb = lightTheme ? 0x475569 : 0xE6E8EC;

        // Perspective compensation: horizontal edges (running across X, dz~0) foreshorten ~4x more in Z than X
        float absPerpZ = Math.abs(pz);
        float curbW = 0.11f + 0.30f * absPerpZ;
        float cw = 0.08f + 0.22f * absPerpZ;

        float[] armT0 = {0f, 8f, 16f};
        float[] armT1 = {8f, 16f, 28f};
        float[] armFade = {1.0f, 0.55f, 0.18f};
        float curbLat = halfLenM - curbW * 0.5f;
        float invSin = (Math.abs(sA) > 0.35f) ? (-cA / sA) : 0f;

        for (int b = 0; b < 3; b++) {
            float u0 = armT0[b], u1 = armT1[b], f = armFade[b];
            int aAsph = Math.max(0, Math.min(255, Math.round(baseAsphaltAlpha * visA * f)));
            if (aAsph > 1) {
                path.reset();
                float tL0 = -halfLenM * invSin + u0, tL1 = -halfLenM * invSin + u1;
                float tR0 =  halfLenM * invSin + u0, tR1 =  halfLenM * invSin + u1;
                if (clipAddQuad(path, m, vx, vy, vw, vh,
                        ox + dx * tL0 - px * halfLenM, 0.002f, oz + dz * tL0 - pz * halfLenM,
                        ox + dx * tR0 + px * halfLenM, 0.002f, oz + dz * tR0 + pz * halfLenM,
                        ox + dx * tR1 + px * halfLenM, 0.002f, oz + dz * tR1 + pz * halfLenM,
                        ox + dx * tL1 - px * halfLenM, 0.002f, oz + dz * tL1 - pz * halfLenM)) {
                    pFill.setShader(null);
                    pFill.setColor((aAsph << 24) | baseAsphaltRgb);
                    c.drawPath(path, pFill);
                }
            }

            int aCurb = Math.max(0, Math.min(255, Math.round(curbBaseAlpha * visA * f)));
            if (aCurb > 1) {
                path.reset();
                boolean anyCurb = false;
                for (int side = -1; side <= 1; side += 2) {
                    float tOff = (side * curbLat) * invSin;
                    float ct0 = tOff + u0, ct1 = tOff + u1;
                    float offA = side * curbLat - curbW, offB = side * curbLat + curbW;
                    if (clipAddQuad(path, m, vx, vy, vw, vh,
                            ox + dx * ct0 + px * offA, 0.006f, oz + dz * ct0 + pz * offA,
                            ox + dx * ct0 + px * offB, 0.006f, oz + dz * ct0 + pz * offB,
                            ox + dx * ct1 + px * offB, 0.006f, oz + dz * ct1 + pz * offB,
                            ox + dx * ct1 + px * offA, 0.006f, oz + dz * ct1 + pz * offA)) {
                        anyCurb = true;
                    }
                }
                if (anyCurb) {
                    pFill.setShader(null);
                    pFill.setColor((aCurb << 24) | curbRgb);
                    c.drawPath(path, pFill);
                }
            }
        }

        // Dashed centerline along side arm
        for (float dt0 = 2.5f; dt0 < 22f; dt0 += 6.0f) {
            float dt1 = Math.min(22f, dt0 + 3.0f);
            float f = 1f - smoothRange01(6f, 24f, dt0);
            int aLine = Math.max(0, Math.min(255, Math.round(145f * visA * f)));
            if (aLine <= 1) continue;
            path.reset();
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    ox + dx * dt0 - px * cw, 0.005f, oz + dz * dt0 - pz * cw,
                    ox + dx * dt0 + px * cw, 0.005f, oz + dz * dt0 + pz * cw,
                    ox + dx * dt1 + px * cw, 0.005f, oz + dz * dt1 + pz * cw,
                    ox + dx * dt1 - px * cw, 0.005f, oz + dz * dt1 - pz * cw)) {
                pFill.setShader(null);
                pFill.setColor((aLine << 24) | centerRgb);
                c.drawPath(path, pFill);
            }
        }
    }

    private void drawVirtualIntersections3d(Canvas c, float[] m, float vx, float vy, float vw, float vh, float curve) {
        if (visIntersectionCount <= 0) return;
        for (int ii = 0; ii < visIntersectionCount; ii++) {
            IntersectionTracker.VirtualIntersection vi = visIntersections[ii];
            if (vi == null || vi.alpha <= 0.01f) continue;
            float s = vi.distM;
            float distFade = 1f - smoothRange01(65f, 108f, s);
            float visA = vi.alpha * distFade;
            if (visA <= 0.01f) continue;

            float cx = dynPathCenterX(s, curve);
            float yaw = dynPathYawRad(s, curve);
            float fx = (float) Math.sin(yaw), fz = -(float) Math.cos(yaw);
            float rx = (float) Math.cos(yaw), rz = (float) Math.sin(yaw);
            float roadL = modelSmoothInit ? dynAsphaltBoundY(s, curve, false) : (0.5f * curve * s * s - 8.8f);
            float roadR = modelSmoothInit ? dynAsphaltBoundY(s, curve, true) : (0.5f * curve * s * s + 8.8f);

            if (vi.type == IntersectionTracker.TYPE_ROUNDABOUT) {
                float rIn = 4.5f, rOut = 11.4f;
                int asphRgb = lightTheme ? 0x334155 : 0xFFFFFF;
                int asphA = Math.max(0, Math.min(255, Math.round((lightTheme ? 30f : 22f) * visA)));
                int ringRgb = modelSmoothInit ? (lightTheme ? 0xDC2626 : 0xEE4B4B) : (lightTheme ? 0x64748B : 0xF5F5F7);
                int ringA = Math.max(0, Math.min(255, Math.round((lightTheme ? 195f : 215f) * visA)));
                int islandRgb = lightTheme ? 0xCBD5E1 : 0x1F2530;
                int islandA = Math.max(0, Math.min(255, Math.round(230f * visA)));
                int segs = 16;

                if (asphA > 1) {
                    path.reset();
                    boolean anyRing = false;
                    for (int k = 0; k < segs; k++) {
                        double a0 = 2.0 * Math.PI * k / segs;
                        double a1 = 2.0 * Math.PI * (k + 1) / segs;
                        float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0);
                        float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
                        if (clipAddQuad(path, m, vx, vy, vw, vh,
                                cx + rIn * c0, 0.002f, -s + rIn * s0,
                                cx + rOut * c0, 0.002f, -s + rOut * s0,
                                cx + rOut * c1, 0.002f, -s + rOut * s1,
                                cx + rIn * c1, 0.002f, -s + rIn * s1)) {
                            anyRing = true;
                        }
                    }
                    if (anyRing) {
                        pFill.setShader(null);
                        pFill.setColor((asphA << 24) | asphRgb);
                        c.drawPath(path, pFill);
                    }
                }
                if (islandA > 1) {
                    path.reset();
                    boolean anyIsl = false;
                    for (int k = 0; k < segs; k += 2) {
                        double a0 = 2.0 * Math.PI * k / segs;
                        double a1 = 2.0 * Math.PI * (k + 1) / segs;
                        double a2 = 2.0 * Math.PI * (k + 2) / segs;
                        if (clipAddQuad(path, m, vx, vy, vw, vh,
                                cx, 0.004f, -s,
                                cx + 4.3f * (float) Math.cos(a0), 0.004f, -s + 4.3f * (float) Math.sin(a0),
                                cx + 4.3f * (float) Math.cos(a1), 0.004f, -s + 4.3f * (float) Math.sin(a1),
                                cx + 4.3f * (float) Math.cos(a2), 0.004f, -s + 4.3f * (float) Math.sin(a2))) {
                            anyIsl = true;
                        }
                    }
                    if (anyIsl) {
                        pFill.setShader(null);
                        pFill.setColor((islandA << 24) | islandRgb);
                        c.drawPath(path, pFill);
                    }
                }
                if (ringA > 1) {
                    path.reset();
                    boolean anyCurb = false;
                    for (int k = 0; k < segs; k++) {
                        double a0 = 2.0 * Math.PI * k / segs;
                        double a1 = 2.0 * Math.PI * (k + 1) / segs;
                        float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0);
                        float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
                        float drIn = 0.25f + 0.55f * Math.abs(s0);
                        if (clipAddQuad(path, m, vx, vy, vw, vh,
                                cx + 4.25f * c0, 0.007f, -s + 4.25f * s0,
                                cx + (4.25f + drIn) * c0, 0.007f, -s + (4.25f + drIn) * s0,
                                cx + (4.25f + drIn) * c1, 0.007f, -s + (4.25f + drIn) * s1,
                                cx + 4.25f * c1, 0.007f, -s + 4.25f * s1)) {
                            anyCurb = true;
                        }
                        // Outer roundabout curb (excluding N/S main road and E/W side arm entrances)
                        double aMid = 0.5 * (a0 + a1);
                        if (Math.abs(Math.cos(aMid)) > 0.36 && Math.abs(Math.sin(aMid)) > 0.36) {
                            if (clipAddQuad(path, m, vx, vy, vw, vh,
                                    cx + (rOut - drIn) * c0, 0.007f, -s + (rOut - drIn) * s0,
                                    cx + rOut * c0, 0.007f, -s + rOut * s0,
                                    cx + rOut * c1, 0.007f, -s + rOut * s1,
                                    cx + (rOut - drIn) * c1, 0.007f, -s + (rOut - drIn) * s1)) {
                                anyCurb = true;
                            }
                        }
                    }
                    if (anyCurb) {
                        pFill.setShader(null);
                        pFill.setColor((ringA << 24) | ringRgb);
                        c.drawPath(path, pFill);
                    }
                }
                drawVirtualIntersectionArm(c, m, vx, vy, vw, vh, cx - 10.6f, -s, fx, fz, rx, rz, -90f, 4.4f, visA, modelSmoothInit);
                drawVirtualIntersectionArm(c, m, vx, vy, vw, vh, cx + 10.6f, -s, fx, fz, rx, rz, 90f, 4.4f, visA, modelSmoothInit);
            } else {
                if (vi.hasLeft) {
                    drawVirtualIntersectionArm(c, m, vx, vy, vw, vh, roadL + 0.15f, -s, fx, fz, rx, rz,
                            vi.leftAngleDeg, vi.halfLenM, visA, modelSmoothInit);
                }
                if (vi.hasRight) {
                    drawVirtualIntersectionArm(c, m, vx, vy, vw, vh, roadR - 0.15f, -s, fx, fz, rx, rz,
                            vi.rightAngleDeg, vi.halfLenM, visA, modelSmoothInit);
                }
            }
        }
    }

    private void drawVirtualIntersectionMarkings3d(Canvas c, float[] m, float vx, float vy, float vw, float vh, float curve) {
        if (visIntersectionCount <= 0) return;
        for (int ii = 0; ii < visIntersectionCount; ii++) {
            IntersectionTracker.VirtualIntersection vi = visIntersections[ii];
            if (vi == null || vi.alpha <= 0.01f) continue;
            float s = vi.distM;
            float distFade = 1f - smoothRange01(65f, 108f, s);
            float visA = vi.alpha * distFade;
            if (visA <= 0.01f) continue;

            if (vi.hasStopLine) {
                float sStop = s - vi.halfLenM - 1.6f;
                float cxStop = dynPathCenterX(sStop, curve);
                float yawStop = dynPathYawRad(sStop, curve);
                float fxS = (float) Math.sin(yawStop), fzS = -(float) Math.cos(yawStop);
                float rxS = (float) Math.cos(yawStop), rzS = (float) Math.sin(yawStop);
                float rL = modelSmoothInit ? dynAsphaltBoundY(sStop, curve, false) : (0.5f * curve * sStop * sStop - 8.8f);
                float rR = modelSmoothInit ? dynAsphaltBoundY(sStop, curve, true) : (0.5f * curve * sStop * sStop + 8.8f);
                float lat0 = Math.max(rL + 0.35f, cxStop - 5.2f) - cxStop;
                float lat1 = Math.min(rR - 0.35f, cxStop + 5.2f) - cxStop;

                if (lat1 > lat0 + 1.2f) {
                    int stopRgb = lightTheme ? 0x334155 : 0xF5F5F7;
                    int stopA = Math.max(0, Math.min(255, Math.round(235f * visA)));
                    if (stopA > 1) {
                        path.reset();
                        float hw = 0.45f;
                        if (clipAddQuad(path, m, vx, vy, vw, vh,
                                cxStop + rxS * lat0 - fxS * hw, 0.008f, -sStop + rzS * lat0 - fzS * hw,
                                cxStop + rxS * lat1 - fxS * hw, 0.008f, -sStop + rzS * lat1 - fzS * hw,
                                cxStop + rxS * lat1 + fxS * hw, 0.008f, -sStop + rzS * lat1 + fzS * hw,
                                cxStop + rxS * lat0 + fxS * hw, 0.008f, -sStop + rzS * lat0 + fzS * hw)) {
                            pFill.setShader(null);
                            pFill.setColor((stopA << 24) | stopRgb);
                            c.drawPath(path, pFill);
                        }
                    }

                    // Crosswalk zebra stripes just past stop line
                    float sCwMid = s - vi.halfLenM + 0.5f;
                    float cxCw = dynPathCenterX(sCwMid, curve);
                    float yawCw = dynPathYawRad(sCwMid, curve);
                    float fxC = (float) Math.sin(yawCw), fzC = -(float) Math.cos(yawCw);
                    float rxC = (float) Math.cos(yawCw), rzC = (float) Math.sin(yawCw);
                    int cwA = Math.max(0, Math.min(255, Math.round((lightTheme ? 125f : 145f) * visA)));
                    if (cwA > 1) {
                        path.reset();
                        boolean anyCw = false;
                        float cwHalf = 1.15f;
                        for (float u = lat0 + 0.25f; u + 0.58f <= lat1 - 0.15f; u += 1.25f) {
                            float u0 = u, u1 = u + 0.58f;
                            if (clipAddQuad(path, m, vx, vy, vw, vh,
                                    cxCw + rxC * u0 - fxC * cwHalf, 0.007f, -sCwMid + rzC * u0 - fzC * cwHalf,
                                    cxCw + rxC * u1 - fxC * cwHalf, 0.007f, -sCwMid + rzC * u1 - fzC * cwHalf,
                                    cxCw + rxC * u1 + fxC * cwHalf, 0.007f, -sCwMid + rzC * u1 + fzC * cwHalf,
                                    cxCw + rxC * u0 + fxC * cwHalf, 0.007f, -sCwMid + rzC * u0 + fzC * cwHalf)) {
                                anyCw = true;
                            }
                        }
                        if (anyCw) {
                            pFill.setShader(null);
                            pFill.setColor((cwA << 24) | stopRgb);
                            c.drawPath(path, pFill);
                        }
                    }
                }
            }

            if (vi.highlightTurn != 0) {
                float cx = dynPathCenterX(s, curve);
                float yaw = dynPathYawRad(s, curve);
                float fx = (float) Math.sin(yaw), fz = -(float) Math.cos(yaw);
                float rx = (float) Math.cos(yaw), rz = (float) Math.sin(yaw);
                float guideAng = (vi.highlightTurn < 0) ? vi.leftAngleDeg : vi.rightAngleDeg;
                double rad = Math.toRadians(guideAng);
                float dx = (float) Math.cos(rad) * fx + (float) Math.sin(rad) * rx;
                float dz = (float) Math.cos(rad) * fz + (float) Math.sin(rad) * rz;
                float px = -dz, pz = dx;
                int guideRgb = lightTheme ? 0x2563EB : 0x5B8CFF;
                float rw = 1.35f + 0.75f * Math.abs(pz);
                for (float t0 = 0.5f; t0 < 16f; t0 += 4.5f) {
                    float t1 = Math.min(16f, t0 + 4.5f);
                    float f = 1f - smoothRange01(0f, 17f, t0);
                    int aG = Math.max(0, Math.min(255, Math.round(170f * visA * f)));
                    if (aG <= 1) continue;
                    path.reset();
                    if (clipAddQuad(path, m, vx, vy, vw, vh,
                            cx + dx * t0 - px * rw, 0.007f, -s + dz * t0 - pz * rw,
                            cx + dx * t0 + px * rw, 0.007f, -s + dz * t0 + pz * rw,
                            cx + dx * t1 + px * rw, 0.007f, -s + dz * t1 + pz * rw,
                            cx + dx * t1 - px * rw, 0.007f, -s + dz * t1 - pz * rw)) {
                        pFill.setShader(null);
                        pFill.setColor((aG << 24) | guideRgb);
                        c.drawPath(path, pFill);
                    }
                }
            }
        }
    }

    private void drawFeatheredPath3d(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                     float curve, float sEnd, boolean hasLead,
                                     int edgeRgb, int coreRgb, int aMax) {
        if (sEnd <= -20f || aMax <= 0) return;
        float frontSpan = hasLead ? Math.max(3.5f, Math.min(9.0f, (sEnd - 2f) * 0.32f)) : 28f;
        float fadeStart = Math.max(-2f, sEnd - frontSpan);
        float fadeMid = fadeStart + (sEnd - fadeStart) * 0.5f;

        int nS = 0;
        for (float bs : PATH_BASE_S) {
            if (bs < sEnd - 0.15f && nS < 28) pathS[nS++] = bs;
        }
        if (fadeStart > -23.5f && fadeStart < sEnd - 0.15f && nS < 29) pathS[nS++] = fadeStart;
        if (fadeMid > -23.5f && fadeMid < sEnd - 0.15f && nS < 30) pathS[nS++] = fadeMid;
        pathS[nS++] = sEnd;

        // Sort & dedupe stations in-place
        for (int i = 1; i < nS; i++) {
            float v = pathS[i];
            int j = i - 1;
            while (j >= 0 && pathS[j] > v) {
                pathS[j + 1] = pathS[j];
                j--;
            }
            pathS[j + 1] = v;
        }
        int uniq = 1;
        for (int i = 1; i < nS; i++) {
            if (pathS[i] - pathS[uniq - 1] >= 0.15f) {
                pathS[uniq++] = pathS[i];
            } else if (i == nS - 1) {
                pathS[uniq - 1] = pathS[i];
            }
        }
        nS = uniq;
        if (nS < 2) return;

        float latScale = dynPathLatScale();
        int nPts = 0;
        for (int si = 0; si < nS - 1; si++) {
            float s0 = pathS[si], s1 = pathS[si + 1];
            float la0 = pathLongAlpha(s0, fadeStart, sEnd) * aMax;
            float la1 = pathLongAlpha(s1, fadeStart, sEnd) * aMax;
            if (la0 <= 0.1f && la1 <= 0.1f) continue;

            float cx0 = dynPathCenterX(s0, curve), cx1 = dynPathCenterX(s1, curve);
            float th0 = dynPathYawRad(s0, curve), th1 = dynPathYawRad(s1, curve);
            float cos0 = (float) Math.cos(th0), sin0 = (float) Math.sin(th0);
            float cos1 = (float) Math.cos(th1), sin1 = (float) Math.sin(th1);

            for (int li = 0; li < PATH_LAT_X.length - 1; li++) {
                float lx0 = PATH_LAT_X[li] * latScale, lx1 = PATH_LAT_X[li + 1] * latScale;
                float aL0 = la0 * PATH_LAT_A[li], aR0 = la0 * PATH_LAT_A[li + 1];
                float aL1 = la1 * PATH_LAT_A[li], aR1 = la1 * PATH_LAT_A[li + 1];
                float cL = PATH_LAT_C[li], cR = PATH_LAT_C[li + 1];
                nPts = emitClippedGradientQuad(m, vx, vy, vw, vh,
                        cx0 + lx0 * cos0, -s0 + lx0 * sin0, aL0, cL,
                        cx0 + lx1 * cos0, -s0 + lx1 * sin0, aR0, cR,
                        cx1 + lx1 * cos1, -s1 + lx1 * sin1, aR1, cR,
                        cx1 + lx0 * cos1, -s1 + lx0 * sin1, aL1, cL,
                        edgeRgb, coreRgb, nPts);
            }
        }
        if (nPts >= 3) {
            pFill.setShader(null);
            pFill.setColor(0xFFFFFFFF);
            c.drawVertices(Canvas.VertexMode.TRIANGLES, nPts * 2, ribbonVerts, 0,
                    null, 0, ribbonColors, 0, null, 0, 0, pFill);
        }
    }

    private void drawRoad3d(Canvas c, HudState s, float[] vz, String gear, int spd) {
        float vx = vz[0], vy = vz[1], vw = vz[2], vh = vz[3];
        float curve = curEffCurve;
        float[] m = camVpMat;

        float dynW = modelSmoothInit ? modelRoadBlend : 0f;
        float fixedW = 1f - dynW;

        float[] bandFade = {1.0f, 0.55f, 0.22f};
        float[][] bands = {{-48f, 44f}, {44f, 76f}, {76f, 112f}};

        // 1. Main road asphalt (fixed fallback and/or dynamic Comma modelV2)
        if (fixedW > 0.01f) {
            int roadC0 = scaleAlpha(lightTheme ? 0x16334155 : 0x10FFFFFF, fixedW);
            int roadC1 = scaleAlpha(lightTheme ? 0x0B334155 : 0x07FFFFFF, fixedW);
            fillRoadBand(c, m, vx, vy, vw, vh, curve, -48f, 44f, -8.8f, 8.8f, roadC0, 8f);
            fillRoadBand(c, m, vx, vy, vw, vh, curve, 44f, 118f, -8.8f, 8.8f, roadC1, 14f);
        }
        if (dynW > 0.01f) {
            int roadC0 = scaleAlpha(lightTheme ? 0x16334155 : 0x10FFFFFF, dynW);
            int roadC1 = scaleAlpha(lightTheme ? 0x0B334155 : 0x07FFFFFF, dynW);
            fillDynamicRoadBand(c, m, vx, vy, vw, vh, curve, -48f, 44f, roadC0, 8f);
            fillDynamicRoadBand(c, m, vx, vy, vw, vh, curve, 44f, 108f, roadC1, 14f);
        }

        // 1b. Virtual intersections asphalt, curbs & side-arm centerlines (under main road markings & path carpet)
        drawVirtualIntersections3d(c, m, vx, vy, vw, vh, curve);

        // 2a. Fixed fallback lane & boundary lines (with intersection gap openings)
        if (fixedW > 0.01f) {
            int[][] lineRgbA = lightTheme
                    ? new int[][]{{148, 156, 170, 128}, {100, 110, 128, 155}, {68, 78, 96, 220}}
                    : new int[][]{{160, 164, 172, 120}, {230, 232, 236, 150}, {245, 245, 247, 232}};
            float[] lats = {8.75f, 5.25f, 1.75f};
            float[] widths = {0.06f, 0.06f, 0.075f};
            float[] fixedFade = {1.0f, 0.52f, 0.18f};
            float[][] fixedBands = {{-48f, 44f}, {44f, 86f}, {86f, 128f}};

            for (int k = 0; k < 3; k++) {
                int baseRgb = (lineRgbA[k][0] << 16) | (lineRgbA[k][1] << 8) | lineRgbA[k][2];
                int baseA = Math.round(lineRgbA[k][3] * fixedW);
                if (baseA <= 1) continue;
                boolean dashed = (k == 1);
                for (int b = 0; b < 3; b++) {
                    int col = (Math.round(baseA * fixedFade[b]) << 24) | baseRgb;
                    path.reset();
                    boolean any = false;
                    if (!dashed) {
                        for (int i = 0; i < ROAD_3D_S.length - 1; i++) {
                            float s0 = Math.max(fixedBands[b][0], ROAD_3D_S[i]);
                            float s1 = Math.min(fixedBands[b][1], ROAD_3D_S[i + 1]);
                            if (s1 <= s0 + 0.01f) continue;
                            float cx0 = 0.5f * curve * s0 * s0, cx1 = 0.5f * curve * s1 * s1;
                            float cos0 = (float) Math.cos(curve * s0), sin0 = (float) Math.sin(curve * s0);
                            float cos1 = (float) Math.cos(curve * s1), sin1 = (float) Math.sin(curve * s1);
                            for (int side = -1; side <= 1; side += 2) {
                                int gapSide = (k == 0) ? side : 0;
                                if (findIntersectingGap(s0, s1, gapSide, interGapTmp)) {
                                    float sMid = 0.5f * (s0 + s1);
                                    if (sMid >= interGapTmp[0] && sMid <= interGapTmp[1]) continue;
                                }
                                float lat = side * lats[k], w = widths[k];
                                if (clipAddQuad(path, m, vx, vy, vw, vh,
                                        cx0 + (lat - w) * cos0, 0.005f, -s0 + (lat - w) * sin0,
                                        cx0 + (lat + w) * cos0, 0.005f, -s0 + (lat + w) * sin0,
                                        cx1 + (lat + w) * cos1, 0.005f, -s1 + (lat + w) * sin1,
                                        cx1 + (lat - w) * cos1, 0.005f, -s1 + (lat - w) * sin1)) {
                                    any = true;
                                }
                            }
                        }
                    } else {
                        float dashLen = 3.5f, period = 7.0f;
                        float shift = phase % period;
                        float sStart = (float) Math.floor((fixedBands[b][0] + shift) / period) * period - shift;
                        for (float ds = sStart; ds < fixedBands[b][1]; ds += period) {
                            float s0 = Math.max(fixedBands[b][0], ds);
                            float s1 = Math.min(fixedBands[b][1], ds + dashLen);
                            if (s1 <= s0 + 0.05f) continue;
                            if (findIntersectingGap(s0, s1, 0, interGapTmp)) {
                                float sMid = 0.5f * (s0 + s1);
                                if (sMid >= interGapTmp[0] && sMid <= interGapTmp[1]) continue;
                            }
                            float cx0 = 0.5f * curve * s0 * s0, cx1 = 0.5f * curve * s1 * s1;
                            float cos0 = (float) Math.cos(curve * s0), sin0 = (float) Math.sin(curve * s0);
                            float cos1 = (float) Math.cos(curve * s1), sin1 = (float) Math.sin(curve * s1);
                            for (int side = -1; side <= 1; side += 2) {
                                float lat = side * lats[k], w = widths[k];
                                if (clipAddQuad(path, m, vx, vy, vw, vh,
                                        cx0 + (lat - w) * cos0, 0.006f, -s0 + (lat - w) * sin0,
                                        cx0 + (lat + w) * cos0, 0.006f, -s0 + (lat + w) * sin0,
                                        cx1 + (lat + w) * cos1, 0.006f, -s1 + (lat + w) * sin1,
                                        cx1 + (lat - w) * cos1, 0.006f, -s1 + (lat - w) * sin1)) {
                                    any = true;
                                }
                            }
                        }
                    }
                    if (any) {
                        pFill.setShader(null);
                        pFill.setColor(col);
                        c.drawPath(path, pFill);
                    }
                }
            }
        }

        // 2b. Live Comma modelV2 4 lane lines & 2 roadEdges (with intersection gap openings)
        if (dynW > 0.01f) {
            int egoRgb = lightTheme ? 0x444E60 : 0xF5F5F7;
            int outerRgb = lightTheme ? 0x646E80 : 0xE6E8EC;
            for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                float probVis = smoothRange01(0.18f, 0.72f, smoothLaneProb[li]) * dynW;
                if (probVis <= 0.02f) continue;
                boolean inner = (li == 1 || li == 2);
                int baseRgb = inner ? egoRgb : outerRgb;
                int maxA = inner ? (lightTheme ? 220 : 232) : (lightTheme ? 155 : 165);
                float hw = inner ? 0.078f : 0.062f;
                drawDynamicLine3d(c, m, vx, vy, vw, vh, curve, smoothLaneY[li], hw, !inner,
                        inner ? 0.005f : 0.006f, baseRgb, Math.round(maxA * probVis), bandFade, bands, 0);
            }

            int edgeRgb = lightTheme ? 0xDC2626 : 0xEE4B4B;
            for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                float eVis = smoothRange01(0.12f, 0.65f, smoothEdgeConf[ei]) * dynW;
                if (eVis <= 0.02f) continue;
                int gapSide = (ei == 0) ? -1 : 1;
                // Subtle boundary glow + crisp coral-red road edge line
                drawDynamicLine3d(c, m, vx, vy, vw, vh, curve, smoothEdgeY[ei], 0.20f, false,
                        0.004f, edgeRgb, Math.round((lightTheme ? 32f : 42f) * eVis), bandFade, bands, gapSide);
                drawDynamicLine3d(c, m, vx, vy, vw, vh, curve, smoothEdgeY[ei], 0.095f, false,
                        0.007f, edgeRgb, Math.round((lightTheme ? 185f : 215f) * eVis), bandFade, bands, gapSide);
            }
        }

        // 3. Ego Autopilot path carpet (3D metric [-1.62m..+1.62m] along curve)
        boolean hasLead = leadAlpha > 0.01f && smoothLeadDist > 0.5f;
        float leadS = 2.2f + (hasLead ? (smoothLeadDist <= 30f ? smoothLeadDist : 30f + (smoothLeadDist - 30f) * 0.7f) : 0f);
        boolean crit = hasLead && smoothLeadDist <= 12f, close = hasLead && smoothLeadDist <= 18f;
        if ("D".equals(gear) || "R".equals(gear)) {
            boolean apPath = s.isCruiseEngaged() || s.isSteeringEngaged();
            float sEnd = hasLead ? Math.max(3.5f, leadS - 1.6f) : 82f;
            int rgb = lightTheme
                    ? (crit ? 0xDC2626 : (close ? 0xD97706 : (apPath ? 0x2563EB : 0x475569)))
                    : (crit ? 0xE31937 : (close ? 0xF5A623 : (apPath ? 0x3E6AE1 : 0xC8CDD7)));
            int coreRgb = (apPath && !close) ? blendRgb(rgb, lightTheme ? 0x60A5FA : 0x74B3FF, 0.28f) : rgb;
            int aMax = lightTheme ? ((apPath || close) ? 195 : 72) : ((apPath || close) ? 185 : 58);
            drawFeatheredPath3d(c, m, vx, vy, vw, vh, curve, sEnd, hasLead, rgb, coreRgb, aMax);
        }

        // 3b. Virtual intersection stop bar, crosswalk zebra & TBT turn guide ribbon (crisp above road & path)
        drawVirtualIntersectionMarkings3d(c, m, vx, vy, vw, vh, curve);

        // 4. Stabilized neighboring vehicles + lead vehicle sorted farthest-first by 3D clip depth
        int trCount = trafficTracker.getVisibleTracks(visTracks);
        int n = (hasLead ? 1 : 0) + trCount;
        float[] wxA = new float[n], wzA = new float[n], yawA = new float[n], cwA = new float[n], alphaA = new float[n];
        int[] clA = new int[n];
        boolean[] isLeadA = new boolean[n];
        TrafficTracker.Track[] trackA = new TrafficTracker.Track[n];
        int cnt = 0;
        for (int i = 0; i < trCount; i++) {
            TrafficTracker.Track trk = visTracks[i];
            float d = trk.d, y = trk.y;
            float sv = 2.2f + (d >= 0f ? (d <= 30f ? d : 30f + (d - 30f) * 0.7f) : d);
            float th = dynPathYawRad(sv, curve);
            float cxRef = dynPathCenterX(sv, curve);
            float wx = cxRef + y * (float) Math.cos(th);
            float wz = -sv + y * (float) Math.sin(th);
            float cw = m[3]*wx + m[7]*0f + m[11]*wz + m[15];
            if (cw < 1.2f) continue;
            wxA[cnt] = wx; wzA[cnt] = wz; yawA[cnt] = th; cwA[cnt] = cw;
            alphaA[cnt] = trk.visAlpha;
            clA[cnt] = trk.brakeOn ? 2 : (s.headLamp ? 1 : 0);
            trackA[cnt] = trk;
            cnt++;
        }
        if (hasLead) {
            float sv = leadS, y = smoothLeadY, th = dynPathYawRad(sv, curve);
            float cxRef = dynPathCenterX(sv, curve);
            float wx = cxRef + y * (float) Math.cos(th);
            float wz = -sv + y * (float) Math.sin(th);
            float cw = m[3]*wx + m[7]*0f + m[11]*wz + m[15];
            if (cw >= 1.2f) {
                wxA[cnt] = wx; wzA[cnt] = wz; yawA[cnt] = th; cwA[cnt] = cw;
                alphaA[cnt] = leadAlpha;
                clA[cnt] = leadBrakeOn ? 2 : (s.headLamp ? 1 : 0);
                isLeadA[cnt] = true;
                cnt++;
            }
        }
        for (int i = 1; i < cnt; i++) {
            for (int j = i; j > 0 && cwA[j] > cwA[j - 1]; j--) {
                float tf;
                tf = wxA[j]; wxA[j] = wxA[j-1]; wxA[j-1] = tf;
                tf = wzA[j]; wzA[j] = wzA[j-1]; wzA[j-1] = tf;
                tf = yawA[j]; yawA[j] = yawA[j-1]; yawA[j-1] = tf;
                tf = cwA[j]; cwA[j] = cwA[j-1]; cwA[j-1] = tf;
                tf = alphaA[j]; alphaA[j] = alphaA[j-1]; alphaA[j-1] = tf;
                int ti = clA[j]; clA[j] = clA[j-1]; clA[j-1] = ti;
                boolean tb = isLeadA[j]; isLeadA[j] = isLeadA[j-1]; isLeadA[j-1] = tb;
                TrafficTracker.Track tt = trackA[j]; trackA[j] = trackA[j-1]; trackA[j-1] = tt;
            }
        }

        boolean nav = navReady();
        float tagX = 0f, tagY = 0f;
        boolean showTag = false;
        for (int i = 0; i < cnt; i++) {
            float wx = wxA[i], wz = wzA[i], th = yawA[i], cw = cwA[i];
            float dxCam = wx - camEyeX, dyCam = camEyeY, dzCam = wz - camEyeZ;
            float horiz = (float) Math.hypot(dxCam, dzCam);
            float elevDeg = (float) Math.toDegrees(Math.atan2(dyCam, Math.max(0.1f, horiz)));
            double camAzRad = Math.atan2(dxCam, -dzCam);
            double relDeg = Math.toDegrees(camAzRad - th);
            while (relDeg > 180.0) relDeg -= 360.0;
            while (relDeg < -180.0) relDeg += 360.0;

            float depthAlpha = Math.max(0.35f, Math.min(1f, 1.25f - cw / 115f));
            float alpha = depthAlpha * alphaA[i];
            if (alpha <= 0.01f) continue;
            boolean drewNav = false;
            if (nav && Math.abs(relDeg) <= 25.0 && elevDeg <= 19f) {
                float rx = wx - 2.10f * (float) Math.sin(th);
                float rz = wz + 2.10f * (float) Math.cos(th);
                float rcw = m[3]*rx + m[7]*0f + m[11]*rz + m[15];
                if (rcw >= 1.2f) {
                    float rcx = m[0]*rx + m[4]*0f + m[8]*rz + m[12];
                    float rcy = m[1]*rx + m[5]*0f + m[9]*rz + m[13];
                    float ru = vx + vw * (0.5f + 0.5f * rcx / rcw);
                    float rv = vy + vh * (0.5f - 0.5f * rcy / rcw);
                    float pxPerM = (0.5f * vw * Math.abs(camProjScaleX)) / rcw;
                    TrafficTracker.Track trk = trackA[i];
                    int nIdx = TrafficTracker.hysteresisYawIndex(relDeg, trk != null ? trk.lastNavIdx : leadNavIdx);
                    int pIdx = TrafficTracker.hysteresisPitchSet(navPitches, elevDeg, trk != null ? trk.lastPitchIdx : leadPitchIdx);
                    if (trk != null) {
                        trk.lastNavIdx = nIdx;
                        trk.lastPitchIdx = pIdx;
                    } else {
                        leadNavIdx = nIdx;
                        leadPitchIdx = pIdx;
                    }
                    NavSprite sp = navSets[pIdx][nIdx];
                    Paint tp = isLeadA[i] ? (lightTheme ? pTintLeadLight : pTintLead) : (lightTheme ? pTintOtherLight : pTintOther);
                    drawNav(c, sp, ru, rv, pxPerM / sp.ppm, tp, clA[i], alpha);
                    drewNav = true;
                }
            }
            if (!drewNav) {
                drawFacetedCar3d(c, m, vx, vy, vw, vh, wx, wz, th, isLeadA[i], clA[i], alpha);
            }
            if (isLeadA[i]) {
                float lx = m[0]*wx + m[4]*1.92f + m[8]*wz + m[12];
                float ly = m[1]*wx + m[5]*1.92f + m[9]*wz + m[13];
                float lw = m[3]*wx + m[7]*1.92f + m[11]*wz + m[15];
                if (lw >= 1.2f) {
                    tagX = vx + vw * (0.5f + 0.5f * lx / lw);
                    tagY = vy + vh * (0.5f - 0.5f * ly / lw);
                    showTag = true;
                }
            }
        }
        if (showTag) {
            String t = Math.round(smoothLeadDist) + " m";
            float size = vw / 30f;
            float tw = measure(t, size, true);
            int tagCol = themeColor(crit ? 0xFFFF4D63 : (close ? 0xFFF5A623 : 0xFFC9CBD1), lightTheme);
            text(c, t, tagX - tw / 2f, tagY, size, true, withAlpha(tagCol, leadAlpha));
        }
    }

    private void drawFacetedQuad(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                 float cx, float cz, float cosT, float sinT,
                                 float x0, float y0, float z0, float x1, float y1, float z1,
                                 float x2, float y2, float z2, float x3, float y3, float z3,
                                 int color) {
        path.reset();
        boolean ok = clipAddQuad(path, m, vx, vy, vw, vh,
                cx + x0 * cosT - z0 * sinT, y0, cz + x0 * sinT + z0 * cosT,
                cx + x1 * cosT - z1 * sinT, y1, cz + x1 * sinT + z1 * cosT,
                cx + x2 * cosT - z2 * sinT, y2, cz + x2 * sinT + z2 * cosT,
                cx + x3 * cosT - z3 * sinT, y3, cz + x3 * sinT + z3 * cosT);
        if (ok) {
            pFill.setShader(null);
            pFill.setColor(color);
            c.drawPath(path, pFill);
        }
    }

    private boolean isFaceVisible(float cx, float cz, float cosT, float sinT,
                                  float lcx, float lcy, float lcz, float lnx, float lny, float lnz) {
        float px = cx + lcx * cosT - lcz * sinT;
        float pz = cz + lcx * sinT + lcz * cosT;
        float nx = lnx * cosT - lnz * sinT;
        float nz = lnx * sinT + lnz * cosT;
        return (camEyeX - px) * nx + (camEyeY - lcy) * lny + (camEyeZ - pz) * nz > 0f;
    }

    private void drawFacetedCar3d(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                  float cx, float cz, float th, boolean isLead, int lamp, float alpha) {
        float cosT = (float) Math.cos(th), sinT = (float) Math.sin(th);
        float hw = 0.90f, zf = -2.18f, zr = 2.18f;
        int shCol = (Math.round((lightTheme ? 72 : 135) * alpha) << 24);
        drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                -hw * 1.12f, 0.01f, zf * 1.06f, hw * 1.12f, 0.01f, zf * 1.06f,
                hw * 1.12f, 0.01f, zr * 1.06f, -hw * 1.12f, 0.01f, zr * 1.06f, shCol);

        int cTop = isLead ? (lightTheme ? 0xCFD8E3 : 0xD2D7E2) : (lightTheme ? 0x9BA6B8 : 0x8F97A6);
        int cSide = isLead ? (lightTheme ? 0xAEBACB : 0x9CA3B2) : (lightTheme ? 0x7D889B : 0x6D7482);
        int cRear = isLead ? (lightTheme ? 0x96A3B6 : 0x7A8190) : (lightTheme ? 0x6A7588 : 0x565C69);
        int cGlass = lightTheme ? 0x263142 : 0x161B26;
        int aByte = Math.max(0, Math.min(255, Math.round(alpha * 255f))) << 24;

        // Lower body sides (front -Z, rear +Z, left -X, right +X) + hood/trunk deck
        if (isFaceVisible(cx, cz, cosT, sinT, 0f, 0.54f, zf, 0f, 0f, -1f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw, 0.20f, zf, hw, 0.20f, zf, hw, 0.86f, zf + 0.14f, -hw, 0.86f, zf + 0.14f, aByte | cSide);
            int hlCol = (lamp > 0) ? (aByte | 0xE6F1FF) : (aByte | 0x9CA3AF);
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw * 0.88f, 0.54f, zf + 0.02f, -hw * 0.44f, 0.54f, zf + 0.02f, -hw * 0.44f, 0.68f, zf + 0.05f, -hw * 0.88f, 0.68f, zf + 0.05f, hlCol);
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    hw * 0.44f, 0.54f, zf + 0.02f, hw * 0.88f, 0.54f, zf + 0.02f, hw * 0.88f, 0.68f, zf + 0.05f, hw * 0.44f, 0.68f, zf + 0.05f, hlCol);
        }
        if (isFaceVisible(cx, cz, cosT, sinT, 0f, 0.54f, zr, 0f, 0f, 1f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw, 0.22f, zr, hw, 0.22f, zr, hw, 0.94f, zr - 0.10f, -hw, 0.94f, zr - 0.10f, aByte | cRear);
            if (lamp > 0) {
                int tlCol = aByte | (lamp >= 2 ? 0xFF3344 : 0xD92B3E);
                drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                        -hw * 0.86f, 0.66f, zr - 0.01f, -hw * 0.36f, 0.66f, zr - 0.01f, -hw * 0.36f, 0.80f, zr - 0.03f, -hw * 0.86f, 0.80f, zr - 0.03f, tlCol);
                drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                        hw * 0.36f, 0.66f, zr - 0.01f, hw * 0.86f, 0.66f, zr - 0.01f, hw * 0.86f, 0.80f, zr - 0.03f, hw * 0.36f, 0.80f, zr - 0.03f, tlCol);
            }
        }
        if (isFaceVisible(cx, cz, cosT, sinT, -hw, 0.54f, 0f, -1f, 0f, 0f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw, 0.20f, zf, -hw, 0.22f, zr, -hw, 0.94f, zr - 0.10f, -hw, 0.86f, zf + 0.14f, aByte | cSide);
        }
        if (isFaceVisible(cx, cz, cosT, sinT, hw, 0.54f, 0f, 1f, 0f, 0f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    hw, 0.20f, zf, hw, 0.22f, zr, hw, 0.94f, zr - 0.10f, hw, 0.86f, zf + 0.14f, aByte | cSide);
        }
        drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                -hw, 0.86f, zf + 0.14f, hw, 0.86f, zf + 0.14f, hw, 0.94f, zr - 0.10f, -hw, 0.94f, zr - 0.10f, aByte | cTop);

        // Cabin greenhouse + roof
        float gw = 0.72f, gzf = -0.78f, gzr = 1.48f, gtop = 1.42f;
        if (isFaceVisible(cx, cz, cosT, sinT, 0f, 1.15f, -0.98f, 0f, 0.45f, -0.89f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw * 0.90f, 0.88f, -1.16f, hw * 0.90f, 0.88f, -1.16f, gw, gtop, gzf, -gw, gtop, gzf, aByte | cGlass);
        }
        if (isFaceVisible(cx, cz, cosT, sinT, 0f, 1.15f, 1.72f, 0f, 0.45f, 0.89f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw * 0.90f, 0.94f, 1.94f, hw * 0.90f, 0.94f, 1.94f, gw, gtop, gzr, -gw, gtop, gzr, aByte | cGlass);
        }
        if (isFaceVisible(cx, cz, cosT, sinT, -0.80f, 1.15f, 0.35f, -0.92f, 0.38f, 0f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    -hw * 0.90f, 0.88f, -1.16f, -hw * 0.90f, 0.94f, 1.94f, -gw, gtop, gzr, -gw, gtop, gzf, aByte | cGlass);
        }
        if (isFaceVisible(cx, cz, cosT, sinT, 0.80f, 1.15f, 0.35f, 0.92f, 0.38f, 0f)) {
            drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                    hw * 0.90f, 0.88f, -1.16f, hw * 0.90f, 0.94f, 1.94f, gw, gtop, gzr, gw, gtop, gzf, aByte | cGlass);
        }
        drawFacetedQuad(c, m, vx, vy, vw, vh, cx, cz, cosT, sinT,
                -gw, gtop, gzf, gw, gtop, gzf, gw, gtop, gzr, -gw, gtop, gzr, aByte | cTop);
    }

    private void drawRoad(Canvas c, HudState s, float[] vz, String gear, int spd, boolean drawEgo) {
        float vx = vz[0], vy = vz[1], vw = vz[2], vh = vz[3];
        float curve = curEffCurve;

        final float bottom = vy + vh, horizon = vy + vh * 0.38f, bottomV = vy + vh * 0.985f;
        final float tanP = (float) Math.tan(Math.toRadians(EGO_PITCH_DEG));
        final float kx = (bottomV - horizon) / tanP;
        final float egoWpx = Math.min(vw * 0.165f, vh * 0.27f) * 1.13f;
        final float egoD = 1.9f * kx / egoWpx;
        camU0 = vx + vw * 0.52f;
        camKx = kx;
        camEgoD = egoD;
        camH = egoD * tanP;
        camHorizon = horizon;
        camCurve = curve;
        camBendPivot = drawEgo ? egoD : (egoD * 1.287f);
        camChaseSlope = drawEgo ? 0f : (0.522f * (float) Math.tan(Math.toRadians(curChaseYawDeg)));
        final float near = kx * camH / (bottom - horizon);

        float[] xs = roadXs;
        for (int i = 0; i <= 24; i++) xs[i] = near + 120f * (i / 24f) * (i / 24f);

        if (!lineShadersBuilt || lineShadersLight != lightTheme) {
            lineShadersBuilt = true;
            lineShadersLight = lightTheme;
            int[][] rgbA = lightTheme
                    ? new int[][]{{148, 156, 170, 130}, {100, 110, 128, 150}, {68, 78, 96, 215}}
                    : new int[][]{{160, 164, 172, 128}, {230, 232, 236, 140}, {245, 245, 247, 230}};
            for (int k = 0; k < 3; k++) {
                int col = (rgbA[k][0] << 16) | (rgbA[k][1] << 8) | rgbA[k][2];
                lineShaders[k] = new LinearGradient(0f, bottom, 0f, horizon,
                        new int[]{(rgbA[k][3] << 24) | col, (Math.round(rgbA[k][3] * 0.08f) << 24) | col},
                        new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            }
            int[] roadCols = lightTheme
                    ? new int[]{0x00334155, 0x0C334155, 0x16334155}
                    : new int[]{0x00FFFFFF, 0x05FFFFFF, 0x09FFFFFF};
            roadShader = new LinearGradient(0f, camV(xs[24]), 0f, bottom,
                    roadCols, new float[]{0f, 0.35f, 1f}, Shader.TileMode.CLAMP);
        }

        float dynW = modelSmoothInit ? modelRoadBlend : 0f;
        float fixedW = 1f - dynW;
        if (fixedW > 0.01f) {
            path.reset();
            for (int i = 0; i < xs.length; i++) {
                if (i == 0) path.moveTo(camU(xs[i], -9f), camV(xs[i]));
                else path.lineTo(camU(xs[i], -9f), camV(xs[i]));
            }
            for (int i = xs.length - 1; i >= 0; i--) path.lineTo(camU(xs[i], 9f), camV(xs[i]));
            path.close();
            pFill.setAlpha(Math.round(255f * fixedW));
            pFill.setShader(roadShader);
            c.drawPath(path, pFill);
            pFill.setAlpha(255);

            float[][] styles = {{9.0f, 0.06f, 0f}, {5.4f, 0.055f, 1f}, {1.8f, 0.07f, 0f}};
            for (int k = 0; k < 3; k++) {
                path.reset();
                boolean dashed = styles[k][2] > 0f;
                for (int side = -1; side <= 1; side += 2) {
                    float lat = side * styles[k][0], w = styles[k][1];
                    for (int i = 0; i < xs.length - 1; i++) {
                        float x0 = xs[i], x1 = xs[i + 1];
                        if (dashed && (((int) Math.floor((x0 + phase) / 3.5f)) & 1) != 0) continue;
                        float v0 = camV(x0), v1 = camV(x1);
                        path.moveTo(camU(x0, lat - w), v0);
                        path.lineTo(camU(x0, lat + w), v0);
                        path.lineTo(camU(x1, lat + w), v1);
                        path.lineTo(camU(x1, lat - w), v1);
                        path.close();
                    }
                }
                pFill.setAlpha(Math.round(255f * fixedW));
                pFill.setShader(lineShaders[k]);
                c.drawPath(path, pFill);
                pFill.setAlpha(255);
            }
        }
        if (dynW > 0.01f) {
            path.reset();
            for (int i = 0; i < xs.length; i++) {
                float x = xs[i];
                float ly = camChaseSlope * (x - camBendPivot) + dynAsphaltBoundY(x - camBendPivot, curve, false);
                if (i == 0) path.moveTo(camU0 + camKx * (ly / x), camV(x));
                else path.lineTo(camU0 + camKx * (ly / x), camV(x));
            }
            for (int i = xs.length - 1; i >= 0; i--) {
                float x = xs[i];
                float ry = camChaseSlope * (x - camBendPivot) + dynAsphaltBoundY(x - camBendPivot, curve, true);
                path.lineTo(camU0 + camKx * (ry / x), camV(x));
            }
            path.close();
            pFill.setAlpha(Math.round(255f * dynW));
            pFill.setShader(roadShader);
            c.drawPath(path, pFill);
            pFill.setAlpha(255);

            for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                float vis = smoothRange01(0.18f, 0.72f, smoothLaneProb[li]) * dynW;
                if (vis <= 0.02f) continue;
                boolean inner = (li == 1 || li == 2);
                float w = inner ? 0.075f : 0.058f;
                path.reset();
                for (int i = 0; i < xs.length - 1; i++) {
                    float x0 = xs[i], x1 = xs[i + 1];
                    if (!inner && (((int) Math.floor((x0 + phase) / 3.5f)) & 1) != 0) continue;
                    float y0 = camChaseSlope * (x0 - camBendPivot) + ModelRoadGeometry.evalY(smoothLaneY[li], x0 - camBendPivot, curve);
                    float y1 = camChaseSlope * (x1 - camBendPivot) + ModelRoadGeometry.evalY(smoothLaneY[li], x1 - camBendPivot, curve);
                    float v0 = camV(x0), v1 = camV(x1);
                    path.moveTo(camU0 + camKx * ((y0 - w) / x0), v0);
                    path.lineTo(camU0 + camKx * ((y0 + w) / x0), v0);
                    path.lineTo(camU0 + camKx * ((y1 + w) / x1), v1);
                    path.lineTo(camU0 + camKx * ((y1 - w) / x1), v1);
                    path.close();
                }
                pFill.setAlpha(Math.round(255f * vis));
                pFill.setShader(lineShaders[inner ? 2 : 1]);
                c.drawPath(path, pFill);
                pFill.setAlpha(255);
            }
            pFill.setShader(null);
            int edgeCol = withAlpha(lightTheme ? 0xDC2626 : 0xEE4B4B, 1f);
            for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                float eVis = smoothRange01(0.12f, 0.65f, smoothEdgeConf[ei]) * dynW;
                if (eVis <= 0.02f) continue;
                float w = 0.085f;
                path.reset();
                for (int i = 0; i < xs.length - 1; i++) {
                    float x0 = xs[i], x1 = xs[i + 1];
                    float y0 = camChaseSlope * (x0 - camBendPivot) + ModelRoadGeometry.evalY(smoothEdgeY[ei], x0 - camBendPivot, curve);
                    float y1 = camChaseSlope * (x1 - camBendPivot) + ModelRoadGeometry.evalY(smoothEdgeY[ei], x1 - camBendPivot, curve);
                    float v0 = camV(x0), v1 = camV(x1);
                    path.moveTo(camU0 + camKx * ((y0 - w) / x0), v0);
                    path.lineTo(camU0 + camKx * ((y0 + w) / x0), v0);
                    path.lineTo(camU0 + camKx * ((y1 + w) / x1), v1);
                    path.lineTo(camU0 + camKx * ((y1 - w) / x1), v1);
                    path.close();
                }
                pFill.setColor(withAlpha(edgeCol, (lightTheme ? 0.72f : 0.84f) * eVis));
                c.drawPath(path, pFill);
            }
        }
        pFill.setShader(null);

        boolean hasLead = leadAlpha > 0.01f && smoothLeadDist > 0.5f;
        float leadX = hasLead ? camX(egoD, smoothLeadDist) : 0f;
        boolean crit = hasLead && smoothLeadDist <= 12f, close = hasLead && smoothLeadDist <= 18f;
        if ("D".equals(gear) || "R".equals(gear)) {
            boolean apPath = s.isCruiseEngaged() || s.isSteeringEngaged();
            float end = Math.max(near + 0.5f, hasLead ? leadX - 1.5f : near + 70f);
            int rgb = lightTheme
                    ? (crit ? 0xDC2626 : (close ? 0xD97706 : (apPath ? 0x2563EB : 0x475569)))
                    : (crit ? 0xE31937 : (close ? 0xF5A623 : (apPath ? 0x3E6AE1 : 0xC8CDD7)));
            int coreRgb = (apPath && !close) ? blendRgb(rgb, lightTheme ? 0x60A5FA : 0x74B3FF, 0.28f) : rgb;
            int aMax = lightTheme ? ((apPath || close) ? 185 : 70) : ((apPath || close) ? 175 : 56);
            float fSpan = hasLead ? Math.max(2.5f, (end - near) * 0.35f) : Math.max(12f, (end - near) * 0.42f);
            float fStart = Math.max(near, end - fSpan);

            int nPts = 0;
            for (int i = 0; i < xs.length - 1; i++) {
                float x0 = xs[i];
                if (x0 >= end - 0.05f) break;
                float x1 = Math.min(end, xs[i + 1]);
                float v0 = camV(x0), v1 = camV(x1);
                float fa0 = x0 <= fStart ? 1f : (end - x0) / Math.max(0.1f, end - fStart);
                float fa1 = x1 <= fStart ? 1f : (end - x1) / Math.max(0.1f, end - fStart);
                float la0 = fa0 * fa0 * aMax * (i == 0 ? 0.55f : 1f);
                float la1 = fa1 * fa1 * aMax;

                for (int li = 0; li < PATH_LAT_X.length - 1; li++) {
                    if (nPts + 6 > RIBBON_MAX_PTS) break;
                    float lx0 = PATH_LAT_X[li], lx1 = PATH_LAT_X[li + 1];
                    float uL0 = camU(x0, lx0), uR0 = camU(x0, lx1);
                    float uL1 = camU(x1, lx0), uR1 = camU(x1, lx1);
                    int cL0 = (Math.max(0, Math.min(255, Math.round(la0 * PATH_LAT_A[li]))) << 24) | blendRgb(rgb, coreRgb, PATH_LAT_C[li]);
                    int cR0 = (Math.max(0, Math.min(255, Math.round(la0 * PATH_LAT_A[li + 1]))) << 24) | blendRgb(rgb, coreRgb, PATH_LAT_C[li + 1]);
                    int cL1 = (Math.max(0, Math.min(255, Math.round(la1 * PATH_LAT_A[li]))) << 24) | blendRgb(rgb, coreRgb, PATH_LAT_C[li]);
                    int cR1 = (Math.max(0, Math.min(255, Math.round(la1 * PATH_LAT_A[li + 1]))) << 24) | blendRgb(rgb, coreRgb, PATH_LAT_C[li + 1]);

                    int p = nPts * 2;
                    ribbonVerts[p]     = uL0; ribbonVerts[p + 1]  = v0;
                    ribbonVerts[p + 2] = uR0; ribbonVerts[p + 3]  = v0;
                    ribbonVerts[p + 4] = uR1; ribbonVerts[p + 5]  = v1;
                    ribbonVerts[p + 6] = uL0; ribbonVerts[p + 7]  = v0;
                    ribbonVerts[p + 8] = uR1; ribbonVerts[p + 9]  = v1;
                    ribbonVerts[p + 10] = uL1; ribbonVerts[p + 11] = v1;
                    ribbonColors[nPts]     = cL0; ribbonColors[nPts + 1] = cR0; ribbonColors[nPts + 2] = cR1;
                    ribbonColors[nPts + 3] = cL0; ribbonColors[nPts + 4] = cR1; ribbonColors[nPts + 5] = cL1;
                    nPts += 6;
                }
            }
            if (nPts >= 3) {
                pFill.setShader(null);
                pFill.setColor(0xFFFFFFFF);
                c.drawVertices(Canvas.VertexMode.TRIANGLES, nPts * 2, ribbonVerts, 0,
                        null, 0, ribbonColors, 0, null, 0, 0, pFill);
            }
        }

        int trCount = trafficTracker.getVisibleTracks(visTracks);
        int n = (hasLead ? 1 : 0) + trCount;
        float[] cx = new float[n], cy = new float[n], alphaA = new float[n];
        int[] cl = new int[n];
        boolean[] isLead = new boolean[n];
        TrafficTracker.Track[] trackA = new TrafficTracker.Track[n];
        int m = 0;
        for (int i = 0; i < trCount; i++) {
            TrafficTracker.Track trk = visTracks[i];
            if (trk.d < 0.5f) continue;
            cx[m] = camX(egoD, trk.d);
            cy[m] = trk.y;
            alphaA[m] = trk.visAlpha;
            cl[m] = trk.brakeOn ? 2 : (s.headLamp ? 1 : 0);
            trackA[m] = trk;
            m++;
        }
        if (hasLead) {
            cx[m] = leadX;
            cy[m] = smoothLeadY;
            alphaA[m] = leadAlpha;
            cl[m] = leadBrakeOn ? 2 : (s.headLamp ? 1 : 0);
            isLead[m] = true;
            m++;
        }
        for (int i = 1; i < m; i++) {
            for (int j = i; j > 0 && cx[j] > cx[j - 1]; j--) {
                float tf = cx[j]; cx[j] = cx[j - 1]; cx[j - 1] = tf;
                tf = cy[j]; cy[j] = cy[j - 1]; cy[j - 1] = tf;
                tf = alphaA[j]; alphaA[j] = alphaA[j - 1]; alphaA[j - 1] = tf;
                int ti = cl[j]; cl[j] = cl[j - 1]; cl[j - 1] = ti;
                boolean tb = isLead[j]; isLead[j] = isLead[j - 1]; isLead[j - 1] = tb;
                TrafficTracker.Track tt = trackA[j]; trackA[j] = trackA[j - 1]; trackA[j - 1] = tt;
            }
        }

        boolean nav = navReady();
        float tagX = 0f, tagY = 0f;
        boolean tag = false;
        for (int i = 0; i < m; i++) {
            float x = cx[i], y = cy[i], gx = camU(x, y), gy = camV(x);
            float top;
            if (nav) {
                float elev = (float) Math.toDegrees(Math.atan2(camH, x));
                float r = (camChaseSlope == 0f) ? Math.max(0f, x - camBendPivot) : (x - camBendPivot);
                float bend = camChaseSlope * r + curve * r * r * 0.5f;
                double roadYaw = Math.atan(camChaseSlope + curve * r);
                double relDeg = Math.toDegrees(Math.atan2(y + bend, x) - roadYaw);
                TrafficTracker.Track trk = trackA[i];
                int nIdx = TrafficTracker.hysteresisYawIndex(relDeg, trk != null ? trk.lastNavIdx : leadNavIdx);
                int pIdx = TrafficTracker.hysteresisPitchSet(navPitches, elev, trk != null ? trk.lastPitchIdx : leadPitchIdx);
                if (trk != null) {
                    trk.lastNavIdx = nIdx;
                    trk.lastPitchIdx = pIdx;
                } else {
                    leadNavIdx = nIdx;
                    leadPitchIdx = pIdx;
                }
                NavSprite sp = navSets[pIdx][nIdx];
                float alpha = Math.max(0.35f, Math.min(1f, 1.3f - (x - egoD) / 90f)) * alphaA[i];
                if (alpha <= 0.01f) continue;
                Paint tp = isLead[i] ? (lightTheme ? pTintLeadLight : pTintLead) : (lightTheme ? pTintOtherLight : pTintOther);
                top = drawNav(c, sp, gx, gy, (kx / x) / sp.ppm, tp, cl[i], alpha);
            } else if (leadCar != null) {
                float w = Math.abs(kx * (1.9f / x)), fullW = w * (200f / 172f), fullH = fullW * 0.8f;
                drawImage(c, leadCar, gx - fullW / 2f, gy - fullH * (158f / 160f), fullW, fullH);
                top = fullH * (137f / 160f);
            } else {
                top = 0f;
            }
            if (isLead[i]) {
                tag = true;
                tagX = gx;
                tagY = gy - top;
            }
        }
        if (tag) {
            String t = Math.round(smoothLeadDist) + " m";
            float size = vw / 30f;
            float tw = measure(t, size, true);
            int tagCol = themeColor(crit ? 0xFFFF4D63 : (close ? 0xFFF5A623 : 0xFFC9CBD1), lightTheme);
            text(c, t, tagX - tw / 2f, tagY - vw / 120f, size, true, withAlpha(tagCol, leadAlpha));
        }

        if (!drawEgo) return;
        int egoLamp = s.brakeLamp ? 2 : (s.headLamp ? 1 : 0);
        Paint egoPaint = lightTheme ? pTintEgoLight : pTintEgo;
        if (nav && drawNav(c, navEgo, camU(egoD, 0f), camV(egoD), (kx / egoD) / navEgo.ppm, egoPaint, egoLamp, 1f) > 0f) {
            return;
        }
        Bitmap ego = s.brakeLamp ? egoBrake : (s.headLamp ? egoTail : egoOff);
        if (ego != null) {
            float w = Math.min(vw * 0.165f, vh * 0.27f), k = (w * 1.13f) / EGO_CAR_W;
            float ex = camU0, by = bottomV, bodyH = EGO_CAR_H * k;
            shadow(c, ex, by - bodyH * 0.02f, EGO_CAR_W * k * 0.58f, 0.14f, lightTheme ? 0.36f : 0.55f);
            drawImage(c, ego, ex - (EGO_CAR_W / 2f + EGO_MARGIN) * k, by - (EGO_CAR_H + EGO_MARGIN) * k, EGO_IMG_W * k, EGO_IMG_H * k);
        }
    }

    private static int scaleAlpha(int argb, float factor) {
        int a = Math.max(0, Math.min(255, Math.round(((argb >>> 24) & 0xFF) * factor)));
        return (a << 24) | (argb & 0xFFFFFF);
    }

    private static int withAlpha(int rgb, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    private void drawParkedCached(Canvas c, float[] vz, boolean head, boolean brake, boolean iceMode, boolean[] doors) {
        int x0 = (int) Math.floor(vz[0]), y0 = (int) Math.floor(vz[1]);
        int w = (int) Math.ceil(vz[0] + vz[2]) - x0, h = (int) Math.ceil(vz[1] + vz[3]) - y0;
        if (w <= 0 || h <= 0) return;
        boolean animating = (parkHeadAnim > 0.001f && parkHeadAnim < 0.999f)
                || (parkBrakeAnim > 0.001f && parkBrakeAnim < 0.999f);
        if (!animating) {
            for (int i = 0; i < 6; i++) {
                float a = doorAnim[i];
                if (a > 0.001f) { animating = true; break; }
            }
        }
        if (animating) {
            int sc = c.save();
            c.clipRect(x0, y0, x0 + w, y0 + h);
            drawParked(c, vz);
            c.restoreToCount(sc);
            return;
        }
        int bits = (parkHeadAnim >= 0.5f ? 1 : 0) | (parkBrakeAnim >= 0.5f ? 2 : 0);
        for (int i = 0; i < 6; i++) if (doorAnim[i] >= 0.5f) bits |= 4 << i;
        String key = (iceMode ? 1 : 0) + ":" + (lightTheme ? 1 : 0) + ":" + x0 + "," + y0 + "," + w + "x" + h + ":" + bits
                + ":" + (navTop != null && navTop.bmp != null);
        if (parkCache == null || parkCacheW != w || parkCacheH != h) {
            parkCache = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            parkCanvas = new Canvas(parkCache);
            parkCacheW = w;
            parkCacheH = h;
            parkKey = "";
        }
        if (!key.equals(parkKey)) {
            int sc = parkCanvas.save();
            parkCanvas.translate(-x0, -y0);
            parkCanvas.drawBitmap(curBase, 0f, 0f, null);
            drawParked(parkCanvas, vz);
            parkCanvas.restoreToCount(sc);
            parkKey = key;
        }
        c.drawBitmap(parkCache, x0, y0, null);
    }

    private void drawParked(Canvas c, float[] vz) {
        if (navTop == null || !navReady() || !navBitmaps(navTop)) {
            float vx = vz[0], vy = vz[1], vw = vz[2], vh = vz[3];
            if (!lightTheme) glow(c, vx + vw * 0.58f, vy + vh * 0.9f, vw * 0.55f, 0xFFFFFF, 0.10f);
            if (parkCar != null) {
                float w = Math.min(vw * 0.78f, vh * 1.36f), h = w * PARK_H / PARK_W;
                float cx = vx + vw * 0.58f, bottom = vy + vh * 0.96f;
                shadow(c, cx, bottom - h * 0.05f, w * 0.52f, 0.12f, lightTheme ? 0.38f : 0.65f);
                drawImage(c, parkCar, cx - w / 2f, bottom - h, w, h);
            }
            return;
        }
        if (topHead == null) topHead = loadAssetBitmap("design_tesla/navdy_top_head.png");
        if (topTail == null) topTail = loadAssetBitmap("design_tesla/navdy_top_tail.png");
        float headA = parkHeadAnim * parkHeadAnim * (3f - 2f * parkHeadAnim);
        float brakeA = parkBrakeAnim * parkBrakeAnim * (3f - 2f * parkBrakeAnim);
        float vx = vz[0], vy = vz[1], vw = vz[2], vh = vz[3];
        boolean wide = (vh > 0f) && ((vw / vh) > 1.75f);
        float ppm = wide ? Math.min(vw * 0.098f, vh * 0.215f) : Math.min(vw * 0.115f, vh * 0.24f);
        float cx = vx + vw * (wide ? 0.535f : 0.55f), cy = vy + vh * (wide ? 0.60f : 0.54f);
        if (!lightTheme) glow(c, cx, cy, vw * 0.5f, 0xFFFFFF, 0.07f);
        if (headA > 0.01f) {
            int[] beamCols = lightTheme
                    ? new int[]{scaleAlpha(0x423B82F6, headA), scaleAlpha(0x223B82F6, headA), scaleAlpha(0x0A3B82F6, headA), 0x003B82F6}
                    : new int[]{scaleAlpha(0x8CD7E8FF, headA), scaleAlpha(0x3DD7E8FF, headA), scaleAlpha(0x12D7E8FF, headA), 0x00D7E8FF};
            Paint beamPaint = lightTheme ? pShade : pAdd;
            for (int side = -1; side <= 1; side += 2) {
                float x0 = cx + 2.2f * ppm, y0 = cy + side * 0.62f * ppm, reach = 4.0f * ppm;
                beamPaint.setShader(new RadialGradient(x0, y0, reach, beamCols, new float[]{0f, 0.3f, 0.7f, 1f}, Shader.TileMode.CLAMP));
                path.reset();
                path.moveTo(x0, y0);
                rf.set(x0 - reach, y0 - reach, x0 + reach, y0 + reach);
                path.arcTo(rf, (float) Math.toDegrees(-0.42 + side * 0.05), (float) Math.toDegrees(0.84));
                path.close();
                c.drawPath(path, beamPaint);
                beamPaint.setShader(null);
            }
        }
        float lampA = Math.max(headA, brakeA);
        if (lampA > 0.01f) {
            for (int side = -1; side <= 1; side += 2) {
                float x0 = cx - 2.3f * ppm, y0 = cy + side * 0.66f * ppm;
                if (brakeA > 0.01f) {
                    float tailGlowAlpha = Math.max(0f, headA - brakeA) * (lightTheme ? 0.22f : 0.28f);
                    if (tailGlowAlpha > 0.01f) {
                        softGlow(c, x0, y0, 0.8f * ppm, lightTheme ? 0xDC2626 : 0xFF1E32, tailGlowAlpha, !lightTheme);
                    }
                    softGlow(c, x0, y0, (0.8f + 0.45f * brakeA) * ppm, lightTheme ? 0xDC2626 : 0xFF192D,
                            (lightTheme ? 0.36f : 0.55f) * brakeA, !lightTheme);
                    softGlow(c, x0, y0, 0.45f * ppm, lightTheme ? 0xE11D48 : 0xFF3C50,
                            (lightTheme ? 0.52f : 0.8f) * brakeA, !lightTheme);
                } else {
                    softGlow(c, x0, y0, 0.8f * ppm, lightTheme ? 0xDC2626 : 0xFF1E32,
                            (lightTheme ? 0.22f : 0.28f) * headA, !lightTheme);
                }
            }
        }
        int panelFillCol = lightTheme ? 0xFF9AA3B2 : 0xFFD9DDE3;
        int glassCutCol = lightTheme ? 0xD93B4252 : 0xD9282C34;
        int mirrorCol = lightTheme ? 0xFF9AA3B2 : 0xFFC9CDD4;
        float dBlink = 0.35f + 0.65f * curDoorBlink;
        int dRgb = blendRgb(0xFF5A1F, 0xFFCA3A, curDoorBlink);
        for (int i = 0; i < 4; i++) {
            float o = doorEased[i];
            if (o <= 0.005f) continue;
            float fade = Math.min(1f, o * 4.5f);
            double a = Math.toRadians(58.0 * o);
            float hinge = DOOR_GEO[i][0], len = DOOR_GEO[i][1], side = DOOR_GEO[i][2];
            float hx = cx + hinge * ppm, hy = cy + side * 0.93f * ppm;
            float ex = hx - (float) Math.cos(a) * len * ppm, ey = hy + side * (float) Math.sin(a) * len * ppm;
            strokeLine(c, hx, hy, ex, ey, 0.2f * ppm, withAlpha(dRgb, 0.72f * dBlink * fade));
            strokeLine(c, hx, hy, ex, ey, 0.1f * ppm, scaleAlpha(panelFillCol, fade));
            strokeLine(c, hx + (ex - hx) * 0.12f, hy + (ey - hy) * 0.12f,
                    hx + (ex - hx) * 0.8f, hy + (ey - hy) * 0.8f, 0.035f * ppm, scaleAlpha(glassCutCol, fade));
        }
        shadow(c, cx, cy + 0.05f * ppm, 2.55f * ppm, 0.42f, lightTheme ? 0.35f : 0.5f);
        float k = ppm / navTop.ppm;
        int sc = c.save();
        c.translate(cx, cy);
        c.rotate(90f, 0f, 0f);
        rf.set(-navTop.ax * k, -navTop.ay * k, (navTop.w - navTop.ax) * k, (navTop.h - navTop.ay) * k);
        Paint tp = lightTheme ? pTintEgoLight : pTintEgo;
        tp.setAlpha(255);
        c.drawBitmap(navTop.bmp, null, rf, tp);
        if (headA > 0.01f && topHead != null) {
            Paint hp = lightTheme ? pLampHeadLight : pLampHead;
            hp.setAlpha(Math.round(255f * headA));
            c.drawBitmap(topHead, null, rf, hp);
        }
        float tailAlpha = Math.max(headA * (lightTheme ? 190f : 166f), brakeA * 255f);
        if (tailAlpha > 1f && topTail != null) {
            Paint bp = lightTheme ? pLampLight : pLamp;
            bp.setAlpha(Math.round(tailAlpha));
            c.drawBitmap(topTail, null, rf, bp);
        }
        c.restoreToCount(sc);
        for (int side = -1; side <= 1; side += 2) {
            float my = cy + side * 0.93f * ppm + (side < 0 ? -0.2f * ppm : 0f);
            roundRect(c, cx + 1.02f * ppm, my, cx + 1.18f * ppm, my + 0.2f * ppm, 0.05f * ppm, mirrorCol);
        }
        for (int i = 0; i < 4; i++) {
            float o = doorEased[i];
            if (o <= 0.005f) continue;
            float hinge = DOOR_GEO[i][0], len = DOOR_GEO[i][1], side = DOOR_GEO[i][2];
            float y0 = cy + side * 0.93f * ppm, y1 = cy + side * (0.93f - 0.15f * o) * ppm;
            roundRect(c, cx + (hinge - len) * ppm, Math.min(y0, y1), cx + hinge * ppm, Math.max(y0, y1),
                    0f, withAlpha(dRgb, 0.88f * dBlink * o));
        }
        float tr = doorEased[4];
        if (tr > 0.005f) {
            float fade = Math.min(1f, tr * 2.4f);
            float slideX = (1f - tr) * 0.72f * ppm;
            roundRect(c, cx - 2.95f * ppm + slideX, cy - 0.78f * ppm, cx - 2.15f * ppm + slideX * 0.35f, cy + 0.78f * ppm,
                    0.12f * ppm, withAlpha(dRgb, 0.55f * dBlink * fade));
            roundRect(c, cx - 2.88f * ppm + slideX, cy - 0.72f * ppm, cx - 2.26f * ppm + slideX * 0.5f, cy + 0.72f * ppm,
                    0.1f * ppm, scaleAlpha(panelFillCol, fade));
            roundRect(c, cx - 2.8f * ppm + slideX, cy - 0.55f * ppm, cx - 2.5f * ppm + slideX * 0.8f, cy + 0.55f * ppm,
                    0.06f * ppm, scaleAlpha(glassCutCol, fade));
        }
        float fr = doorEased[5];
        if (fr > 0.005f) {
            float fade = Math.min(1f, fr * 2.2f);
            float liftX = fr * 0.08f * ppm;
            float insetY = (1f - fr) * 0.14f * ppm;
            roundRect(c, cx + 1.66f * ppm + liftX, cy - 0.82f * ppm + insetY,
                    cx + 2.28f * ppm + liftX, cy + 0.82f * ppm - insetY,
                    0.12f * ppm, withAlpha(dRgb, 0.32f * dBlink * fade));
            pStroke.setColor(withAlpha(dRgb, (0.55f + 0.45f * curDoorBlink) * fade));
            pStroke.setStrokeWidth(0.06f * ppm);
            rf.set(cx + 1.66f * ppm + liftX, cy - 0.82f * ppm + insetY,
                    cx + 2.28f * ppm + liftX, cy + 0.82f * ppm - insetY);
            c.drawRoundRect(rf, 0.12f * ppm, 0.12f * ppm, pStroke);
        }
    }

    // ---- Overlays: Speed, Telltales, Limit, Wheel, Cruise, TBT, TPMS, Lane ----

    private void drawVizOverlays(Canvas c, HudState s, float[] vz, String gear, int spd, boolean parked, boolean iceMode) {
        copyActive(c, curL.rect("prnd" + gear));
        field(c, "speed", String.valueOf(spd), 0);
        drawTelltales(c, String.valueOf(spd), s.pbrake, iceMode, s.milOn);

        int maxPdw = Math.max(Math.max(s.pdwFl, Math.max(s.pdwFc, s.pdwFr)),
                Math.max(s.pdwRl, Math.max(s.pdwRc, s.pdwRr)));
        boolean pdwHide = !parked && (pdwCamBlend >= 0.15f || s.pdwActive || "R".equals(gear)
                || maxPdw > 0 || s.rccaLeft || s.rccaRight);

        if (!parked && !pdwHide) {
            boolean camera = !(s.sdiType < 0 && s.sdiDistM <= 0);
            int limit = Math.max(0, s.sdiSpeedLimit);
            float[] lr = curL.rect("limit");
            if (limit > 0 && lr != null) {
                float cx = lr[0] + lr[2] / 2f, cy = lr[1] + lr[3] / 2f, r = lr[2] / 2f;
                rf.set(cx - r, cy - r, cx + r, cy + r);
                pFill.setShader(null);
                pFill.setColor(0xFFFFFFFF);
                c.drawOval(rf, pFill);
                float sw = r * 0.23f;
                pStroke.setStrokeWidth(sw);
                pStroke.setColor(camera ? 0xFFE31937 : 0xFF3E6AE1);
                rf.set(cx - r + sw / 2f, cy - r + sw / 2f, cx + r - sw / 2f, cy + r - sw / 2f);
                c.drawOval(rf, pStroke);
                field(c, "limit", String.valueOf(limit), 0);
            }

            float[] wr = curL.rect("wheel");
            if (wr != null) {
                float cx = wr[0] + wr[2] / 2f, cy = wr[1] + wr[3] / 2f, u = wr[2] / 24f;
                boolean steerOn = s.isSteeringEngaged() || s.isCruiseEngaged();
                int col = themeColor(steerOn ? 0xFF6E95FF : 0xFF5A5D64, lightTheme);
                int sc = c.save();
                c.rotate(Math.max(-540f, Math.min(540f, -smoothSteer)), cx, cy);
                pStroke.setColor(col);
                pStroke.setStrokeWidth(2.2f * u);
                rf.set(cx - 9 * u, cy - 9 * u, cx + 9 * u, cy + 9 * u);
                c.drawOval(rf, pStroke);
                rf.set(cx - 2.2f * u, cy - 2.2f * u, cx + 2.2f * u, cy + 2.2f * u);
                c.drawOval(rf, pStroke);
                path.reset();
                path.moveTo(cx - 8.5f * u, cy - 1.5f * u); path.lineTo(cx - 2.2f * u, cy - 1.5f * u);
                path.moveTo(cx + 2.2f * u, cy - 1.5f * u); path.lineTo(cx + 8.5f * u, cy - 1.5f * u);
                path.moveTo(cx, cy + 2.2f * u); path.lineTo(cx, cy + 9f * u);
                c.drawPath(path, pStroke);
                c.restoreToCount(sc);
            }

            if (s.isCruiseEngaged()) field(c, "cruise", String.valueOf(s.cruiseKph), 0);
            if (camera && s.sdiDistM > 0) {
                int d = s.sdiDistM;
                String ds = d >= 1000 ? String.format(Locale.US, "%.1f km", d / 1000.0) : (d + " m");
                boolean section = s.sdiType == 2 || s.sdiType == 3 || s.sdiType == 4 || d >= 800;
                field(c, "sect", section ? ("구간단속 " + ds + " · 평균 " + Math.max(spd, limit)) : ("과속카메라 " + ds), 0);
            }
        }

        boolean tbt = !parked && !pdwHide && s.tbtDistM > 0 && vz != null;
        lastTbtActive = false;
        if (tbt) drawTbt(c, s, vz);
        if (!pdwHide && pdwCamBlend < 0.15f) drawTpms(c, s, vz, false);
        if (!parked && !pdwHide) {
            Field lf = curL.fields.get("lane");
            String lane = s.laneConfPct > 0f ? String.format(Locale.US, "%.0f%%", s.laneConfPct)
                    : ((s.commaConnected || s.commaDirectConnected) ? ((s.isCruiseEngaged() || s.isSteeringEngaged()) ? "ON" : "대기") : "--");
            if (lf != null) {
                float pw = measure("차선 ", lf.size, false);
                text(c, "차선 ", lf.x - pw, lf.y, lf.size, false, themeColor(0xFF5A5D64, lightTheme));
                field(c, "lane", lane, 0);
            }
        }
    }

    private void drawTelltales(Canvas c, String speedText, boolean pbrake, boolean iceMode, boolean milOn) {
        float[] r2 = curL.rect("ttPbrake"), r3 = curL.rect("ttMil");
        Field f = curL.fields.get("speed");
        if (r2 == null || f == null) return;
        Float gap = curL.sizes.get("ttGap");
        float w = measure(fit(speedText, f.size, f.bold, f.maxW), f.size, f.bold);
        float x0 = f.x + w + (gap != null ? gap : 12f);
        float step = (r3 != null && r3[0] > r2[0]) ? (r3[0] - r2[0]) : (r2[2] * 1.25f);
        int[] ids = iceMode ? new int[]{2, 3} : new int[]{2};
        boolean[] on = {pbrake, milOn};
        int[] col = lightTheme ? new int[]{0xFFDC2626, 0xFFD97706} : new int[]{TT_PBRAKE, TT_MIL};
        int offCol = lightTheme ? 0xFFB6BECC : TT_OFF;
        for (int i = 0; i < ids.length; i++) {
            float x = x0 + i * step, y = r2[1], sz = r2[2], u = sz / 32f;
            pIcon.setColor(on[i] ? col[i] : offCol);
            pIcon.setStrokeWidth(2.3f * u);
            path.reset();
            if (ids[i] == 2) {
                rf.set(x + 7.4f * u, y + 7.4f * u, x + 24.6f * u, y + 24.6f * u);
                c.drawOval(rf, pIcon);
                rf.set(x + 4.3f * u, y + 4.3f * u, x + 27.7f * u, y + 27.7f * u);
                path.addArc(rf, 142f, 76f);
                path.addArc(rf, -38f, 76f);
                path.moveTo(x + 13.6f * u, y + 20.5f * u);
                path.lineTo(x + 13.6f * u, y + 11.5f * u);
                path.lineTo(x + 17f * u, y + 11.5f * u);
                rf.set(x + 14.4f * u, y + 11.5f * u, x + 19.6f * u, y + 16.7f * u);
                path.arcTo(rf, -90f, 180f);
                path.lineTo(x + 13.6f * u, y + 16.7f * u);
            } else {
                path.moveTo(x + 11 * u, y + 8.5f * u); path.lineTo(x + 19 * u, y + 8.5f * u);
                path.moveTo(x + 15 * u, y + 8.5f * u); path.lineTo(x + 15 * u, y + 12 * u);
                path.moveTo(x + 4.5f * u, y + 14 * u); path.lineTo(x + 4.5f * u, y + 22 * u);
                path.moveTo(x + 4.5f * u, y + 18 * u); path.lineTo(x + 8 * u, y + 18 * u);
                path.moveTo(x + 8 * u, y + 13.5f * u); path.lineTo(x + 10.5f * u, y + 12 * u);
                path.lineTo(x + 18 * u, y + 12 * u); path.lineTo(x + 20 * u, y + 14.5f * u);
                path.lineTo(x + 24.2f * u, y + 14.5f * u); path.lineTo(x + 26 * u, y + 16.5f * u);
                path.lineTo(x + 26 * u, y + 21 * u); path.lineTo(x + 24.2f * u, y + 23 * u);
                path.lineTo(x + 20 * u, y + 23 * u); path.lineTo(x + 18 * u, y + 25 * u);
                path.lineTo(x + 10.5f * u, y + 25 * u); path.lineTo(x + 8 * u, y + 23 * u);
                path.close();
                path.moveTo(x + 27.5f * u, y + 15.5f * u); path.lineTo(x + 27.5f * u, y + 21 * u);
            }
            c.drawPath(path, pIcon);
        }
    }

    private void drawTbt(Canvas c, HudState s, float[] vz) {
        float[] tr = curL.rect("tbt");
        Field roadF = curL.fields.get("navRoad");
        Float ds = curL.sizes.get("tbtDist");
        if (tr == null || roadF == null || ds == null) return;
        float distSize = ds, roadSize = roadF.size;
        int d = s.tbtDistM;
        String num = d >= 1000 ? String.format(Locale.US, "%.1f", d / 1000.0) : String.valueOf(d);
        String unit = d >= 1000 ? "km" : "m";
        String road = s.tbtRoad != null ? s.tbtRoad : "";
        if (road.contains("·")) {
            String[] parts = road.split("·");
            road = parts[parts.length - 1].trim();
        }
        road = fit(road, roadSize, false, distSize * 6f);
        String next = s.tbtDistNextM > 0 ? (s.tbtDistNextM >= 1000
                ? String.format(Locale.US, "+%.1fkm", s.tbtDistNextM / 1000.0) : ("+" + s.tbtDistNextM + "m")) : "";
        float icon = distSize * 1.3f, pad = distSize * 0.45f;
        float wNum = measure(num, distSize, true) + distSize * 0.08f + measure(unit, distSize * 0.55f, false);
        float wRoad = measure(road, roadSize, false) + (next.isEmpty() ? 0f : roadSize * 0.4f + measure(next, roadSize, true));
        float wText = Math.max(wNum, wRoad);
        float h = tr[3], x1 = vz[0] + vz[2] - 20f, y0 = vz[1] + 20f, x0 = x1 - (pad * 2f + icon + pad * 0.8f + wText);
        lastTbtActive = true;
        lastTbtX0 = x0;
        lastTbtY0 = y0;
        lastTbtX1 = x1;
        lastTbtY1 = y0 + h;
        float rr = tr.length > 4 ? tr[4] : 24f;
        roundRect(c, x0, y0, x1, y0 + h, rr, lightTheme ? 0xEBFFFFFF : 0xDB0E0F12);
        pStroke.setStrokeWidth(2f);
        pStroke.setColor(lightTheme ? 0xFFCBD2DF : 0xFF2A2C31);
        rf.set(x0, y0, x1, y0 + h);
        c.drawRoundRect(rf, rr, rr, pStroke);

        float ix = x0 + pad + icon / 2f, iy = y0 + h / 2f, u = icon / 2f;
        int fgPrimary = themeColor(0xFFF5F5F7, lightTheme), fgSec = themeColor(0xFF8E9099, lightTheme);
        drawTbtIcon(c, s.resolveTbtTurnKind(), ix, iy, u, fgPrimary);

        float tx = ix + icon / 2f + pad * 0.8f;
        float base1 = y0 + h * 0.52f, base2 = y0 + h * 0.84f;
        float w1 = text(c, num, tx, base1, distSize, true, fgPrimary);
        text(c, unit, tx + w1 + distSize * 0.08f, base1, distSize * 0.55f, false, fgSec);
        float w2 = text(c, road, tx, base2, roadSize, false, fgSec);
        if (!next.isEmpty()) text(c, next, tx + w2 + roadSize * 0.4f, base2, roadSize, true, fgPrimary);
    }

    private void addArrowHead(float tipX, float tipY, float angleRad, float size) {
        float lx = tipX - size * (float) Math.cos(angleRad - 0.56);
        float ly = tipY - size * (float) Math.sin(angleRad - 0.56);
        float rx = tipX - size * (float) Math.cos(angleRad + 0.56);
        float ry = tipY - size * (float) Math.sin(angleRad + 0.56);
        path.moveTo(lx, ly);
        path.lineTo(tipX, tipY);
        path.lineTo(rx, ry);
    }

    private void drawTbtIcon(Canvas c, int kind, float ix, float iy, float u, int fg) {
        pIcon.setColor(fg);
        pIcon.setStrokeWidth(Math.max(2f, u * 0.27f));
        path.reset();
        float head = u * 0.42f;
        switch (kind) {
            case HudState.TBT_RIGHT:
                path.moveTo(ix - u * 0.25f, iy + u * 0.78f);
                path.lineTo(ix - u * 0.25f, iy - u * 0.12f);
                path.lineTo(ix - u * 0.13f, iy - u * 0.24f);
                path.lineTo(ix + u * 0.68f, iy - u * 0.24f);
                addArrowHead(ix + u * 0.72f, iy - u * 0.24f, 0f, head);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_LEFT:
                path.moveTo(ix + u * 0.25f, iy + u * 0.78f);
                path.lineTo(ix + u * 0.25f, iy - u * 0.12f);
                path.lineTo(ix + u * 0.13f, iy - u * 0.24f);
                path.lineTo(ix - u * 0.68f, iy - u * 0.24f);
                addArrowHead(ix - u * 0.72f, iy - u * 0.24f, (float) Math.PI, head);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_SLIGHT_RIGHT:
                path.moveTo(ix - u * 0.25f, iy + u * 0.78f);
                path.lineTo(ix - u * 0.25f, iy + u * 0.08f);
                path.lineTo(ix + u * 0.56f, iy - u * 0.66f);
                addArrowHead(ix + u * 0.58f, iy - u * 0.68f, (float) (-Math.PI / 4.0), head);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_SLIGHT_LEFT:
                path.moveTo(ix + u * 0.25f, iy + u * 0.78f);
                path.lineTo(ix + u * 0.25f, iy + u * 0.08f);
                path.lineTo(ix - u * 0.56f, iy - u * 0.66f);
                addArrowHead(ix - u * 0.58f, iy - u * 0.68f, (float) (-3.0 * Math.PI / 4.0), head);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_SHARP_RIGHT:
                path.moveTo(ix - u * 0.35f, iy + u * 0.78f);
                path.lineTo(ix - u * 0.35f, iy - u * 0.44f);
                path.lineTo(ix + u * 0.58f, iy + u * 0.34f);
                addArrowHead(ix + u * 0.60f, iy + u * 0.36f, (float) (Math.PI / 4.0), head);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_SHARP_LEFT:
                path.moveTo(ix + u * 0.35f, iy + u * 0.78f);
                path.lineTo(ix + u * 0.35f, iy - u * 0.44f);
                path.lineTo(ix - u * 0.58f, iy + u * 0.34f);
                addArrowHead(ix - u * 0.60f, iy + u * 0.36f, (float) (3.0 * Math.PI / 4.0), head);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_UTURN:
                path.moveTo(ix + u * 0.34f, iy + u * 0.76f);
                path.lineTo(ix + u * 0.34f, iy - u * 0.28f);
                for (int k = 1; k <= 8; k++) {
                    double a = -Math.PI * k / 8.0;
                    path.lineTo(ix + (float) (u * 0.34f * Math.cos(a)), iy - u * 0.28f + (float) (u * 0.34f * Math.sin(a)));
                }
                path.lineTo(ix - u * 0.34f, iy + u * 0.40f);
                addArrowHead(ix - u * 0.34f, iy + u * 0.44f, (float) (Math.PI / 2.0), head * 0.92f);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_ROUNDABOUT: {
                float r = u * 0.40f, cy = iy - u * 0.08f;
                for (int k = 0; k <= 14; k++) {
                    double a = Math.PI * 0.65 + (Math.PI * 1.55) * k / 14.0;
                    float px = ix + (float) (r * Math.cos(a)), py = cy + (float) (r * Math.sin(a));
                    if (k == 0) path.moveTo(px, py);
                    else path.lineTo(px, py);
                }
                path.moveTo(ix, iy + u * 0.78f);
                path.lineTo(ix, cy + r);
                addArrowHead(ix + r * 0.85f, cy - r * 0.55f, -0.35f, head * 0.82f);
                c.drawPath(path, pIcon);
                break;
            }
            case HudState.TBT_TOLLGATE:
                path.moveTo(ix - u * 0.72f, iy + u * 0.52f);
                path.lineTo(ix - u * 0.45f, iy - u * 0.42f);
                path.lineTo(ix + u * 0.45f, iy - u * 0.42f);
                path.lineTo(ix + u * 0.72f, iy + u * 0.52f);
                path.moveTo(ix - u * 0.76f, iy + u * 0.06f); path.lineTo(ix + u * 0.76f, iy + u * 0.06f);
                path.moveTo(ix, iy + u * 0.70f); path.lineTo(ix, iy - u * 0.64f);
                addArrowHead(ix, iy - u * 0.68f, (float) (-Math.PI / 2.0), head * 0.85f);
                c.drawPath(path, pIcon);
                break;
            case HudState.TBT_ARRIVE:
                pIcon.setStrokeWidth(Math.max(1.8f, u * 0.24f));
                rf.set(ix - u * 0.62f, iy - u * 0.62f, ix + u * 0.62f, iy + u * 0.62f);
                c.drawOval(rf, pIcon);
                pFill.setShader(null);
                pFill.setColor(fg);
                rf.set(ix - u * 0.24f, iy - u * 0.24f, ix + u * 0.24f, iy + u * 0.24f);
                c.drawOval(rf, pFill);
                break;
            default:
                path.moveTo(ix, iy + u * 0.78f);
                path.lineTo(ix, iy - u * 0.68f);
                addArrowHead(ix, iy - u * 0.72f, (float) (-Math.PI / 2.0), head);
                c.drawPath(path, pIcon);
                break;
        }
    }

    private void drawTpms(Canvas c, HudState s, float[] vz, boolean top) {
        float[] tr = curL.rect("tpms");
        Float ts = curL.sizes.get("tpms");
        if (tr == null || ts == null || vz == null) return;
        float w = tr[2], h = tr[3], x0 = tr[0], y0 = top ? vz[1] + 20f : tr[1], rad = tr.length > 4 ? tr[4] : 20f;
        roundRect(c, x0, y0, x0 + w, y0 + h, rad, lightTheme ? 0xEBFFFFFF : 0xDB0E0F12);
        pStroke.setStrokeWidth(forceParkView ? 2.4f : 2f);
        pStroke.setColor(forceParkView
                ? (lightTheme ? 0xFF2563EB : 0xFF4F7FFF)
                : (lightTheme ? 0xFFCBD2DF : 0xFF2A2C31));
        rf.set(x0, y0, x0 + w, y0 + h);
        c.drawRoundRect(rf, rad, rad, pStroke);

        float size = ts, cx = x0 + w / 2f, carW = size * 0.95f, carH = h * 0.5f, carTop = y0 + h * 0.12f;
        pStroke.setColor(lightTheme ? 0xFF646C7E : 0xFF8E9099);
        pStroke.setStrokeWidth(2.4f);
        rf.set(cx - carW / 2f, carTop, cx + carW / 2f, carTop + carH);
        c.drawRoundRect(rf, carW * 0.42f, carW * 0.42f, pStroke);
        float[] psi = {s.tpmsFlPsi, s.tpmsFrPsi, s.tpmsRlPsi, s.tpmsRrPsi};
        float gap = size * 0.3f, row1 = carTop + carH * 0.42f, row2 = carTop + carH * 0.95f;
        for (int i = 0; i < 4; i++) {
            String t = String.format(Locale.US, "%.0f", psi[i]);
            boolean warn = psi[i] > 0f && psi[i] < 31f;
            float tw = measure(t, size, true);
            float x = (i % 2 == 0) ? cx - carW / 2f - gap - tw : cx + carW / 2f + gap;
            text(c, t, x, i < 2 ? row1 : row2, size, true, themeColor(warn ? 0xFFF5A623 : 0xFFF5F5F7, lightTheme));
        }
        if (forceParkView) {
            String lbl = "psi · P고정";
            float pw = measure(lbl, size * 0.36f, true);
            text(c, lbl, cx - pw / 2f, y0 + h - size * 0.3f, size * 0.36f, true,
                    lightTheme ? 0xFF2563EB : 0xFF6E95FF);
        } else {
            float pw = measure("psi", size * 0.36f, false);
            text(c, "psi", cx - pw / 2f, y0 + h - size * 0.3f, size * 0.36f, false, themeColor(0xFF5A5D64, lightTheme));
        }
    }

    // ---- Cards: EV Battery, ICE, Media, Climate ----

    private void drawBattery(Canvas c, HudState s) {
        double soc = s.socPct;
        if (s.remainKwh > 0.0) field(c, "remain", String.format(Locale.US, "· 잔여 %.1f kWh", s.remainKwh), 0);
        if (soc >= 0.0) field(c, "soc", String.format(Locale.US, "%.1f", soc), soc < 20.0 ? 0xFFF5A623 : 0);
        if (s.dteKm > 0 && s.dteKm < 2000) field(c, "dte", String.valueOf(s.dteKm), 0);
        if (s.avgEconKmKwh > 0.0) field(c, "eff", String.format(Locale.US, "%.1f km/kWh", s.avgEconKmKwh), 0);
        float[] pr = curL.rect("pill");
        if (pr != null && soc >= 0.0) {
            barFill(c, pr, pr[0], pr[0] + pr[2] * (float) Math.min(1.0, soc / 100.0),
                    themeColor(soc < 20.0 ? 0xFFF5A623 : 0xFFF5F5F7, lightTheme));
        }
        if (s.bmsSocPct >= 0.0) field(c, "bms", String.format(Locale.US, "%.1f", s.bmsSocPct), 0);
        if (s.sohPct >= 0.0) field(c, "soh", String.format(Locale.US, "%.1f", s.sohPct), 0);
        if (s.hasBattTemp) field(c, "batT", String.format(Locale.US, "%.1f", s.battTempC), 0);
        if (s.cellMaxV > 0.0) field(c, "cellMax", String.format(Locale.US, "%.2f", s.cellMaxV), 0);
        if (s.cellMinV > 0.0) field(c, "cellMin", String.format(Locale.US, "%.2f", s.cellMinV), 0);
        if (s.cellDiffMv >= 0) field(c, "cellDiff", String.valueOf(s.cellDiffMv), 0);

        double kwVal = smoothKw;
        boolean regen = kwVal < -0.05;
        String kw = (kwVal > 0.05 ? "+" : (regen ? "−" : "")) + String.format(Locale.US, "%.1f", Math.abs(kwVal));
        field(c, "kw", kw, regen ? 0xFF3DD68C : 0);
        field(c, "pwrLbl", regen ? "회생 제동" : (kwVal > 0.05 ? "출력" : "대기"), 0);
        float[] wr = curL.rect("pwr");
        if (wr != null) {
            float zero = wr[0] + wr[2] * 0.28f;
            if (kwVal >= 0.0) {
                barFill(c, wr, zero, zero + (wr[2] * 0.72f) * (float) Math.min(1.0, kwVal / 150.0), themeColor(0xFFF5F5F7, lightTheme));
            } else {
                float x0 = zero - (wr[2] * 0.28f) * (float) Math.min(1.0, -kwVal / 60.0);
                barFill(c, wr, x0, zero, themeColor(0xFF3DD68C, lightTheme));
            }
            roundRect(c, zero - 2f, wr[1] - 6f, zero + 2f, wr[1] + wr[3] + 6f, 2f, themeColor(0xFFC9CBD1, lightTheme));
        }
    }

    private void drawIceDuration(Canvas c, String key, long sec) {
        if (sec < 0L) {
            field(c, key, "--", 0xFF5A5D64, false);
            return;
        }
        long min = sec / 60L;
        if (min >= 60L) field(c, key, String.format(Locale.US, "%d:%02d", min / 60L, min % 60L), 0, false);
        else field(c, key, String.valueOf(min), 0, true);
    }

    private void drawIceFuel(Canvas c, HudState s) {
        if (s.tripKm >= 0.0) field(c, "tripKm", String.format(Locale.US, "· 트립 %.1f km", s.tripKm), 0);
        int fp = s.fuelPct;
        if (fp >= 0) {
            int clamped = Math.max(0, Math.min(100, fp));
            int col = clamped <= 8 ? 0xFFE31937 : (clamped <= 15 ? 0xFFF5A623 : 0);
            field(c, "fuelPct", String.valueOf(clamped), col, true);
        } else {
            field(c, "fuelPct", "--", 0xFF5A5D64, false);
        }
        if (s.iceDteKm > 0 && s.iceDteKm < 2000) field(c, "iceDte", String.valueOf(s.iceDteKm), 0, true);
        else field(c, "iceDte", "--", 0xFF5A5D64, true);
        field(c, "avgKmL", s.avgFuelKmL > 0.0 ? String.format(Locale.US, "%.1f km/L", s.avgFuelKmL) : "-- km/L", 0);

        float[] fpr = curL.rect("fuelPill");
        if (fpr != null) {
            if (fp >= 0) {
                int clamped = Math.max(0, Math.min(100, fp));
                int barCol = themeColor(clamped <= 8 ? 0xFFE31937 : (clamped <= 15 ? 0xFFF5A623 : 0xFFF5F5F7), lightTheme);
                barFill(c, fpr, fpr[0], fpr[0] + fpr[2] * (clamped / 100f), barCol);
            }
            pFill.setShader(null);
            pFill.setColor(lightTheme ? 0x80FFFFFF : 0x66000000);
            for (float f : new float[]{0.25f, 0.50f, 0.75f}) {
                float tx = fpr[0] + fpr[2] * f;
                c.drawRect(tx - 1.5f, fpr[1] + 3f, tx + 1.5f, fpr[1] + fpr[3] - 3f, pFill);
            }
        }
        if (s.instFuelKmL > 0.0) field(c, "instKmL", String.format(Locale.US, "%.1f", s.instFuelKmL), 0, true);
        else field(c, "instKmL", "--", 0xFF5A5D64, true);
        if (s.coolantC > Integer.MIN_VALUE) {
            int cc = s.coolantC < 60 ? 0xFF7EA6FF : (s.coolantC >= 105 ? 0xFFE31937 : 0);
            field(c, "coolant", String.valueOf(s.coolantC), cc, true);
        } else {
            field(c, "coolant", "--", 0xFF5A5D64, false);
        }
        if (s.volt12 > 0.0) fieldWithUnit(c, "volt12", String.format(Locale.US, "%.1f", s.volt12), s.volt12 < 12.0 ? 0xFFF5A623 : 0, null);
        else if (s.auxSocPct >= 0) fieldWithUnit(c, "volt12", String.valueOf(s.auxSocPct), 0, "%");
        else field(c, "volt12", "--", 0xFF5A5D64, false);

        drawIceDuration(c, "runTime", s.runSec);
        drawIceDuration(c, "idleTime", s.idleSec);
        if (s.odoKm > 0.0) field(c, "odoKm", String.format(Locale.US, "%,d", Math.round(s.odoKm)), 0, true);
        else field(c, "odoKm", "--", 0xFF5A5D64, false);

        int rpm = s.rpm >= 0 ? Math.max(0, Math.round(smoothRpm)) : -1;
        int spd = Math.max(0, Math.round(smoothSpeed));
        if (rpm >= 0) {
            field(c, "rpmLbl", (spd == 0 && rpm > 0) ? "공회전" : "엔진 회전", 0);
            field(c, "rpm", String.format(Locale.US, "%,d", rpm), 0, true);
        } else {
            field(c, "rpmLbl", "엔진 회전", 0);
            field(c, "rpm", "--", 0xFF5A5D64, true);
        }
        float[] rr = curL.rect("rpm");
        if (rr != null) {
            if (rpm > 0) barFill(c, rr, rr[0], rr[0] + rr[2] * Math.min(1f, rpm / 7000f), themeColor(0xFFF5F5F7, lightTheme));
            pFill.setShader(null);
            pFill.setColor(lightTheme ? 0x8CFFFFFF : 0x73000000);
            for (int k = 1; k <= 6; k++) {
                float tx = rr[0] + rr[2] * (k / 7f);
                c.drawRect(tx - 1.5f, rr[1] + 2f, tx + 1.5f, rr[1] + rr[3] - 2f, pFill);
            }
        }
    }

    private boolean mediaFadeLight = false;
    private float mediaFadeX = -1f, mediaFadeY = -1f, mediaFadeW = -1f, mediaFadeH = -1f;
    private LinearGradient mediaFadeL, mediaFadeR, mediaFadeT, mediaFadeB;
    private RadialGradient mediaFadeCorner;

    private void ensureMediaFadeShaders(float x, float y, float w, float h, boolean light) {
        if (mediaFadeL != null && mediaFadeLight == light
                && mediaFadeX == x && mediaFadeY == y
                && mediaFadeW == w && mediaFadeH == h) {
            return;
        }
        mediaFadeLight = light;
        mediaFadeX = x;
        mediaFadeY = y;
        mediaFadeW = w;
        mediaFadeH = h;
        int bgRgb = light ? 0x00FFFFFF : 0x0017181B;
        float[] edgePos = {0f, 0.22f, 0.48f, 0.74f, 1f};
        int[] edgeCols = {0xFF000000 | bgRgb, 0xCC000000 | bgRgb, 0x6B000000 | bgRgb, 0x1F000000 | bgRgb, bgRgb};
        mediaFadeL = new LinearGradient(x, 0f, x + 64f, 0f, edgeCols, edgePos, Shader.TileMode.CLAMP);
        mediaFadeR = new LinearGradient(x + w, 0f, x + w - 64f, 0f, edgeCols, edgePos, Shader.TileMode.CLAMP);
        mediaFadeT = new LinearGradient(0f, y, 0f, y + 60f, edgeCols, edgePos, Shader.TileMode.CLAMP);
        mediaFadeB = new LinearGradient(0f, y + h, 0f, y + h - 72f, edgeCols, edgePos, Shader.TileMode.CLAMP);
        float[] radPos = {0f, 0.58f, 0.76f, 0.90f, 1f};
        int[] radCols = {bgRgb, bgRgb, 0x38000000 | bgRgb, 0xB8000000 | bgRgb, 0xFF000000 | bgRgb};
        mediaFadeCorner = new RadialGradient(
                x + w * 0.5f, y + h * 0.5f, Math.max(w, h) * 0.54f,
                radCols, radPos, Shader.TileMode.CLAMP);
    }

    private void drawMedia(Canvas c, HudState s) {
        float[] pr = curL.rect("prog");
        float[] ar = curL.rect("art");
        float centerX = pr != null ? (pr[0] + pr[2] * 0.5f) : (ar != null ? ar[0] + ar[2] * 0.5f : 1648f);
        float innerW = pr != null ? pr[2] : (ar != null ? ar[2] : 448f);

        int cardBg = lightTheme ? 0xFFFFFFFF : 0xFF17181B;
        if (ar != null) {
            pFill.setShader(null);
            pFill.setColor(cardBg);
            c.drawRect(ar[0] - 2f, ar[1] - 2f, ar[0] + ar[2] + 2f, ar[1] + ar[3] + 2f, pFill);
        }

        float artW = 336f, artH = 336f;
        float artX = centerX - artW * 0.5f;
        float artY = 28f;
        if (s.albumArt != null) {
            int bw = s.albumArt.getWidth(), bh = s.albumArt.getHeight();
            if (bw > 0 && bh > 0) {
                int side = Math.min(bw, bh);
                int sx = (bw - side) / 2, sy = (bh - side) / 2;
                rs.set(sx, sy, sx + side, sy + side);
                rf.set(artX, artY, artX + artW, artY + artH);
                c.drawBitmap(s.albumArt, rs, rf, pBmp);
            }
        } else if (curBase != null && ar != null) {
            rs.set(Math.round(ar[0]) + 4, Math.round(ar[1]) + 4,
                    Math.round(ar[0] + ar[2]) - 4, Math.round(ar[1] + ar[3]) - 4);
            rf.set(artX, artY, artX + artW, artY + artH);
            c.drawBitmap(curBase, rs, rf, pBmp);
        }

        ensureMediaFadeShaders(artX, artY, artW, artH, lightTheme);
        pFill.setShader(mediaFadeL);
        c.drawRect(artX - 2f, artY - 2f, artX + 64f, artY + artH + 2f, pFill);
        pFill.setShader(mediaFadeR);
        c.drawRect(artX + artW - 64f, artY - 2f, artX + artW + 2f, artY + artH + 2f, pFill);
        pFill.setShader(mediaFadeT);
        c.drawRect(artX - 2f, artY - 2f, artX + artW + 2f, artY + 60f, pFill);
        pFill.setShader(mediaFadeB);
        c.drawRect(artX - 2f, artY + artH - 72f, artX + artW + 2f, artY + artH + 2f, pFill);
        pFill.setShader(mediaFadeCorner);
        c.drawRect(artX - 2f, artY - 2f, artX + artW + 2f, artY + artH + 2f, pFill);
        pFill.setShader(null);

        boolean real = s.mediaTitle != null && !s.mediaTitle.isEmpty() && !"미디어 재생 대기 중".equals(s.mediaTitle);
        fieldCentered(c, "src", s.mediaSource, centerX, innerW, 0);
        fieldCentered(c, "title", real ? s.mediaTitle : "미디어 재생 대기 중", centerX, innerW, 0);
        String sub = s.mediaArtist != null ? s.mediaArtist : "";
        if (s.mediaAlbum != null && !s.mediaAlbum.isEmpty() && !s.mediaAlbum.equals(s.mediaArtist)) {
            sub = sub.isEmpty() ? s.mediaAlbum : (sub + " · " + s.mediaAlbum);
        }
        fieldCentered(c, "artist", real ? sub : "", centerX, innerW, 0);
        int pos = real ? Math.max(0, s.mediaPosSec) : 0, dur = real ? Math.max(0, s.mediaDurSec) : 0;
        if (pr != null && dur > 0) barFill(c, pr, pr[0], pr[0] + pr[2] * Math.min(1f, pos / (float) dur), themeColor(0xFFF5F5F7, lightTheme));
        field(c, "pos", (pos / 60) + ":" + String.format(Locale.US, "%02d", pos % 60), 0);
        field(c, "dur", dur > 0 ? ("-" + ((dur - pos) / 60) + ":" + String.format(Locale.US, "%02d", Math.max(0, dur - pos) % 60)) : "--:--", 0);
    }

    private void drawClimate(Canvas c, HudState s) {
        boolean on = s.hvacOn;
        int tone = !on ? 0xFF5A5D64 : (s.hvacHeat ? 0xFFFF9A5C : (s.hvacAc ? 0xFF7EA6FF : 0xFFF5F5F7));
        field(c, "dr", on ? String.format(Locale.US, "%.1f°", s.hvacDrTempC) : "OFF", tone);
        if (on && s.hvacAuto) copyActive(c, curL.rect("auto"));
        int bm = s.hvacBlowerMode;
        if (on && (bm == 1 || bm == 2)) copyActive(c, curL.rect("airFace"));
        if (on && (bm == 2 || bm == 3 || bm == 4)) copyActive(c, curL.rect("airFoot"));
        int step = on ? Math.max(0, Math.min(7, s.hvacBlowerStep)) : 0;
        for (int i = 0; i < step; i++) copyActive(c, curL.rect("fan" + i));
        field(c, "fanNum", on ? String.valueOf(step) : "-", 0);
        field(c, "inT", String.format(Locale.US, "%.1f°", s.inCarTempC), 0);
        field(c, "outT", String.format(Locale.US, "%.1f°", s.outdoorTempC), 0);
        if (on && s.hvacAc) copyActive(c, curL.rect("chip_ac"));
        if (on && s.hvacHeat) copyActive(c, curL.rect("chip_heat"));
        if (on && (s.hvacFrontDefog || bm == 5)) copyActive(c, curL.rect("chip_fdef"));
        if (s.hvacRearDefog) copyActive(c, curL.rect("chip_rdef"));
        if (s.hvacRecirc) copyActive(c, curL.rect("chip_recirc"));
    }

    // ---- Drawing & Text Primitives ----

    private void copyActive(Canvas c, float[] r) {
        if (curActive == null || r == null) return;
        int x0 = Math.round(r[0]) - 1, y0 = Math.round(r[1]) - 1;
        int x1 = Math.round(r[0] + r[2]) + 1, y1 = Math.round(r[1] + r[3]) + 1;
        rs.set(x0, y0, x1, y1);
        rd.set(x0, y0, x1, y1);
        c.drawBitmap(curActive, rs, rd, null);
    }

    private void roundRect(Canvas c, float x0, float y0, float x1, float y1, float rad, int color) {
        pFill.setShader(null);
        pFill.setColor(color);
        rf.set(x0, y0, x1, y1);
        c.drawRoundRect(rf, rad, rad, pFill);
    }

    private void strokeLine(Canvas c, float x0, float y0, float x1, float y1, float w, int color) {
        pIcon.setColor(color);
        pIcon.setStrokeWidth(w);
        path.reset();
        path.moveTo(x0, y0);
        path.lineTo(x1, y1);
        c.drawPath(path, pIcon);
    }

    private void softGlow(Canvas c, float x, float y, float r, int rgb, float a, boolean additive) {
        if (r <= 0.5f) return;
        int a0 = Math.max(0, Math.min(255, Math.round(a * 255)));
        int a1 = Math.max(0, Math.min(255, Math.round(a * 0.45f * 255)));
        Paint paint = additive ? pAdd : pShade;
        paint.setShader(new RadialGradient(x, y, r,
                new int[]{(a0 << 24) | rgb, (a1 << 24) | rgb, rgb & 0x00FFFFFF},
                new float[]{0f, 0.35f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(x - r, y - r, x + r, y + r, paint);
        paint.setShader(null);
    }

    private void glow(Canvas c, float x, float y, float r, int rgb, float a) {
        softGlow(c, x, y, r, rgb, a, true);
    }

    private void shadow(Canvas c, float cx, float cy, float rx, float squash, float alpha) {
        if (rx <= 0.5f) return;
        RadialGradient baseGrad = lightTheme ? shadowUnitLight : shadowUnitDark;
        if (baseGrad == null) {
            baseGrad = new RadialGradient(0f, 0f, 1f, new int[]{0xFF000000, 0x00000000},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP);
            if (lightTheme) shadowUnitLight = baseGrad;
            else shadowUnitDark = baseGrad;
        }
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255)));
        int sc = c.save();
        c.translate(cx, cy);
        c.scale(rx, rx * squash);
        pShade.setShader(baseGrad);
        pShade.setAlpha(a);
        c.drawRect(-1f, -1f, 1f, 1f, pShade);
        pShade.setAlpha(255);
        pShade.setShader(null);
        c.restoreToCount(sc);
    }

    private void drawImage(Canvas c, Bitmap bmp, float x, float y, float w, float h) {
        if (bmp == null) return;
        rf.set(x, y, x + w, y + h);
        c.drawBitmap(bmp, null, rf, pBmp);
    }

    private static boolean hasHangulOrCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if ((ch >= 0xAC00 && ch <= 0xD7AF) || (ch >= 0x3130 && ch <= 0x318F)
                    || (ch >= 0x1100 && ch <= 0x11FF) || (ch >= 0x4E00 && ch <= 0x9FFF)) {
                return true;
            }
        }
        return false;
    }

    private Paint textPaint(String t, boolean bold) {
        return hasHangulOrCjk(t) ? (bold ? pSysBold : pSysMed) : (bold ? pPubBold : pPubMed);
    }

    private float measure(String t, float size, boolean bold) {
        if (t == null || t.isEmpty()) return 0f;
        Paint p = textPaint(t, bold);
        p.setTextSize(size);
        return p.measureText(t);
    }

    private float text(Canvas c, String t, float x, float y, float size, boolean bold, int color) {
        if (t == null || t.isEmpty()) return 0f;
        Paint p = textPaint(t, bold);
        p.setTextSize(size);
        p.setTextAlign(Paint.Align.LEFT);
        p.setColor(color);
        c.drawText(t, x, y, p);
        return p.measureText(t);
    }

    private String fit(String t, float size, boolean bold, float maxW) {
        if (t == null || maxW <= 0f || measure(t, size, bold) <= maxW) return t;
        String s = t;
        while (s.length() > 1 && measure(s + "…", size, bold) > maxW) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    private void field(Canvas c, String key, String value, int color) {
        fieldWithUnit(c, key, value, color, null);
    }

    private void field(Canvas c, String key, String value, int color, boolean showUnit) {
        fieldWithUnit(c, key, value, color, showUnit ? null : "");
    }

    private void fieldCentered(Canvas c, String key, String value, float centerX, float maxW, int color) {
        Field f = curL.fields.get(key);
        if (f == null || value == null || value.isEmpty()) return;
        float fitW = maxW > 0f ? maxW : f.maxW;
        String v = fit(value, f.size, f.bold, fitW);
        float wv = measure(v, f.size, f.bold);
        int fc = color != 0 ? themeColor(color, lightTheme) : themeColor(f.color, lightTheme);
        text(c, v, centerX - wv * 0.5f, f.y, f.size, f.bold, fc);
    }

    private void fieldWithUnit(Canvas c, String key, String value, int color, String unitOverride) {
        Field f = curL.fields.get(key);
        if (f == null || value == null || value.isEmpty()) return;
        String v = fit(value, f.size, f.bold, f.maxW);
        float wv = measure(v, f.size, f.bold);
        String unitStr = unitOverride != null ? unitOverride : f.unit;
        boolean hasUnit = unitStr != null && !unitStr.isEmpty();
        float wu = hasUnit ? measure(unitStr, f.unitSize, f.unitBold) : 0f;
        float total = wv + (hasUnit ? f.gap + wu : 0f);
        float x = (f.align == 'R') ? f.x - total : (f.align == 'C' ? f.x - total / 2f : f.x);
        int fc = color != 0 ? themeColor(color, lightTheme) : themeColor(f.color, lightTheme);
        text(c, v, x, f.y, f.size, f.bold, fc);
        if (hasUnit) text(c, unitStr, x + wv + f.gap, f.y, f.unitSize, f.unitBold, themeColor(f.unitColor, lightTheme));
    }

    private void barFill(Canvas c, float[] r, float x0, float x1, int color) {
        if (r == null || x1 - x0 < 0.5f) return;
        roundRect(c, x0, r[1], x1, r[1] + r[3], r[3] / 2f, color);
    }

    // ---- Navdy Sprites ----

    private boolean navReady() {
        return navSets != null && navSets.length > 0 && navEgo != null;
    }

    private boolean navBitmaps(NavSprite sp) {
        if (!sp.tried) {
            sp.tried = true;
            sp.bmp = loadAssetBitmap("design_tesla/" + sp.asset + ".png");
            sp.lamp = loadAssetBitmap("design_tesla/" + sp.asset + "_lamp.png");
        }
        return sp.bmp != null;
    }

    private float drawNav(Canvas c, NavSprite sp, float gx, float gy, float scale, Paint paint, int lamp, float alpha) {
        if (!navBitmaps(sp)) return 0f;
        float x = gx - sp.ax * scale, y = gy - sp.ay * scale, w = sp.w * scale, h = sp.h * scale;
        shadow(c, x + w / 2f, y + h - h * 0.04f, w * 0.56f, 0.18f, (lightTheme ? 0.36f : 0.55f) * alpha);
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        paint.setAlpha(a);
        rf.set(x, y, x + w, y + h);
        c.drawBitmap(sp.bmp, null, rf, paint);
        if (lamp > 0 && sp.lamp != null) {
            Paint lp = lightTheme ? pLampLight : pLamp;
            if (lamp >= 2) {
                float g = 0.06f;
                lp.setAlpha(Math.round(a * 0.55f));
                rf.set(x - w * g, y - h * g, x + w * (1f + g), y + h * (1f + g));
                c.drawBitmap(sp.lamp, null, rf, lp);
                lp.setAlpha(a);
                rf.set(x, y, x + w, y + h);
                c.drawBitmap(sp.lamp, null, rf, lp);
                c.drawBitmap(sp.lamp, null, rf, lp);
            } else {
                lp.setAlpha(Math.round(a * (lightTheme ? 0.72f : 0.6f)));
                c.drawBitmap(sp.lamp, null, rf, lp);
            }
        }
        return sp.ay * scale;
    }

    private static int navIndex(float x, float y, float curve, float pivotX, float chaseSlope) {
        float r = (chaseSlope == 0f) ? Math.max(0f, x - pivotX) : (x - pivotX);
        float bend = chaseSlope * r + curve * r * r * 0.5f;
        double roadYaw = Math.atan(chaseSlope + curve * r);
        double deg = Math.toDegrees(Math.atan2(y + bend, x) - roadYaw);
        return Math.max(0, Math.min(24, (int) Math.round(deg / 2.0) + 12));
    }

    private static int navSetFor(NavSprite[][] sets, float elevDeg) {
        int best = 0;
        for (int i = 1; i < sets.length; i++) {
            if (Math.abs(sets[i][0].pitch - elevDeg) < Math.abs(sets[best][0].pitch - elevDeg)) best = i;
        }
        return best;
    }

    private static boolean isStationaryTarget(int egoKph, float targetSpeedMps) {
        return egoKph >= 20 && !Float.isNaN(targetSpeedMps) && Math.abs(targetSpeedMps) < 1.5f;
    }

    // ---- Light Theme Bitmap LUTs (identical to TurzxFrameRenderer.TeslaHud v1.5.15) ----

    private static int[] buildRgbLut(int[][] anchors) {
        int[] lut = new int[256];
        for (int val = 0; val < 256; val++) {
            if (val <= anchors[0][0]) {
                lut[val] = (anchors[0][1] << 16) | (anchors[0][2] << 8) | anchors[0][3];
                continue;
            }
            int rgb = (anchors[anchors.length - 1][1] << 16) | (anchors[anchors.length - 1][2] << 8) | anchors[anchors.length - 1][3];
            for (int i = 0; i < anchors.length - 1; i++) {
                int[] a0 = anchors[i], a1 = anchors[i + 1];
                if (val <= a1[0]) {
                    float t = (val - a0[0]) / (float) (a1[0] - a0[0]);
                    rgb = (Math.round(a0[1] + (a1[1] - a0[1]) * t) << 16)
                            | (Math.round(a0[2] + (a1[2] - a0[2]) * t) << 8)
                            | Math.round(a0[3] + (a1[3] - a0[3]) * t);
                    break;
                }
            }
            lut[val] = rgb;
        }
        return lut;
    }

    private static final int[] LUT_CARD = buildRgbLut(new int[][]{
            {0, 226, 230, 238}, {12, 240, 243, 248}, {24, 255, 255, 255}, {33, 241, 244, 249},
            {43, 220, 225, 235}, {54, 186, 193, 208}, {92, 112, 120, 138}, {144, 76, 83, 99},
            {245, 17, 19, 24}, {255, 17, 19, 24}
    });
    private static final int[] LUT_BAR = buildRgbLut(new int[][]{
            {0, 226, 230, 238}, {10, 235, 238, 244}, {19, 244, 246, 250}, {31, 205, 211, 223},
            {43, 194, 201, 214}, {54, 174, 182, 198}, {77, 138, 147, 166}, {92, 105, 112, 130},
            {144, 72, 79, 95}, {245, 17, 19, 24}, {255, 17, 19, 24}
    });
    private static final int[] LUT_VIZ_FG = buildRgbLut(new int[][]{
            {37, 226, 232, 240}, {54, 196, 203, 216}, {92, 112, 120, 138},
            {144, 76, 83, 99}, {245, 17, 19, 24}, {255, 17, 19, 24}
    });

    private static float rrSd(float px, float py, float x0, float y0, float w, float h, float rad) {
        float cx = x0 + w * 0.5f, cy = y0 + h * 0.5f, hx = w * 0.5f - rad, hy = h * 0.5f - rad;
        float dx = Math.max(Math.abs(px - cx) - hx, 0f), dy = Math.max(Math.abs(py - cy) - hy, 0f);
        return (float) Math.hypot(dx, dy) + Math.min(Math.max(Math.abs(px - cx) - hx, Math.abs(py - cy) - hy), 0f) - rad;
    }

    private static int blendRgb(int rgb0, int rgb1, float t) {
        if (t <= 0f) return rgb0;
        if (t >= 1f) return rgb1;
        int r0 = (rgb0 >> 16) & 0xFF, g0 = (rgb0 >> 8) & 0xFF, b0 = rgb0 & 0xFF;
        int r1 = (rgb1 >> 16) & 0xFF, g1 = (rgb1 >> 8) & 0xFF, b1 = rgb1 & 0xFF;
        return (Math.round(r0 + (r1 - r0) * t) << 16) | (Math.round(g0 + (g1 - g0) * t) << 8) | Math.round(b0 + (b1 - b0) * t);
    }

    private static boolean inBox1(int x, int y, float[] r) {
        return r != null && x >= r[0] - 1f && x <= r[0] + r[2] + 1f && y >= r[1] - 1f && y <= r[1] + r[3] + 1f;
    }

    private static Bitmap deriveLightBitmap(Bitmap src, boolean isActive, Layout lay) {
        if (src == null || lay == null) return null;
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);

        float[] vz = lay.rect("viz");
        float vx = vz != null ? vz[0] : 16f, vy = vz != null ? vz[1] : 16f;
        float vw = vz != null ? vz[2] : 864f, vh = vz != null ? vz[3] : 576f;
        float vrad = (vz != null && vz.length > 4) ? vz[4] : 28f;
        int vix0 = (int) Math.floor(vx), viy0 = (int) Math.floor(vy);
        int vix1 = (int) Math.ceil(vx + vw), viy1 = (int) Math.ceil(vy + vh);
        float[] art = lay.rect("art");
        float artRad = (art != null && art.length > 4) ? art[4] : 16f;
        int barY = Math.round(vy + vh) + 6;
        float[] heatR = lay.rect("chip_heat");
        float[][] blueChips = new float[][]{
                lay.rect("auto"), lay.rect("chip_ac"), lay.rect("chip_fdef"), lay.rect("chip_rdef"), lay.rect("chip_recirc")
        };
        float[][] blueIcons = new float[][]{
                lay.rect("airFace"), lay.rect("airFoot"), lay.rect("fan0"), lay.rect("fan1"), lay.rect("fan2"),
                lay.rect("fan3"), lay.rect("fan4"), lay.rect("fan5"), lay.rect("fan6")
        };
        final int CANVAS_RGB = 0xE2E6EE, BLUE_BG = 0xDBE7FF, BLUE_BDR = 0x3B76F6, BLUE_FG = 0x1D54D6, BLUE_TXT = 0x14306E;
        final int HEAT_BG = 0xFFE7D4, HEAT_BDR = 0xE8722A, HEAT_FG = 0xC44408;

        for (int y = 0; y < h; y++) {
            boolean inBar = y >= barY;
            float vt = Math.max(0f, Math.min(1f, (y - vy) / Math.max(1f, vh)));
            int vizBg = (vt <= 0.45f) ? blendRgb(0xD8DFE9, 0xE6EBF2, vt / 0.45f) : blendRgb(0xE6EBF2, 0xF1F4F8, (vt - 0.45f) / 0.55f);
            int rowOff = y * w;
            for (int x = 0; x < w; x++) {
                int argb = px[rowOff + x], alphaMask = argb & 0xFF000000;
                int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
                int lum = (r * 77 + g * 150 + b * 29) >> 8;
                int sat = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));

                if (isActive && inBar) {
                    if (inBox1(x, y, heatR)) {
                        int rgb = (r <= 8 && g <= 8 && b <= 8) ? CANVAS_RGB
                                : (r < 40 && b < 18 ? blendRgb(CANVAS_RGB, HEAT_BG, r / 38f)
                                : (lum <= 98 && r >= b ? blendRgb(HEAT_BG, HEAT_BDR, (r - 38) / 86f) : blendRgb(HEAT_BG, HEAT_FG, (lum - 85) / 92f)));
                        px[rowOff + x] = alphaMask | rgb;
                        continue;
                    }
                    boolean hitBlueChip = false;
                    for (float[] bc : blueChips) if (inBox1(x, y, bc)) { hitBlueChip = true; break; }
                    if (hitBlueChip) {
                        int rgb = (r <= 3 && g <= 5 && b <= 10) ? CANVAS_RGB
                                : (r <= 12 && g <= 21 && b <= 44 ? blendRgb(CANVAS_RGB, BLUE_BG, b / 41f)
                                : (sat <= 20 ? blendRgb(BLUE_BG, BLUE_TXT, (lum - 24) / 221f)
                                : (r <= 34 && g <= 56 && b <= 120 ? blendRgb(BLUE_BG, BLUE_BDR, (b - 41) / 73f) : blendRgb(BLUE_BG, BLUE_FG, (lum - 20) / 133f))));
                        px[rowOff + x] = alphaMask | rgb;
                        continue;
                    }
                    boolean hitBlueIcon = false;
                    for (float[] bi : blueIcons) if (inBox1(x, y, bi)) { hitBlueIcon = true; break; }
                    if (hitBlueIcon) {
                        px[rowOff + x] = alphaMask | blendRgb(CANVAS_RGB, BLUE_FG, b / 255f);
                        continue;
                    }
                }
                if (!isActive && inBox1(x, y, art)) {
                    float sd = rrSd(x + 0.5f, y + 0.5f, art[0], art[1], art[2], art[3], artRad);
                    px[rowOff + x] = alphaMask | (sd >= 0.8f ? 0xFFFFFF : (sd <= -0.8f ? (argb & 0x00FFFFFF) : blendRgb(0xFFFFFF, argb & 0x00FFFFFF, 0.5f - sd / 1.6f)));
                    continue;
                }
                if (x >= vix0 && x <= vix1 && y >= viy0 && y <= viy1) {
                    float sd = rrSd(x + 0.5f, y + 0.5f, vx, vy, vw, vh, vrad);
                    int rgb = (sd >= 0.9f) ? CANVAS_RGB : (sd >= -0.9f ? blendRgb(CANVAS_RGB, vizBg, (0.9f - sd) / 1.8f)
                            : (lum <= 40 ? vizBg : (lum < 56 ? blendRgb(vizBg, LUT_VIZ_FG[lum], (lum - 38) / 18f) : LUT_VIZ_FG[lum])));
                    px[rowOff + x] = alphaMask | rgb;
                    continue;
                }
                px[rowOff + x] = alphaMask | (inBar ? LUT_BAR[lum] : LUT_CARD[lum]);
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static int themeColor(int darkArgb, boolean light) {
        if (!light || darkArgb == 0) return darkArgb;
        switch (darkArgb) {
            case 0xFFF5F5F7: return 0xFF111318;
            case 0xFF8E9099: return 0xFF4C5363;
            case 0xFF5A5D64: return 0xFF70788A;
            case 0xFF6E95FF: return 0xFF1D54D6;
            case 0xFF7EA6FF: return 0xFF2563EB;
            case 0xFF3DD68C: return 0xFF16A34A;
            case 0xFFFF9A5C: return 0xFFD9530A;
            case 0xFFF5A623: return 0xFFD97706;
            case 0xFFE31937:
            case 0xFFFF4D63: return 0xFFDC2626;
            case 0xFFC9CBD1: return 0xFF334155;
            default: return darkArgb;
        }
    }

    // ---- Asset & Parser Helpers ----

    private Typeface loadTypeface(String name, Typeface fallback) {
        try {
            return Typeface.createFromAsset(assets, name);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static Paint makeTextPaint(Typeface tf, boolean bold) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(tf);
        p.setFakeBoldText(bold && tf == Typeface.DEFAULT);
        return p;
    }

    private static Paint makeTintPaint(int r, int g, int b, float gain) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setColorFilter(new ColorMatrixColorFilter(new float[]{
                r / 255f * gain, 0, 0, 0, 0,
                0, g / 255f * gain, 0, 0, 0,
                0, 0, b / 255f * gain, 0, 0,
                0, 0, 0, 1, 0
        }));
        return p;
    }

    private static Paint makeLampPaint(int color, boolean addMode) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        if (addMode) p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        return p;
    }

    private Bitmap loadAssetBitmap(String pathName) {
        try (InputStream is = assets.open(pathName)) {
            return BitmapFactory.decodeStream(is);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String readAssetText(String pathName) {
        try (InputStream is = assets.open(pathName);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Layout parseLayout(String text) {
        if (text == null) return null;
        Layout l = new Layout();
        for (String line : text.split("\n")) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] p = line.split("\t", -1);
            if (p.length >= 5 && p[0].startsWith("R:")) {
                float[] v = new float[p.length - 1];
                for (int i = 0; i < v.length; i++) v[i] = Float.parseFloat(p[i + 1]);
                l.rects.put(p[0].substring(2), v);
            } else if (p.length >= 2 && p[0].startsWith("S:")) {
                l.sizes.put(p[0].substring(2), Float.parseFloat(p[1]));
            } else if (p.length >= 13 && p[0].startsWith("F:")) {
                Field f = new Field();
                f.x = Float.parseFloat(p[1]);
                f.y = Float.parseFloat(p[2]);
                f.size = Float.parseFloat(p[3]);
                f.bold = "1".equals(p[4]);
                f.color = (int) Long.parseLong(p[5], 16);
                f.align = p[6].charAt(0);
                f.maxW = Float.parseFloat(p[7]);
                f.unit = p[8];
                f.unitSize = Float.parseFloat(p[9]);
                f.unitBold = "1".equals(p[10]);
                f.unitColor = (int) Long.parseLong(p[11], 16);
                f.gap = Float.parseFloat(p[12]);
                l.fields.put(p[0].substring(2), f);
            }
        }
        return l;
    }

    private void parseNavMeta(String text) {
        if (text == null) return;
        TreeMap<Float, NavSprite[]> bySet = new TreeMap<>();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String[] f = t.split("\\s+");
            if (f.length < 8) continue;
            try {
                float pitch = Float.parseFloat(f[1]);
                int idx = Integer.parseInt(f[2]);
                float w = Float.parseFloat(f[3]), h = Float.parseFloat(f[4]);
                float ax = Float.parseFloat(f[5]), ay = Float.parseFloat(f[6]), ppm = Float.parseFloat(f[7]);
                if (w <= 0f || h <= 0f || ppm <= 0f) continue;
                if ("navdy_ego".equals(f[0])) { navEgo = new NavSprite("navdy_ego", pitch, w, h, ax, ay, ppm); continue; }
                if ("navdy_top".equals(f[0])) { navTop = new NavSprite("navdy_top_car", pitch, w, h, ax, ay, ppm); continue; }
                if (idx < 0 || idx > 24) continue;
                NavSprite[] arr = bySet.get(pitch);
                if (arr == null) { arr = new NavSprite[25]; bySet.put(pitch, arr); }
                arr[idx] = new NavSprite(String.format(Locale.US, "%s_car_%02d", f[0], idx), pitch, w, h, ax, ay, ppm);
            } catch (NumberFormatException ignored) {}
        }
        navSets = bySet.values().toArray(new NavSprite[0][]);
        navPitches = new float[navSets.length];
        for (int i = 0; i < navSets.length; i++) {
            navPitches[i] = navSets[i][0].pitch;
        }
    }
}
