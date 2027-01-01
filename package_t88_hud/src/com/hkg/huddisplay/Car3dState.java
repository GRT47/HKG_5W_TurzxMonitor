package com.hkg.huddisplay;

/**
 * Immutable-by-swap snapshot pushed from HudRenderer to Car3dView's GL thread.
 */
public final class Car3dState {
    public float speedKph;
    public float steerDeg;
    public float curveC2;
    public float chaseYawDeg;
    public boolean parked;
    public boolean reverse;
    public boolean lightTheme;
    public float headAnim;
    public float brakeAnim;
    public float turnLeftAnim;
    public float turnRightAnim;
    public float blindLeftAnim;
    public float blindRightAnim;
    public float blindLeftDanger;
    public float blindRightDanger;
    public final float[] doorEased = new float[6];
    public float doorBlink;
    public boolean pdwActive;
    public final float[] pdwLevel = new float[6]; // FL, FC, FR, RL, RC, RR (0..3)
    public float pdwPulse;
    public float rccaLeftAnim;
    public float rccaRightAnim;
    public int bodyColorId;
    public boolean demoMode;
    public boolean visible = true;
    public long frameTimeNanos;
    public final float[] vpMat = new float[16];
    public float eyeX, eyeY, eyeZ;
    public float parkBlend;
    public boolean hasSharedCamera;

    // Reality View 3D traffic objects rendered natively by Car3dView (OpenGL ES 3.0 PBR)
    public static final int MAX_RV_OBJS = 24;
    public int rvObjCount = 0;
    public final int[] rvCls = new int[MAX_RV_OBJS];
    public final float[] rvX = new float[MAX_RV_OBJS];
    public final float[] rvY = new float[MAX_RV_OBJS];
    public final float[] rvYaw = new float[MAX_RV_OBJS];
    public final float[] rvW = new float[MAX_RV_OBJS];
    public final float[] rvL = new float[MAX_RV_OBJS];
    public final boolean[] rvBrk = new boolean[MAX_RV_OBJS];
    public final boolean[] rvLead = new boolean[MAX_RV_OBJS];
    public final float[] rvAlpha = new float[MAX_RV_OBJS];

    public void copyFrom(Car3dState s) {
        if (s == null) return;
        speedKph = s.speedKph;
        steerDeg = s.steerDeg;
        curveC2 = s.curveC2;
        chaseYawDeg = s.chaseYawDeg;
        parked = s.parked;
        reverse = s.reverse;
        lightTheme = s.lightTheme;
        headAnim = s.headAnim;
        brakeAnim = s.brakeAnim;
        turnLeftAnim = s.turnLeftAnim;
        turnRightAnim = s.turnRightAnim;
        blindLeftAnim = s.blindLeftAnim;
        blindRightAnim = s.blindRightAnim;
        blindLeftDanger = s.blindLeftDanger;
        blindRightDanger = s.blindRightDanger;
        System.arraycopy(s.doorEased, 0, doorEased, 0, 6);
        doorBlink = s.doorBlink;
        pdwActive = s.pdwActive;
        System.arraycopy(s.pdwLevel, 0, pdwLevel, 0, 6);
        pdwPulse = s.pdwPulse;
        rccaLeftAnim = s.rccaLeftAnim;
        rccaRightAnim = s.rccaRightAnim;
        bodyColorId = s.bodyColorId;
        demoMode = s.demoMode;
        visible = s.visible;
        frameTimeNanos = s.frameTimeNanos;
        hasSharedCamera = s.hasSharedCamera;
        if (s.hasSharedCamera) {
            System.arraycopy(s.vpMat, 0, vpMat, 0, 16);
            eyeX = s.eyeX;
            eyeY = s.eyeY;
            eyeZ = s.eyeZ;
            parkBlend = s.parkBlend;
        }
        rvObjCount = Math.max(0, Math.min(MAX_RV_OBJS, s.rvObjCount));
        if (rvObjCount > 0) {
            System.arraycopy(s.rvCls, 0, rvCls, 0, rvObjCount);
            System.arraycopy(s.rvX, 0, rvX, 0, rvObjCount);
            System.arraycopy(s.rvY, 0, rvY, 0, rvObjCount);
            System.arraycopy(s.rvYaw, 0, rvYaw, 0, rvObjCount);
            System.arraycopy(s.rvW, 0, rvW, 0, rvObjCount);
            System.arraycopy(s.rvL, 0, rvL, 0, rvObjCount);
            System.arraycopy(s.rvBrk, 0, rvBrk, 0, rvObjCount);
            System.arraycopy(s.rvLead, 0, rvLead, 0, rvObjCount);
            System.arraycopy(s.rvAlpha, 0, rvAlpha, 0, rvObjCount);
        }
    }
}
