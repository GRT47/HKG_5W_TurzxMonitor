package com.hkg.huddisplay;

/**
 * Stateful, allocation-free 3D virtual intersection fusion engine.
 * Combines Method 1 (active TBT guidance dead-reckoned at 60 FPS with post-pass coasting)
 * and Method 2 (headunit e-Horizon [STUBInfo]/[POSInfo] free-drive branches and [0x4E] SideStreet mask).
 */
public final class IntersectionTracker {

    public static final int TYPE_NONE = 0;
    public static final int TYPE_CROSS_4WAY = 1;
    public static final int TYPE_T_LEFT = 2;
    public static final int TYPE_T_RIGHT = 3;
    public static final int TYPE_T_BOTH = 4;
    public static final int TYPE_FORK_LEFT = 5;
    public static final int TYPE_FORK_RIGHT = 6;
    public static final int TYPE_ROUNDABOUT = 7;

    public static final int MAX_VISIBLE = 2;
    public static final int STUB_STRIDE = 4; // [distM, angleDeg, lanes, complexFlag]

    // Numeric turn kinds matching HudState.TBT_* so this class compiles cleanly without Android imports.
    private static final int TBT_LEFT = 1;
    private static final int TBT_RIGHT = 2;
    private static final int TBT_SLIGHT_LEFT = 3;
    private static final int TBT_SLIGHT_RIGHT = 4;
    private static final int TBT_SHARP_LEFT = 5;
    private static final int TBT_SHARP_RIGHT = 6;
    private static final int TBT_UTURN = 7;
    private static final int TBT_ROUNDABOUT = 8;

    private static final int MAX_CANDIDATES = 6;
    private static final int MAX_EH_GROUPS = 4;

    public static final class VirtualIntersection {
        public int type = TYPE_NONE;
        public float distM = 0f;
        public float halfLenM = 5.4f;
        public float leftAngleDeg = -90f;
        public float rightAngleDeg = 90f;
        public boolean hasLeft = false;
        public boolean hasRight = false;
        public boolean hasStraight = true;
        public boolean hasStopLine = false;
        public int highlightTurn = 0; // -1 left, +1 right, 0 neutral
        public float alpha = 0f;
        public boolean fromTbt = false;

        void reset() {
            type = TYPE_NONE;
            distM = 0f;
            halfLenM = 5.4f;
            leftAngleDeg = -90f;
            rightAngleDeg = 90f;
            hasLeft = false;
            hasRight = false;
            hasStraight = true;
            hasStopLine = false;
            highlightTurn = 0;
            alpha = 0f;
            fromTbt = false;
        }

        void copyFrom(VirtualIntersection src) {
            type = src.type;
            distM = src.distM;
            halfLenM = src.halfLenM;
            leftAngleDeg = src.leftAngleDeg;
            rightAngleDeg = src.rightAngleDeg;
            hasLeft = src.hasLeft;
            hasRight = src.hasRight;
            hasStraight = src.hasStraight;
            hasStopLine = src.hasStopLine;
            highlightTurn = src.highlightTurn;
            alpha = src.alpha;
            fromTbt = src.fromTbt;
        }
    }

    // Method 1 TBT dead-reckoning state
    private boolean tbtActive = false;
    private boolean tbtCoasting = false;
    private int tbtLastRawDist = 0;
    private float tbtSmoothDistM = 0f;
    private int tbtLockedKind = 0;
    private int tbtLockedSideMask = 0;

    // Pre-allocated scratch structures (zero per-frame allocations)
    private final VirtualIntersection tbtCand = new VirtualIntersection();
    private final VirtualIntersection[] ehGroups = new VirtualIntersection[MAX_EH_GROUPS];
    private final float[] ehGroupLanes = new float[MAX_EH_GROUPS];
    private final boolean[] ehGroupComplex = new boolean[MAX_EH_GROUPS];
    private final boolean[] ehGroupConsumed = new boolean[MAX_EH_GROUPS];
    private final VirtualIntersection[] pool = new VirtualIntersection[MAX_CANDIDATES];
    private int visCount = 0;

    public IntersectionTracker() {
        for (int i = 0; i < MAX_EH_GROUPS; i++) ehGroups[i] = new VirtualIntersection();
        for (int i = 0; i < MAX_CANDIDATES; i++) pool[i] = new VirtualIntersection();
    }

    public void reset() {
        tbtActive = false;
        tbtCoasting = false;
        tbtLastRawDist = 0;
        tbtSmoothDistM = 0f;
        tbtLockedKind = 0;
        tbtLockedSideMask = 0;
        visCount = 0;
        for (int i = 0; i < MAX_CANDIDATES; i++) pool[i].reset();
    }

    private static boolean isIntersectionTbtKind(int kind) {
        return kind == TBT_LEFT || kind == TBT_RIGHT
                || kind == TBT_SLIGHT_LEFT || kind == TBT_SLIGHT_RIGHT
                || kind == TBT_SHARP_LEFT || kind == TBT_SHARP_RIGHT
                || kind == TBT_ROUNDABOUT || kind == TBT_UTURN;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        if (Math.abs(edge1 - edge0) < 1e-5f) return x >= edge1 ? 1f : 0f;
        float t = clamp((x - edge0) / (edge1 - edge0), 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    private static int resolveJunctionType(boolean hasL, float leftAng, boolean hasR, float rightAng, boolean hasStraight) {
        if (hasL && hasR) {
            return hasStraight ? TYPE_CROSS_4WAY : TYPE_T_BOTH;
        }
        if (hasL) {
            return (Math.abs(leftAng) < 50f) ? TYPE_FORK_LEFT : TYPE_T_LEFT;
        }
        if (hasR) {
            return (Math.abs(rightAng) < 50f) ? TYPE_FORK_RIGHT : TYPE_T_RIGHT;
        }
        return TYPE_NONE;
    }

    private static void buildTbtCandidate(int kind, float distM, int sideMask, VirtualIntersection out) {
        out.reset();
        out.distM = distM;
        out.halfLenM = 5.4f;
        out.leftAngleDeg = -90f;
        out.rightAngleDeg = 90f;
        out.hasStraight = true;
        out.hasStopLine = true;
        out.fromTbt = true;

        boolean validMask = sideMask > 0 && sideMask < 0xFFFF;
        boolean maskStraight = !validMask || (sideMask & 0x8003) != 0;
        boolean maskRight = !validMask || (sideMask & 0x00FC) != 0;
        boolean maskLeft = !validMask || (sideMask & 0x7E00) != 0;

        switch (kind) {
            case TBT_LEFT:
            case TBT_SHARP_LEFT:
                out.hasLeft = true;
                out.hasRight = validMask ? maskRight : true;
                out.hasStraight = validMask ? maskStraight : true;
                out.leftAngleDeg = (kind == TBT_SHARP_LEFT) ? -115f : -90f;
                out.highlightTurn = -1;
                out.type = resolveJunctionType(out.hasLeft, out.leftAngleDeg, out.hasRight, out.rightAngleDeg, out.hasStraight);
                break;
            case TBT_RIGHT:
            case TBT_SHARP_RIGHT:
                out.hasRight = true;
                out.hasLeft = validMask ? maskLeft : true;
                out.hasStraight = validMask ? maskStraight : true;
                out.rightAngleDeg = (kind == TBT_SHARP_RIGHT) ? 115f : 90f;
                out.highlightTurn = 1;
                out.type = resolveJunctionType(out.hasLeft, out.leftAngleDeg, out.hasRight, out.rightAngleDeg, out.hasStraight);
                break;
            case TBT_SLIGHT_LEFT:
                out.type = TYPE_FORK_LEFT;
                out.hasLeft = true;
                out.hasRight = false;
                out.leftAngleDeg = -34f;
                out.hasStopLine = false;
                out.highlightTurn = -1;
                out.halfLenM = 4.6f;
                break;
            case TBT_SLIGHT_RIGHT:
                out.type = TYPE_FORK_RIGHT;
                out.hasRight = true;
                out.hasLeft = false;
                out.rightAngleDeg = 34f;
                out.hasStopLine = false;
                out.highlightTurn = 1;
                out.halfLenM = 4.6f;
                break;
            case TBT_ROUNDABOUT:
                out.type = TYPE_ROUNDABOUT;
                out.hasLeft = true;
                out.hasRight = true;
                out.hasStraight = true;
                out.hasStopLine = true;
                out.halfLenM = 8.2f;
                out.highlightTurn = 0;
                break;
            case TBT_UTURN:
                out.type = TYPE_T_LEFT;
                out.hasLeft = true;
                out.hasRight = false;
                out.hasStraight = true;
                out.leftAngleDeg = -90f;
                out.hasStopLine = true;
                out.highlightTurn = -1;
                break;
            default:
                out.type = TYPE_NONE;
                break;
        }
    }

    public void update(float dt, long wallNowMs, int speedKph, String gear, boolean parked, boolean pdwHide,
                       int tbtDistM, int tbtTurnKind, int tbtSideMask, float[] ehStubs, long ehMs) {
        if (parked || "R".equals(gear) || pdwHide) {
            reset();
            return;
        }
        float dtSafe = clamp(dt, 0f, 0.25f);
        float vMps = Math.max(0f, speedKph) / 3.6f;

        // --- Method 1: Smooth TBT distance tracking + post-pass coasting ---
        boolean validTbtNow = isIntersectionTbtKind(tbtTurnKind) && tbtDistM > 0 && tbtDistM <= 125;
        if (validTbtNow) {
            if (!tbtActive || tbtCoasting || tbtDistM > tbtLastRawDist + 25) {
                tbtSmoothDistM = tbtDistM;
                tbtActive = true;
                tbtCoasting = false;
            } else {
                if (vMps > 0.25f) {
                    tbtSmoothDistM -= vMps * dtSafe;
                }
                if (tbtDistM != tbtLastRawDist) {
                    float diff = clamp(tbtDistM - tbtSmoothDistM, -12f, 12f);
                    tbtSmoothDistM += diff * 0.45f;
                }
                tbtSmoothDistM = clamp(tbtSmoothDistM, tbtDistM - 12f, tbtDistM + 12f);
            }
            tbtLastRawDist = tbtDistM;
            tbtLockedKind = tbtTurnKind;
            tbtLockedSideMask = tbtSideMask;
        } else if (tbtActive) {
            if (tbtSmoothDistM < 28f && tbtSmoothDistM > -17f) {
                tbtCoasting = true;
                tbtSmoothDistM -= Math.max(vMps, 4.5f) * dtSafe;
                if (tbtSmoothDistM <= -16.5f) {
                    tbtActive = false;
                    tbtCoasting = false;
                }
            } else {
                tbtActive = false;
                tbtCoasting = false;
            }
        }

        boolean hasTbtCand = false;
        if (tbtActive) {
            buildTbtCandidate(tbtLockedKind, tbtSmoothDistM, tbtLockedSideMask, tbtCand);
            hasTbtCand = (tbtCand.type != TYPE_NONE);
        }

        // --- Method 2: Headunit e-Horizon [STUBInfo] grouping ---
        int nEhGroups = 0;
        long ehAgeMs = wallNowMs - ehMs;
        if (ehStubs != null && ehStubs.length >= STUB_STRIDE && ehAgeMs >= 0L && ehAgeMs < 15_000L) {
            float elapsedSec = clamp(ehAgeMs / 1000f, 0f, 15f);
            int nRaw = ehStubs.length / STUB_STRIDE;
            for (int i = 0; i < nRaw; i++) {
                int b = i * STUB_STRIDE;
                float rawDist = ehStubs[b];
                float angDeg = ehStubs[b + 1];
                float lanes = ehStubs[b + 2];
                boolean cpx = ehStubs[b + 3] > 0.5f;
                if (Float.isNaN(rawDist) || Float.isNaN(angDeg)) continue;
                if (Math.abs(angDeg) < 18f || Math.abs(angDeg) > 155f) continue;

                float d = rawDist - vMps * elapsedSec;
                if (d < -16f || d > 115f) continue;

                int gi = -1;
                for (int g = 0; g < nEhGroups; g++) {
                    if (Math.abs(d - ehGroups[g].distM) <= 15f) {
                        gi = g;
                        break;
                    }
                }
                if (gi < 0) {
                    if (nEhGroups >= MAX_EH_GROUPS) continue;
                    gi = nEhGroups++;
                    ehGroups[gi].reset();
                    ehGroups[gi].distM = d;
                    ehGroupLanes[gi] = lanes;
                    ehGroupComplex[gi] = cpx;
                    ehGroupConsumed[gi] = false;
                } else {
                    ehGroups[gi].distM = 0.5f * (ehGroups[gi].distM + d);
                    if (lanes > ehGroupLanes[gi]) ehGroupLanes[gi] = lanes;
                    if (cpx) ehGroupComplex[gi] = true;
                }

                VirtualIntersection grp = ehGroups[gi];
                if (angDeg < 0f) {
                    if (!grp.hasLeft || Math.abs(angDeg) > Math.abs(grp.leftAngleDeg)) {
                        grp.leftAngleDeg = clamp(angDeg, -145f, -20f);
                    }
                    grp.hasLeft = true;
                } else {
                    if (!grp.hasRight || Math.abs(angDeg) > Math.abs(grp.rightAngleDeg)) {
                        grp.rightAngleDeg = clamp(angDeg, 20f, 145f);
                    }
                    grp.hasRight = true;
                }
            }

            for (int g = 0; g < nEhGroups; g++) {
                VirtualIntersection grp = ehGroups[g];
                grp.halfLenM = clamp(3.2f + ehGroupLanes[g] * 1.05f, 4.2f, 7.0f);
                grp.hasStraight = true;
                grp.hasStopLine = (grp.hasLeft && Math.abs(grp.leftAngleDeg) >= 50f)
                        || (grp.hasRight && Math.abs(grp.rightAngleDeg) >= 50f)
                        || ehGroupComplex[g];
                grp.highlightTurn = 0;
                grp.fromTbt = false;
                grp.type = resolveJunctionType(grp.hasLeft, grp.leftAngleDeg, grp.hasRight, grp.rightAngleDeg, true);
            }
        }

        // --- Fusion: merge TBT + matching e-Horizon group within +-30m ---
        int candCount = 0;
        if (hasTbtCand) {
            if (tbtCand.type != TYPE_ROUNDABOUT) {
                int bestG = -1;
                float bestDiff = 30f;
                for (int g = 0; g < nEhGroups; g++) {
                    if (ehGroups[g].type == TYPE_NONE) continue;
                    float diff = Math.abs(ehGroups[g].distM - tbtCand.distM);
                    if (diff <= bestDiff) {
                        bestDiff = diff;
                        bestG = g;
                    }
                }
                if (bestG >= 0) {
                    VirtualIntersection grp = ehGroups[bestG];
                    ehGroupConsumed[bestG] = true;
                    boolean needLeft = (tbtCand.highlightTurn < 0) || grp.hasLeft;
                    boolean needRight = (tbtCand.highlightTurn > 0) || grp.hasRight;
                    tbtCand.hasLeft = needLeft;
                    tbtCand.hasRight = needRight;
                    if (grp.hasLeft) tbtCand.leftAngleDeg = grp.leftAngleDeg;
                    if (grp.hasRight) tbtCand.rightAngleDeg = grp.rightAngleDeg;
                    tbtCand.halfLenM = Math.max(tbtCand.halfLenM, grp.halfLenM);
                    tbtCand.type = resolveJunctionType(tbtCand.hasLeft, tbtCand.leftAngleDeg,
                            tbtCand.hasRight, tbtCand.rightAngleDeg, tbtCand.hasStraight);
                }
            }
            pool[candCount++].copyFrom(tbtCand);
        }

        for (int g = 0; g < nEhGroups && candCount < MAX_CANDIDATES; g++) {
            if (ehGroupConsumed[g] || ehGroups[g].type == TYPE_NONE) continue;
            pool[candCount++].copyFrom(ehGroups[g]);
        }

        // Compute distance fade alpha and filter active candidates
        int activeCount = 0;
        for (int i = 0; i < candCount; i++) {
            VirtualIntersection vi = pool[i];
            float aFar = smoothstep(105f, 76f, vi.distM);
            float aNear = smoothstep(-16f, -5f, vi.distM);
            vi.alpha = aFar * aNear;
            if (vi.alpha > 0.01f && vi.type != TYPE_NONE) {
                if (activeCount != i) {
                    pool[activeCount].copyFrom(vi);
                }
                activeCount++;
            }
        }

        // Sort farthest-first (descending distM) so painter's order is clean in 3D
        for (int i = 1; i < activeCount; i++) {
            for (int j = i; j > 0 && pool[j - 1].distM < pool[j].distM; j--) {
                float tmpD = pool[j - 1].distM;
                int tmpT = pool[j - 1].type;
                float tmpHl = pool[j - 1].halfLenM;
                float tmpLa = pool[j - 1].leftAngleDeg;
                float tmpRa = pool[j - 1].rightAngleDeg;
                boolean tmpL = pool[j - 1].hasLeft;
                boolean tmpR = pool[j - 1].hasRight;
                boolean tmpSt = pool[j - 1].hasStraight;
                boolean tmpSl = pool[j - 1].hasStopLine;
                int tmpHt = pool[j - 1].highlightTurn;
                float tmpAl = pool[j - 1].alpha;
                boolean tmpFt = pool[j - 1].fromTbt;

                pool[j - 1].copyFrom(pool[j]);

                VirtualIntersection dst = pool[j];
                dst.distM = tmpD;
                dst.type = tmpT;
                dst.halfLenM = tmpHl;
                dst.leftAngleDeg = tmpLa;
                dst.rightAngleDeg = tmpRa;
                dst.hasLeft = tmpL;
                dst.hasRight = tmpR;
                dst.hasStraight = tmpSt;
                dst.hasStopLine = tmpSl;
                dst.highlightTurn = tmpHt;
                dst.alpha = tmpAl;
                dst.fromTbt = tmpFt;
            }
        }

        visCount = Math.min(MAX_VISIBLE, activeCount);
    }

    public int getVisible(VirtualIntersection[] out) {
        if (out == null || visCount <= 0) return 0;
        int n = Math.min(visCount, out.length);
        for (int i = 0; i < n; i++) {
            out[i] = pool[i];
        }
        return n;
    }
}
