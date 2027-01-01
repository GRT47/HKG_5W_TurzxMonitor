package com.hkg.huddisplay;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

/**
 * Renders a sculpted, matte Tesla/Pleos-style 3D Reality View scene directly into
 * HudRenderer's camVpMat perspective space so the 3D Kia e-Niro (Car3dView) sits inside
 * the live RVB1 world.
 *
 * Coordinate mapping (RVB1 -> HudRenderer world):
 *   RVB1 origin = ego front bumper center (world z = -EGO_BUMPER_S = -2.2m)
 *   worldX = rvY (right-positive)
 *   worldY = rvZ (up-positive)
 *   worldZ = -(2.2f + rvX) (forward = -Z)
 *   yaw = 0 -> fwd (0, -1), yaw = +pi/2 -> fwd (+1, 0), yaw = +-pi -> oncoming (0, +1)
 */
public final class RealityViewRenderer {

    private static final float EGO_BUMPER_S = 2.2f;
    private static final float NEAR_W = 0.85f;
    private static final int MAX_SORT = RealityViewState.MAX_OBJS;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();

    private final float[][] clipIn = new float[4][3];
    private final float[][] clipOut = new float[6][3];
    private final float[] ptOut = new float[3];
    private final int[] sortIdx = new int[MAX_SORT];
    private final float[] sortDepth = new float[MAX_SORT];

    // Reusable 8-corner prism buffer (0..3 bottom FL/FR/RR/RL, 4..7 top FL/FR/RR/RL)
    private final float[] bx = new float[8];
    private final float[] by = new float[8];
    private final float[] bz = new float[8];
    private final float[] sx = new float[8];
    private final float[] sy = new float[8];
    private final boolean[] sok = new boolean[8];

    private int cachedPathRgb = 0;
    private float cachedPathY0 = -1f, cachedPathY1 = -1f;
    private LinearGradient pathGrad;

    public RealityViewRenderer() {
        pFill.setStyle(Paint.Style.FILL);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeJoin(Paint.Join.ROUND);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pText.setTypeface(Typeface.DEFAULT_BOLD);
        pText.setTextAlign(Paint.Align.CENTER);
    }

    public void drawScene(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                          RealityViewState.RvFrame f, float phase, boolean lightTheme,
                          float camEyeX, float camEyeZ) {
        drawScene(c, m, vx, vy, vw, vh, f, phase, lightTheme, camEyeX, camEyeZ, false);
    }

    public void drawScene(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                          RealityViewState.RvFrame f, float phase, boolean lightTheme,
                          float camEyeX, float camEyeZ, boolean glDrawsObjects) {
        if (f == null || m == null) return;
        int fogRgb = lightTheme ? 0xEEF2F7 : 0x050811;

        // 1. Dynamic asphalt road band with smooth horizon fade
        drawAsphalt(c, m, vx, vy, vw, vh, f, lightTheme);

        // 2. Lane lines (l[0..3]) & Road edges (e[0..1]) with horizon fade
        drawLaneLines(c, m, vx, vy, vw, vh, f, phase, lightTheme);
        drawRoadEdges(c, m, vx, vy, vw, vh, f, lightTheme);

        // 3. Ego planned path ribbon (stops before lead car or stop bar)
        float leadX = 999f;
        for (int i = 0; i < f.nObj; i++) {
            RealityViewState.RvObject o = f.objs[i];
            if (o.lead && o.x > 0.5f && o.x < leadX) leadX = o.x;
        }
        drawPathRibbon(c, m, vx, vy, vw, vh, f, leadX, lightTheme);

        // 4. Stop lines & crosswalk zebra stripes
        for (int i = 0; i < f.nStop; i++) {
            drawStopLineAndCrosswalk(c, m, vx, vy, vw, vh, f, f.stops[i], lightTheme);
        }

        // 5. Floor lane arrows (painted road markings)
        for (int i = 0; i < f.nArr; i++) {
            drawFloorArrow(c, m, vx, vy, vw, vh, f.arrs[i], lightTheme);
        }

        if (glDrawsObjects) {
            // Draw only ground-plane halos & oncoming headlight cones under OpenGL ES 3D traffic meshes
            int n = Math.min(f.nObj, MAX_SORT);
            for (int i = 0; i < n; i++) {
                RealityViewState.RvObject o = f.objs[i];
                if (o.x < -1.5f || o.x > 74f || o.alpha <= 0.02f) continue;
                float wx = o.y;
                float wz = -(EGO_BUMPER_S + o.x);
                float cos = (float) Math.cos(o.yaw), sin = (float) Math.sin(o.yaw);
                boolean oncoming = Math.abs(o.yaw) > 2.0f;
                float w = (o.cls == RealityViewState.CLS_BUS) ? Math.max(2.35f, o.w)
                        : ((o.cls == RealityViewState.CLS_TRUCK) ? Math.max(2.15f, o.w)
                        : ((o.cls == RealityViewState.CLS_SUV) ? Math.max(1.86f, o.w)
                        : Math.max(1.76f, o.w)));
                float l = (o.cls == RealityViewState.CLS_BUS) ? Math.max(8.0f, o.l)
                        : ((o.cls == RealityViewState.CLS_TRUCK) ? Math.max(5.5f, o.l)
                        : Math.max(4.1f, o.l));
                if (oncoming && o.cls != RealityViewState.CLS_PED && o.cls != RealityViewState.CLS_CONE) {
                    float bf0 = l * 0.5f, bf1 = l * 0.5f + 5.6f;
                    float bw0 = w * 0.40f, bw1 = w * 0.90f;
                    path.reset();
                    if (clipAddQuad(path, m, vx, vy, vw, vh,
                            wx - bw0 * cos + bf0 * sin, 0.014f, wz - bw0 * sin - bf0 * cos,
                            wx + bw0 * cos + bf0 * sin, 0.014f, wz + bw0 * sin - bf0 * cos,
                            wx + bw1 * cos + bf1 * sin, 0.014f, wz + bw1 * sin - bf1 * cos,
                            wx - bw1 * cos + bf1 * sin, 0.014f, wz - bw1 * sin - bf1 * cos)) {
                        pFill.setShader(null);
                        pFill.setColor(withAlpha(0xFEF3C7, (lightTheme ? 0.08f : 0.13f) * o.alpha));
                        c.drawPath(path, pFill);
                    }
                }
                if (o.lead) {
                    float rw = w * 0.68f, rl = l * 0.59f;
                    path.reset();
                    if (clipAddQuad(path, m, vx, vy, vw, vh,
                            wx - rw * cos - rl * sin, 0.018f, wz - rw * sin + rl * cos,
                            wx + rw * cos - rl * sin, 0.018f, wz + rw * sin + rl * cos,
                            wx + rw * cos + rl * sin, 0.018f, wz + rw * sin - rl * cos,
                            wx - rw * cos + rl * sin, 0.018f, wz - rw * sin - rl * cos)) {
                        int haloRgb = o.brk ? 0xE05252 : 0x3B82F6;
                        pFill.setShader(null);
                        pFill.setColor(withAlpha(haloRgb, (lightTheme ? 0.10f : 0.15f) * o.alpha));
                        c.drawPath(path, pFill);
                        pStroke.setColor(withAlpha(haloRgb, 0.62f * o.alpha));
                        pStroke.setStrokeWidth(1.5f);
                        c.drawPath(path, pStroke);
                    }
                }
                if (o.cls == RealityViewState.CLS_PED) {
                    if (proj(m, vx, vy, vw, vh, wx, 0f, wz, ptOut)) {
                        float gx = ptOut[0], gy = ptOut[1];
                        float pr = Math.max(8f, Math.min(26f, 360f / Math.max(10f, o.x)));
                        pFill.setShader(null);
                        pFill.setColor(withAlpha(0xF59E0B, 0.20f * o.alpha));
                        rf.set(gx - pr, gy - pr * 0.34f, gx + pr, gy + pr * 0.34f);
                        c.drawOval(rf, pFill);
                        pStroke.setColor(withAlpha(0xF59E0B, 0.58f * o.alpha));
                        pStroke.setStrokeWidth(1.2f);
                        c.drawOval(rf, pStroke);
                    }
                }
            }
            return;
        }

        // 6. Canvas 2D fallback objects (used only when Car3dView OpenGL is disabled)
        int n = Math.min(f.nObj, MAX_SORT);
        int valid = 0;
        for (int i = 0; i < n; i++) {
            RealityViewState.RvObject o = f.objs[i];
            float wx = o.y;
            float wz = -(EGO_BUMPER_S + o.x);
            float cw = m[3] * wx + m[11] * wz + m[15];
            if (cw < 1.15f) continue;
            sortIdx[valid] = i;
            sortDepth[valid] = cw;
            valid++;
        }
        for (int i = 1; i < valid; i++) {
            int idx = sortIdx[i];
            float dp = sortDepth[i];
            int j = i - 1;
            while (j >= 0 && sortDepth[j] < dp) {
                sortIdx[j + 1] = sortIdx[j];
                sortDepth[j + 1] = sortDepth[j];
                j--;
            }
            sortIdx[j + 1] = idx;
            sortDepth[j + 1] = dp;
        }
        for (int i = 0; i < valid; i++) {
            RealityViewState.RvObject o = f.objs[sortIdx[i]];
            // Smooth atmospheric fog: distant objects blend naturally into background so e-Niro stays hero
            float fogAmt = Math.max(0f, Math.min(0.68f, (sortDepth[i] - 16f) / 68f));
            drawObject3d(c, m, vx, vy, vw, vh, o, o.alpha, fogAmt, fogRgb, lightTheme);
        }

        // 7. Cantilever traffic signal poles & floating countdown badges
        for (int i = 0; i < f.nSig; i++) {
            drawTrafficSignal3d(c, m, vx, vy, vw, vh, f.sigs[i], lightTheme);
        }
    }

    /** Crisp floating overlays drawn ABOVE Car3dView OpenGL traffic so tall buses/trucks never occlude pills or signals. */
    public void drawOverlaysAboveGl(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                    RealityViewState.RvFrame f, boolean lightTheme) {
        if (f == null || m == null) return;
        for (int i = 0; i < f.nObj; i++) {
            RealityViewState.RvObject o = f.objs[i];
            if (!o.lead || o.x < 0.5f || o.x > 74f || o.alpha <= 0.05f) continue;
            float wx = o.y, wz = -(EGO_BUMPER_S + o.x);
            float h = (o.cls == RealityViewState.CLS_BUS) ? 3.05f
                    : ((o.cls == RealityViewState.CLS_TRUCK) ? 2.75f
                    : ((o.cls == RealityViewState.CLS_SUV) ? 1.70f : 1.46f));
            if (proj(m, vx, vy, vw, vh, wx, h + 0.50f, wz, ptOut)) {
                String txt = String.format(java.util.Locale.US, "%.0fm", Math.max(0f, o.x));
                pText.setTextSize(11.6f);
                float tw = pText.measureText(txt) + 12f;
                float bh = 17.5f;
                rf.set(ptOut[0] - tw * 0.5f, ptOut[1] - bh, ptOut[0] + tw * 0.5f, ptOut[1]);
                pFill.setShader(null);
                pFill.setColor(withAlpha(o.brk ? 0x7F1D1D : 0x0F172A, 0.80f * o.alpha));
                c.drawRoundRect(rf, 8.8f, 8.8f, pFill);
                pStroke.setColor(withAlpha(o.brk ? 0xF87171 : 0x60A5FA, 0.58f * o.alpha));
                pStroke.setStrokeWidth(0.95f);
                c.drawRoundRect(rf, 8.8f, 8.8f, pStroke);
                pText.setColor(withAlpha(0xFFFFFF, o.alpha));
                c.drawText(txt, ptOut[0], rf.centerY() + 3.9f, pText);
            }
        }
        for (int i = 0; i < f.nSig; i++) {
            drawTrafficSignal3d(c, m, vx, vy, vw, vh, f.sigs[i], lightTheme);
        }
    }

    private static float horizonAlpha(float x) {
        if (x <= 32f) return 1f;
        if (x >= 65f) return 0f;
        float t = (x - 32f) / 33f;
        return 1f - t * t;
    }

    private float roadBound(RealityViewState.RvFrame f, float x, boolean right) {
        int ei = right ? 1 : 0;
        float ey = RealityViewState.evalGridY(f.edgeY[ei], x);
        if (Math.abs(ey) > 0.5f && Math.abs(ey) < 28f) return ey;
        int li = right ? 3 : 0;
        float ly = RealityViewState.evalGridY(f.laneY[li], x);
        return ly + (right ? 1.8f : -1.8f);
    }

    private void drawAsphalt(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                             RealityViewState.RvFrame f, boolean light) {
        int rgb = light ? 0x334155 : 0xDCE3EE;
        float baseA = light ? 0.085f : 0.062f;
        float[][] bands = {{-12f, 22f, 5.5f}, {22f, 38f, 5.5f}, {38f, 52f, 5f}, {52f, 65f, 6.5f}};
        float[] mults = {1.0f, 0.72f, 0.36f, 0.10f};
        pFill.setShader(null);
        for (int bi = 0; bi < bands.length; bi++) {
            float xA = bands[bi][0], xB = bands[bi][1], step = bands[bi][2];
            path.reset();
            boolean any = false;
            for (float x = xA; x < xB - 0.05f; x += step) {
                float xn = Math.min(xB, x + step);
                float xc0 = Math.max(0f, x), xc1 = Math.max(0f, xn);
                float l0 = roadBound(f, xc0, false), r0 = roadBound(f, xc0, true);
                float l1 = roadBound(f, xc1, false), r1 = roadBound(f, xc1, true);
                if (r0 < l0 + 3f) { float mid = 0.5f * (l0 + r0); l0 = mid - 1.5f; r0 = mid + 1.5f; }
                if (r1 < l1 + 3f) { float mid = 0.5f * (l1 + r1); l1 = mid - 1.5f; r1 = mid + 1.5f; }
                if (clipAddQuad(path, m, vx, vy, vw, vh,
                        l0, 0f, -(EGO_BUMPER_S + x),
                        r0, 0f, -(EGO_BUMPER_S + x),
                        r1, 0f, -(EGO_BUMPER_S + xn),
                        l1, 0f, -(EGO_BUMPER_S + xn))) {
                    any = true;
                }
            }
            if (any) {
                pFill.setColor(withAlpha(rgb, baseA * mults[bi]));
                c.drawPath(path, pFill);
            }
        }
    }

    private void drawLaneLines(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                               RealityViewState.RvFrame f, float phase, boolean light) {
        int innerRgb = light ? 0x475569 : 0xE2E8F0;
        int outerRgb = light ? 0x94A3B8 : 0x94A3B8;
        for (int li = 0; li < 4; li++) {
            float p = Math.max(0.20f, Math.min(1f, f.laneProb[li]));
            boolean inner = (li == 1 || li == 2);
            boolean dashed = !inner;
            float baseA = (inner ? 0.74f : 0.38f) * (0.45f + 0.55f * p);
            int rgb = inner ? innerRgb : outerRgb;
            float hw = inner ? 0.066f : 0.048f;
            drawGridRibbonFaded(c, m, vx, vy, vw, vh, f.laneY[li], hw, dashed, phase,
                    inner ? 0.008f : 0.006f, rgb, baseA);
        }
    }

    private void drawRoadEdges(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                               RealityViewState.RvFrame f, boolean light) {
        // Muted coral-slate curbs (no loud orange competing with the path & e-Niro)
        int rgb = light ? 0xB94A48 : 0xC8645A;
        for (int ei = 0; ei < 2; ei++) {
            drawGridRibbonFaded(c, m, vx, vy, vw, vh, f.edgeY[ei], 0.16f, false, 0f,
                    0.004f, rgb, light ? 0.06f : 0.07f);
            drawGridRibbonFaded(c, m, vx, vy, vw, vh, f.edgeY[ei], 0.068f, false, 0f,
                    0.010f, rgb, light ? 0.52f : 0.58f);
        }
    }

    private void drawGridRibbonFaded(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                     float[] gridY, float hw, boolean dashed, float phase,
                                     float yElev, int rgb, float baseAlpha) {
        pFill.setShader(null);
        if (!dashed) {
            for (int k = 0; k < RealityViewState.GRID_N - 1; k++) {
                float x0 = RealityViewState.X_GRID[k];
                float x1 = RealityViewState.X_GRID[k + 1];
                float a = baseAlpha * horizonAlpha(0.5f * (x0 + x1));
                if (a < 0.02f) continue;
                float y0 = gridY[k], y1 = gridY[k + 1];
                float dx = x1 - x0, dy = y1 - y0;
                float len = Math.max(0.01f, (float) Math.hypot(dx, dy));
                float nx = (dx / len) * hw, nz = (dy / len) * hw;
                path.reset();
                if (clipAddQuad(path, m, vx, vy, vw, vh,
                        y0 - nx, yElev, -(EGO_BUMPER_S + x0) - nz,
                        y0 + nx, yElev, -(EGO_BUMPER_S + x0) + nz,
                        y1 + nx, yElev, -(EGO_BUMPER_S + x1) + nz,
                        y1 - nx, yElev, -(EGO_BUMPER_S + x1) - nz)) {
                    pFill.setColor(withAlpha(rgb, a));
                    c.drawPath(path, pFill);
                }
            }
        } else {
            float period = 7.0f, dash = 3.4f;
            float shift = phase % period;
            for (float ds = -shift; ds < 64f; ds += period) {
                float x0 = Math.max(0f, ds);
                float x1 = Math.min(64f, ds + dash);
                if (x1 <= x0 + 0.1f) continue;
                float a = baseAlpha * horizonAlpha(0.5f * (x0 + x1));
                if (a < 0.02f) continue;
                float y0 = RealityViewState.evalGridY(gridY, x0);
                float y1 = RealityViewState.evalGridY(gridY, x1);
                float dx = x1 - x0, dy = y1 - y0;
                float len = Math.max(0.01f, (float) Math.hypot(dx, dy));
                float nx = (dx / len) * hw, nz = (dy / len) * hw;
                path.reset();
                if (clipAddQuad(path, m, vx, vy, vw, vh,
                        y0 - nx, yElev, -(EGO_BUMPER_S + x0) - nz,
                        y0 + nx, yElev, -(EGO_BUMPER_S + x0) + nz,
                        y1 + nx, yElev, -(EGO_BUMPER_S + x1) + nz,
                        y1 - nx, yElev, -(EGO_BUMPER_S + x1) - nz)) {
                    pFill.setColor(withAlpha(rgb, a));
                    c.drawPath(path, pFill);
                }
            }
        }
    }

    private void drawPathRibbon(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                RealityViewState.RvFrame f, float leadX, boolean light) {
        float xEnd = Math.min(58f, leadX < 100f ? Math.max(3.5f, leadX - 2.35f) : 58f);
        if (f.nStop > 0 && f.stops[0] > 3f && f.stops[0] < xEnd) {
            xEnd = Math.max(3.5f, f.stops[0] - 0.6f);
        }
        int rgb;
        if (f.egoBrake && leadX < 16f) rgb = light ? 0xDC2626 : 0xEF4444;
        else if (f.active) rgb = light ? 0x4F46E5 : 0x3B82F6;
        else rgb = light ? 0x64748B : 0x94A3B8;

        path.reset();
        boolean any = false;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float step = 3.0f;
        for (float x = 0f; x < xEnd - 0.05f; x += step) {
            float xn = Math.min(xEnd, x + step);
            float y0 = RealityViewState.evalGridY(f.pathY, x);
            float y1 = RealityViewState.evalGridY(f.pathY, xn);
            float hw0 = 0.86f * Math.max(0.55f, 1f - x / 130f);
            float hw1 = 0.86f * Math.max(0.55f, 1f - xn / 130f);
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    y0 - hw0, 0.015f, -(EGO_BUMPER_S + x),
                    y0 + hw0, 0.015f, -(EGO_BUMPER_S + x),
                    y1 + hw1, 0.015f, -(EGO_BUMPER_S + xn),
                    y1 - hw1, 0.015f, -(EGO_BUMPER_S + xn))) {
                any = true;
                for (int k = 0; k < 2; k++) {
                    if (proj(m, vx, vy, vw, vh, (k == 0 ? y0 : y1), 0.015f, -(EGO_BUMPER_S + (k == 0 ? x : xn)), ptOut)) {
                        if (ptOut[1] < minY) minY = ptOut[1];
                        if (ptOut[1] > maxY) maxY = ptOut[1];
                    }
                }
            }
        }
        if (!any || maxY <= minY + 1f) return;
        if (pathGrad == null || cachedPathRgb != rgb || Math.abs(cachedPathY0 - minY) > 6f || Math.abs(cachedPathY1 - maxY) > 6f) {
            cachedPathRgb = rgb;
            cachedPathY0 = minY;
            cachedPathY1 = maxY;
            float aTop = f.active ? 0.42f : 0.18f;
            pathGrad = new LinearGradient(0f, maxY, 0f, minY,
                    new int[]{withAlpha(rgb, aTop), withAlpha(rgb, aTop * 0.42f), withAlpha(rgb, 0.02f)},
                    new float[]{0f, 0.58f, 1f}, Shader.TileMode.CLAMP);
        }
        pFill.setShader(pathGrad);
        c.drawPath(path, pFill);
        pFill.setShader(null);
    }

    private void drawStopLineAndCrosswalk(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                          RealityViewState.RvFrame f, float stopX, boolean light) {
        if (stopX < 0.5f || stopX > 64f) return;
        float hFade = horizonAlpha(stopX);
        if (hFade < 0.05f) return;
        float l = Math.max(-9f, roadBound(f, stopX, false) + 0.3f);
        float r = Math.min(9f, roadBound(f, stopX, true) - 0.3f);
        if (r <= l + 2f) { l = -5.5f; r = 5.5f; }

        boolean hasRed = false;
        for (int i = 0; i < f.nSig; i++) {
            if (f.sigs[i].state == RealityViewState.SIG_RED) hasRed = true;
        }
        path.reset();
        float z = -(EGO_BUMPER_S + stopX);
        if (clipAddQuad(path, m, vx, vy, vw, vh, l, 0.02f, z + 0.22f, r, 0.02f, z + 0.22f, r, 0.02f, z - 0.22f, l, 0.02f, z - 0.22f)) {
            pFill.setShader(null);
            int rgb = hasRed ? 0xD94848 : (light ? 0x334155 : 0xE2E8F0);
            pFill.setColor(withAlpha(rgb, 0.78f * hFade));
            c.drawPath(path, pFill);
        }
        path.reset();
        boolean any = false;
        for (float sy = l + 0.4f; sy < r - 0.4f; sy += 1.25f) {
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    sy, 0.016f, z - 1.1f,
                    sy + 0.50f, 0.016f, z - 1.1f,
                    sy + 0.50f, 0.016f, z - 3.6f,
                    sy, 0.016f, z - 3.6f)) {
                any = true;
            }
        }
        if (any) {
            pFill.setColor(withAlpha(light ? 0x475569 : 0xCBD5E1, 0.16f * hFade));
            c.drawPath(path, pFill);
        }
    }

    private void drawFloorArrow(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                RealityViewState.RvArrow a, boolean light) {
        if (a.kind == RealityViewState.ARR_NONE || a.x < 1f || a.x > 60f) return;
        float hFade = horizonAlpha(a.x);
        if (hFade < 0.05f) return;
        float cos = (float) Math.cos(a.yaw), sin = (float) Math.sin(a.yaw);
        float wx0 = a.y, wz0 = -(EGO_BUMPER_S + a.x);
        int rgb = a.rec ? (light ? 0x2563EB : 0x60A5FA) : (light ? 0x475569 : 0x94A3B8);
        float al = (a.rec ? 0.72f : 0.44f) * hFade;
        pFill.setShader(null);
        pFill.setColor(withAlpha(rgb, al));

        if (a.kind == RealityViewState.ARR_DIAMOND) {
            drawLocalQuad(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.024f,
                    0f, 1.55f, 0.72f, 0f, 0f, -1.55f, -0.72f, 0f);
            return;
        }
        drawLocalQuad(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.024f,
                -0.17f, -1.45f, 0.17f, -1.45f, 0.17f, 0.58f, -0.17f, 0.58f);

        if (a.kind == RealityViewState.ARR_STRAIGHT || a.kind == RealityViewState.ARR_STRAIGHT_LEFT
                || a.kind == RealityViewState.ARR_STRAIGHT_RIGHT) {
            drawLocalTri(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.025f,
                    0f, 1.65f, -0.62f, 0.45f, 0.62f, 0.45f);
        }
        if (a.kind == RealityViewState.ARR_LEFT || a.kind == RealityViewState.ARR_STRAIGHT_LEFT
                || a.kind == RealityViewState.ARR_LEFT_UTURN) {
            drawLocalQuad(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.025f,
                    -0.17f, 0.25f, -0.17f, 0.60f, -0.88f, 0.60f, -0.88f, 0.25f);
            drawLocalTri(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.026f,
                    -1.45f, 0.42f, -0.76f, 0.92f, -0.76f, -0.06f);
        }
        if (a.kind == RealityViewState.ARR_RIGHT || a.kind == RealityViewState.ARR_STRAIGHT_RIGHT) {
            drawLocalQuad(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.025f,
                    0.17f, 0.25f, 0.88f, 0.25f, 0.88f, 0.60f, 0.17f, 0.60f);
            drawLocalTri(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.026f,
                    1.45f, 0.42f, 0.76f, -0.06f, 0.76f, 0.92f);
        }
        if (a.kind == RealityViewState.ARR_UTURN || a.kind == RealityViewState.ARR_LEFT_UTURN) {
            drawLocalQuad(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.025f,
                    -0.17f, 0.45f, -0.17f, 0.78f, -0.96f, 0.78f, -0.96f, 0.45f);
            drawLocalQuad(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.025f,
                    -0.96f, -0.45f, -0.64f, -0.45f, -0.64f, 0.78f, -0.96f, 0.78f);
            drawLocalTri(c, m, vx, vy, vw, vh, wx0, wz0, cos, sin, 0.026f,
                    -0.80f, -1.12f, -1.26f, -0.35f, -0.34f, -0.35f);
        }
    }

    private void drawLocalQuad(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                               float wx0, float wz0, float cos, float sin, float yElev,
                               float rx0, float f0, float rx1, float f1,
                               float rx2, float f2, float rx3, float f3) {
        path.reset();
        if (clipAddQuad(path, m, vx, vy, vw, vh,
                wx0 + rx0 * cos + f0 * sin, yElev, wz0 + rx0 * sin - f0 * cos,
                wx0 + rx1 * cos + f1 * sin, yElev, wz0 + rx1 * sin - f1 * cos,
                wx0 + rx2 * cos + f2 * sin, yElev, wz0 + rx2 * sin - f2 * cos,
                wx0 + rx3 * cos + f3 * sin, yElev, wz0 + rx3 * sin - f3 * cos)) {
            c.drawPath(path, pFill);
        }
    }

    private void drawLocalTri(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                              float wx0, float wz0, float cos, float sin, float yElev,
                              float rx0, float f0, float rx1, float f1, float rx2, float f2) {
        float p0x = wx0 + rx0 * cos + f0 * sin, p0z = wz0 + rx0 * sin - f0 * cos;
        float p1x = wx0 + rx1 * cos + f1 * sin, p1z = wz0 + rx1 * sin - f1 * cos;
        float p2x = wx0 + rx2 * cos + f2 * sin, p2z = wz0 + rx2 * sin - f2 * cos;
        if (!proj(m, vx, vy, vw, vh, p0x, yElev, p0z, ptOut)) return;
        float a0 = ptOut[0], b0 = ptOut[1];
        if (!proj(m, vx, vy, vw, vh, p1x, yElev, p1z, ptOut)) return;
        float a1 = ptOut[0], b1 = ptOut[1];
        if (!proj(m, vx, vy, vw, vh, p2x, yElev, p2z, ptOut)) return;
        path.reset();
        path.moveTo(a0, b0);
        path.lineTo(a1, b1);
        path.lineTo(ptOut[0], ptOut[1]);
        path.close();
        c.drawPath(path, pFill);
    }

    private void drawTrafficSignal3d(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                     RealityViewState.RvSignal sg, boolean light) {
        float wx = sg.y, wz = -(EGO_BUMPER_S + sg.x);
        if (!proj(m, vx, vy, vw, vh, wx, 0f, wz, ptOut)) return;
        float bx0 = ptOut[0], by0 = ptOut[1];
        // Slimmer cantilever post at curb side
        float armY = 3.95f;
        if (!proj(m, vx, vy, vw, vh, wx, armY, wz, ptOut)) return;
        float tx0 = ptOut[0], ty0 = ptOut[1];
        float headWx = wx - (wx > 0.5f ? 0.95f : -0.95f);
        if (!proj(m, vx, vy, vw, vh, headWx, armY, wz, ptOut)) {
            headWx = wx;
        }
        float hx = ptOut[0], hy = ptOut[1];
        float scale = Math.max(0.54f, Math.min(1.02f, Math.abs(by0 - ty0) / 76f));

        // Pole + cantilever arm
        pStroke.setColor(light ? 0x7A475569 : 0x6694A3B8);
        pStroke.setStrokeWidth(Math.max(1.6f, 2.2f * scale));
        c.drawLine(bx0, by0, tx0, ty0, pStroke);
        c.drawLine(tx0, ty0, hx, hy, pStroke);

        // Sleek horizontal 3-lamp signal head
        float hw = 27f * scale, hh = 10.5f * scale;
        rf.set(hx - hw, hy - hh, hx + hw, hy + hh);
        pFill.setShader(null);
        pFill.setColor(light ? 0xE61E293B : 0xE00F1520);
        c.drawRoundRect(rf, hh * 0.85f, hh * 0.85f, pFill);
        pStroke.setColor(light ? 0x55334155 : 0x44CBD5E1);
        pStroke.setStrokeWidth(1.0f);
        c.drawRoundRect(rf, hh * 0.85f, hh * 0.85f, pStroke);

        float r = 6.2f * scale;
        boolean red = sg.state == RealityViewState.SIG_RED;
        boolean yel = sg.state == RealityViewState.SIG_YELLOW;
        boolean grn = sg.state == RealityViewState.SIG_GREEN || sg.state == RealityViewState.SIG_STRAIGHT_LEFT;
        boolean lft = sg.state == RealityViewState.SIG_LEFT_GREEN || sg.state == RealityViewState.SIG_STRAIGHT_LEFT;

        pFill.setColor(red ? 0xFFEF4444 : 0x38EF4444);
        c.drawCircle(hx - hw * 0.56f, hy, r, pFill);
        pFill.setColor(yel ? 0xFFF59E0B : 0x38F59E0B);
        c.drawCircle(hx, hy, r, pFill);
        pFill.setColor(grn ? 0xFF22C55E : 0x3822C55E);
        c.drawCircle(hx + hw * 0.56f, hy, r, pFill);

        if (red || yel || grn || lft) {
            int gRgb = red ? 0xEF4444 : (yel ? 0xF59E0B : 0x22C55E);
            float gx = red ? (hx - hw * 0.56f) : (yel ? hx : (hx + hw * 0.56f));
            pFill.setColor(withAlpha(gRgb, 0.28f));
            c.drawCircle(gx, hy, r * 1.9f, pFill);
        }

        // Countdown / left arrow badge neatly tucked just above head
        String badge = lft
                ? (sg.remainS > 0 ? ("← " + sg.remainS + "s") : "← 좌회전")
                : (sg.remainS > 0 ? (sg.remainS + "s") : "");
        if (!badge.isEmpty()) {
            pText.setTextSize(11.4f * Math.max(0.85f, scale));
            float tw = pText.measureText(badge) + 12f;
            float bh = 17f;
            rf.set(hx - tw * 0.5f, hy - hh - bh - 4f, hx + tw * 0.5f, hy - hh - 4f);
            pFill.setColor(red ? 0xCC7F1D1D : (yel ? 0xCC78350F : 0xCC14532D));
            c.drawRoundRect(rf, 8.5f, 8.5f, pFill);
            pStroke.setColor(withAlpha(red ? 0xFCA5A5 : (yel ? 0xFCD34D : 0x86EFAC), 0.45f));
            pStroke.setStrokeWidth(0.9f);
            c.drawRoundRect(rf, 8.5f, 8.5f, pStroke);
            pText.setColor(0xFFFFFFFF);
            c.drawText(badge, hx, rf.centerY() + 3.9f, pText);
        }
    }

    private void drawObject3d(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                              RealityViewState.RvObject o, float alpha, float fogAmt, int fogRgb, boolean light) {
        if (alpha <= 0.02f) return;
        float wx = o.y;
        float wz = -(EGO_BUMPER_S + o.x);
        float cos = (float) Math.cos(o.yaw), sin = (float) Math.sin(o.yaw);
        boolean oncoming = Math.abs(o.yaw) > 2.0f;

        if (o.cls == RealityViewState.CLS_PED) {
            drawPedestrian(c, m, vx, vy, vw, vh, wx, wz, alpha, fogAmt, fogRgb, light);
            return;
        }
        if (o.cls == RealityViewState.CLS_CONE) {
            drawCone(c, m, vx, vy, vw, vh, wx, wz, alpha);
            return;
        }
        if (o.cls == RealityViewState.CLS_MOTO || o.cls == RealityViewState.CLS_BIKE) {
            drawMotoBike(c, m, vx, vy, vw, vh, wx, wz, cos, sin, alpha, fogAmt, fogRgb, light);
            return;
        }

        float w = Math.max(1.2f, Math.min(2.75f, o.w > 0.2f ? o.w : 1.86f));
        float l = Math.max(2.2f, Math.min(11.0f, o.l > 0.5f ? o.l : 4.45f));

        // Ground contact shadow + slight tire dark pad
        path.reset();
        float shw = w * 0.58f, shl = l * 0.55f;
        if (clipAddQuad(path, m, vx, vy, vw, vh,
                wx - shw * cos - shl * sin, 0.01f, wz - shw * sin + shl * cos,
                wx + shw * cos - shl * sin, 0.01f, wz + shw * sin + shl * cos,
                wx + shw * cos + shl * sin, 0.01f, wz + shw * sin - shl * cos,
                wx - shw * cos + shl * sin, 0.01f, wz - shw * sin - shl * cos)) {
            pFill.setShader(null);
            pFill.setColor(withAlpha(0x000000, (light ? 0.20f : 0.44f) * alpha));
            c.drawPath(path, pFill);
        }

        // Subtle oncoming headlight beam glow on asphalt ahead of approaching vehicles
        if (oncoming) {
            float bf0 = l * 0.5f, bf1 = l * 0.5f + 5.8f;
            float bw0 = w * 0.42f, bw1 = w * 0.92f;
            path.reset();
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    wx - bw0 * cos + bf0 * sin, 0.014f, wz - bw0 * sin - bf0 * cos,
                    wx + bw0 * cos + bf0 * sin, 0.014f, wz + bw0 * sin - bf0 * cos,
                    wx + bw1 * cos + bf1 * sin, 0.014f, wz + bw1 * sin - bf1 * cos,
                    wx - bw1 * cos + bf1 * sin, 0.014f, wz - bw1 * sin - bf1 * cos)) {
                pFill.setShader(null);
                pFill.setColor(withAlpha(0xFEF3C7, (light ? 0.08f : 0.14f) * alpha));
                c.drawPath(path, pFill);
            }
        }

        // Soft lead halo glow pad (subtle instead of harsh sharp red box)
        if (o.lead) {
            float rw = w * 0.68f, rl = l * 0.59f;
            path.reset();
            if (clipAddQuad(path, m, vx, vy, vw, vh,
                    wx - rw * cos - rl * sin, 0.018f, wz - rw * sin + rl * cos,
                    wx + rw * cos - rl * sin, 0.018f, wz + rw * sin + rl * cos,
                    wx + rw * cos + rl * sin, 0.018f, wz + rw * sin - rl * cos,
                    wx - rw * cos + rl * sin, 0.018f, wz - rw * sin - rl * cos)) {
                int haloRgb = o.brk ? 0xE05252 : 0x3B82F6;
                pFill.setShader(null);
                pFill.setColor(withAlpha(haloRgb, (light ? 0.10f : 0.14f) * alpha));
                c.drawPath(path, pFill);
                pStroke.setColor(withAlpha(haloRgb, 0.58f * alpha));
                pStroke.setStrokeWidth(1.5f);
                c.drawPath(path, pStroke);
            }
        }

        // Silky monochrome matte Tesla-FSD palette so the real 3D e-Niro remains the hero
        int rimCol = withAlpha(light ? 0x334155 : 0xCBD5E1, (light ? 0.09f : 0.10f) * alpha * (1f - fogAmt));
        float totalH;
        float lampBaseY;

        if (o.cls == RealityViewState.CLS_BUS) {
            int roofC = blendRgb(light ? 0xCBD5E1 : 0x8C99AB, fogRgb, fogAmt);
            int bodyC = blendRgb(light ? 0x94A3B8 : 0x525F72, fogRgb, fogAmt);
            int sideC = blendRgb(light ? 0x64748B : 0x354050, fogRgb, fogAmt);
            int glassC = blendRgb(light ? 0x334155 : 0x101722, fogRgb, fogAmt * 0.7f);
            int tireC = blendRgb(0x0B1018, fogRgb, fogAmt * 0.5f);

            // Dark wheel skirt
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w * 0.96f, l * 0.98f, 0f, 0.36f,
                    tireC, tireC, tireC, alpha, 0);
            // Lower painted body
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w, l, 0.30f, 1.38f,
                    bodyC, sideC, bodyC, alpha, rimCol);
            // Panoramic dark window band
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w * 0.98f, l * 0.99f, 1.36f, 2.38f,
                    glassC, glassC, glassC, alpha, 0);
            // Upper fascia & roof
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w * 0.97f, l * 0.98f, 2.36f, 2.86f,
                    roofC, sideC, bodyC, alpha, rimCol);
            // Roof HVAC pod
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w * 0.62f, l * 0.42f, 2.84f, 3.04f,
                    blendRgb(0x94A3B8, fogRgb, fogAmt), sideC, sideC, alpha, 0);
            totalH = 3.04f;
            lampBaseY = 0.78f;
        } else if (o.cls == RealityViewState.CLS_TRUCK) {
            int boxTop = blendRgb(light ? 0xCBD5E1 : 0x8491A4, fogRgb, fogAmt);
            int boxSide = blendRgb(light ? 0x7D8B9F : 0x3F4B5D, fogRgb, fogAmt);
            int boxEnd = blendRgb(light ? 0x94A3B8 : 0x5E6B7E, fogRgb, fogAmt);
            int chassis = blendRgb(0x111827, fogRgb, fogAmt * 0.6f);

            // Undercarriage + dark wheels
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w * 0.92f, l * 0.94f, 0f, 0.56f,
                    chassis, chassis, chassis, alpha, 0);
            // Cargo box
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w, l, 0.56f, 2.58f,
                    boxTop, boxSide, boxEnd, alpha, rimCol);
            // Rear vertical door seam
            float rearF = -l * 0.504f;
            drawEndStrip(c, m, vx, vy, vw, vh, wx, wz, cos, sin, rearF, -0.025f, 0.025f, 0.68f, 2.48f,
                    withAlpha(0x1E293B, 0.45f * alpha));
            totalH = 2.58f;
            lampBaseY = 0.42f;
        } else {
            // Sedan / SUV with sleek tapered greenhouse + dark glass + solid roof panel
            boolean suv = (o.cls == RealityViewState.CLS_SUV);
            float bodyH = suv ? 0.94f : 0.78f;
            float cabH = suv ? 0.68f : 0.56f;
            float cabBaseL = suv ? l * 0.66f : l * 0.56f;
            float cabTopL = suv ? l * 0.46f : l * 0.34f;
            float cabShift = suv ? -l * 0.07f : -l * 0.04f;

            int topC = o.lead
                    ? blendRgb(light ? 0xE2E8F0 : 0xB8C5D6, fogRgb, fogAmt * 0.75f)
                    : blendRgb(oncoming ? (light ? 0xCBD5E1 : 0x7E8CA0) : (light ? 0xCBD5E1 : 0x8D9BAE), fogRgb, fogAmt);
            int sideC = o.lead
                    ? blendRgb(light ? 0x7D8B9F : 0x4E5C70, fogRgb, fogAmt * 0.8f)
                    : blendRgb(light ? 0x64748B : 0x3A4658, fogRgb, fogAmt);
            int endC = o.lead
                    ? blendRgb(light ? 0xAEB9C8 : 0x8493A8, fogRgb, fogAmt * 0.75f)
                    : blendRgb(light ? 0x94A3B8 : 0x5F6D82, fogRgb, fogAmt);
            int glassC = blendRgb(light ? 0x334155 : 0x0F1622, fogRgb, fogAmt * 0.65f);
            int tireC = blendRgb(0x0B1018, fogRgb, fogAmt * 0.5f);

            // Subtle dark tire/underbody slab for grounded stance
            drawTaperedBox3d(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w * 0.92f, l * 0.84f, 0f, 0.28f,
                    tireC, tireC, tireC, alpha, 0);
            // Sculpted lower body (slightly tapered inward above beltline)
            drawTaperedBox3dEx(c, m, vx, vy, vw, vh, wx, wz, cos, sin,
                    w, l, w * 0.96f, l * 0.94f, 0f, 0.22f, bodyH,
                    topC, sideC, endC, alpha, rimCol);
            // Tapered dark glass cabin + solid body-color roof panel
            float cwx = wx + cabShift * sin;
            float cwz = wz - cabShift * cos;
            drawTaperedBox3dEx(c, m, vx, vy, vw, vh, cwx, cwz, cos, sin,
                    w * 0.88f, cabBaseL, w * 0.72f, cabTopL, 0f, bodyH - 0.02f, bodyH + cabH,
                    topC, glassC, glassC, alpha, rimCol);

            // Rear dark lower diffuser / bumper accent + LED taillamp bars
            float faceF = oncoming ? (l * 0.504f) : (-l * 0.504f);
            drawEndStrip(c, m, vx, vy, vw, vh, wx, wz, cos, sin, faceF,
                    -w * 0.42f, w * 0.42f, 0.24f, 0.36f, withAlpha(0x0F172A, 0.55f * alpha));
            if (!oncoming) {
                // Subtle license plate recess
                drawEndStrip(c, m, vx, vy, vw, vh, wx, wz, cos, sin, faceF,
                        -w * 0.14f, w * 0.14f, 0.46f, 0.57f, withAlpha(0xE2E8F0, 0.22f * alpha));
            }
            totalH = bodyH + cabH;
            lampBaseY = bodyH * 0.74f;
        }

        // Crisp slim 3D LED taillight bars / oncoming headlight bars on the visible end face
        float faceF = oncoming ? (l * 0.508f) : (-l * 0.508f);
        float barH = (o.cls == RealityViewState.CLS_BUS) ? 0.16f : 0.105f;
        float barW = w * 0.25f;
        float barOut = w * 0.22f;
        int lampRgb = oncoming ? 0xF8FAFC : (o.brk ? 0xEF4444 : 0xB91C1C);
        float lampA = (oncoming || o.brk) ? (0.88f * alpha) : (0.42f * alpha);

        for (int side = -1; side <= 1; side += 2) {
            float x0 = side > 0 ? barOut : -(barOut + barW);
            float x1 = side > 0 ? (barOut + barW) : -barOut;
            drawEndStrip(c, m, vx, vy, vw, vh, wx, wz, cos, sin, faceF,
                    x0, x1, lampBaseY - barH * 0.5f, lampBaseY + barH * 0.5f,
                    withAlpha(lampRgb, lampA));
            if (o.brk || oncoming) {
                // Subtle tight glow halo matching LED bar width
                float cx = wx + (0.5f * (x0 + x1)) * cos + faceF * sin;
                float cz = wz + (0.5f * (x0 + x1)) * sin - faceF * cos;
                if (proj(m, vx, vy, vw, vh, cx, lampBaseY, cz, ptOut)) {
                    float gr = Math.max(4f, Math.min(13f, 160f / Math.max(10f, o.x)));
                    pFill.setShader(null);
                    pFill.setColor(withAlpha(lampRgb, oncoming ? 0.24f * alpha : 0.22f * alpha));
                    c.drawCircle(ptOut[0], ptOut[1], gr, pFill);
                }
            }
        }
        // Center high-mount brake lamp bar for braking cars/SUVs
        if (!oncoming && o.brk && (o.cls == RealityViewState.CLS_CAR || o.cls == RealityViewState.CLS_SUV)) {
            drawEndStrip(c, m, vx, vy, vw, vh, wx, wz, cos, sin, faceF,
                    -w * 0.14f, w * 0.14f, totalH - 0.08f, totalH - 0.02f, withAlpha(0xFF2B3A, 0.90f * alpha));
        }

        // Compact glass distance pill above lead car
        if (o.lead && proj(m, vx, vy, vw, vh, wx, totalH + 0.52f, wz, ptOut)) {
            String txt = String.format(java.util.Locale.US, "%.0fm", Math.max(0f, o.x));
            pText.setTextSize(11.6f);
            float tw = pText.measureText(txt) + 12f;
            float bh = 17.5f;
            rf.set(ptOut[0] - tw * 0.5f, ptOut[1] - bh, ptOut[0] + tw * 0.5f, ptOut[1]);
            pFill.setShader(null);
            pFill.setColor(withAlpha(o.brk ? 0x7F1D1D : 0x0F172A, 0.78f * alpha));
            c.drawRoundRect(rf, 8.8f, 8.8f, pFill);
            pStroke.setColor(withAlpha(o.brk ? 0xF87171 : 0x60A5FA, 0.55f * alpha));
            pStroke.setStrokeWidth(0.9f);
            c.drawRoundRect(rf, 8.8f, 8.8f, pStroke);
            pText.setColor(withAlpha(0xFFFFFF, alpha));
            c.drawText(txt, ptOut[0], rf.centerY() + 3.9f, pText);
        }
    }

    private void drawMotoBike(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                              float wx, float wz, float cos, float sin,
                              float alpha, float fogAmt, int fogRgb, boolean light) {
        if (!proj(m, vx, vy, vw, vh, wx, 0f, wz, ptOut)) return;
        float gx = ptOut[0], gy = ptOut[1];
        if (!proj(m, vx, vy, vw, vh, wx, 1.58f, wz, ptOut)) return;
        float h = Math.max(14f, Math.abs(gy - ptOut[1]));
        float tw = h * 0.24f;
        pFill.setShader(null);
        // Shadow
        pFill.setColor(withAlpha(0x000000, 0.35f * alpha));
        rf.set(gx - tw * 1.3f, gy - tw * 0.35f, gx + tw * 1.3f, gy + tw * 0.35f);
        c.drawOval(rf, pFill);
        // Wheel + lower fairing
        pFill.setColor(withAlpha(blendRgb(0x1E293B, fogRgb, fogAmt * 0.5f), alpha));
        rf.set(gx - tw * 0.36f, gy - h * 0.44f, gx + tw * 0.36f, gy);
        c.drawRoundRect(rf, tw * 0.35f, tw * 0.35f, pFill);
        // Rider torso
        pFill.setColor(withAlpha(blendRgb(light ? 0x475569 : 0xCBD5E1, fogRgb, fogAmt), alpha));
        rf.set(gx - tw * 0.56f, gy - h * 0.78f, gx + tw * 0.56f, gy - h * 0.30f);
        c.drawRoundRect(rf, tw * 0.42f, tw * 0.42f, pFill);
        // Helmet
        pFill.setColor(withAlpha(blendRgb(0xF1F5F9, fogRgb, fogAmt * 0.8f), alpha));
        c.drawCircle(gx, gy - h * 0.89f, h * 0.125f, pFill);
        // Small rear LED taillight bar
        pFill.setColor(withAlpha(0xEF4444, 0.90f * alpha));
        rf.set(gx - tw * 0.32f, gy - h * 0.38f, gx + tw * 0.32f, gy - h * 0.31f);
        c.drawRoundRect(rf, 2f, 2f, pFill);
    }

    private void drawPedestrian(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                float wx, float wz, float alpha, float fogAmt, int fogRgb, boolean light) {
        if (!proj(m, vx, vy, vw, vh, wx, 0f, wz, ptOut)) return;
        float gx = ptOut[0], gy = ptOut[1];
        if (!proj(m, vx, vy, vw, vh, wx, 1.72f, wz, ptOut)) return;
        float h = Math.max(12f, Math.abs(gy - ptOut[1]));
        float w = h * 0.30f;
        pFill.setShader(null);
        // Ground amber safety ring
        pFill.setColor(withAlpha(0xF59E0B, 0.22f * alpha));
        rf.set(gx - w * 1.35f, gy - w * 0.42f, gx + w * 1.35f, gy + w * 0.42f);
        c.drawOval(rf, pFill);
        pStroke.setColor(withAlpha(0xF59E0B, 0.55f * alpha));
        pStroke.setStrokeWidth(1.2f);
        c.drawOval(rf, pStroke);

        int legsCol = withAlpha(blendRgb(light ? 0x1E293B : 0x64748B, fogRgb, fogAmt), alpha);
        int bodyCol = withAlpha(blendRgb(light ? 0x334155 : 0xE2E8F0, fogRgb, fogAmt), alpha);
        // Two slim legs
        pFill.setColor(legsCol);
        rf.set(gx - w * 0.34f, gy - h * 0.38f, gx - w * 0.05f, gy - h * 0.02f);
        c.drawRoundRect(rf, w * 0.14f, w * 0.14f, pFill);
        rf.set(gx + w * 0.05f, gy - h * 0.38f, gx + w * 0.34f, gy - h * 0.02f);
        c.drawRoundRect(rf, w * 0.14f, w * 0.14f, pFill);
        // Torso
        pFill.setColor(bodyCol);
        rf.set(gx - w * 0.42f, gy - h * 0.72f, gx + w * 0.42f, gy - h * 0.33f);
        c.drawRoundRect(rf, w * 0.30f, w * 0.30f, pFill);
        // Head
        c.drawCircle(gx, gy - h * 0.855f, h * 0.115f, pFill);
    }

    private void drawCone(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                          float wx, float wz, float alpha) {
        if (!proj(m, vx, vy, vw, vh, wx, 0f, wz, ptOut)) return;
        float gx = ptOut[0], gy = ptOut[1];
        if (!proj(m, vx, vy, vw, vh, wx, 0.72f, wz, ptOut)) return;
        float h = Math.max(8f, Math.abs(gy - ptOut[1]));
        float hw = h * 0.40f;
        path.reset();
        path.moveTo(gx, gy - h);
        path.lineTo(gx - hw, gy);
        path.lineTo(gx + hw, gy);
        path.close();
        pFill.setShader(null);
        pFill.setColor(withAlpha(0xF97316, 0.96f * alpha));
        c.drawPath(path, pFill);
        pStroke.setColor(withAlpha(0xFFFFFF, 0.88f * alpha));
        pStroke.setStrokeWidth(Math.max(1.2f, h * 0.14f));
        c.drawLine(gx - hw * 0.42f, gy - h * 0.44f, gx + hw * 0.42f, gy - h * 0.44f, pStroke);
    }

    private void drawEndStrip(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                              float wx, float wz, float cos, float sin, float faceF,
                              float x0, float x1, float y0, float y1, int color) {
        path.reset();
        if (clipAddQuad(path, m, vx, vy, vw, vh,
                wx + x0 * cos + faceF * sin, y0, wz + x0 * sin - faceF * cos,
                wx + x1 * cos + faceF * sin, y0, wz + x1 * sin - faceF * cos,
                wx + x1 * cos + faceF * sin, y1, wz + x1 * sin - faceF * cos,
                wx + x0 * cos + faceF * sin, y1, wz + x0 * sin - faceF * cos)) {
            pFill.setShader(null);
            pFill.setColor(color);
            c.drawPath(path, pFill);
        }
    }

    private void drawTaperedBox3d(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                  float wx, float wz, float cos, float sin,
                                  float w, float l, float y0, float y1,
                                  int topRgb, int sideRgb, int endRgb, float alpha, int rimCol) {
        drawTaperedBox3dEx(c, m, vx, vy, vw, vh, wx, wz, cos, sin, w, l, w, l, 0f, y0, y1,
                topRgb, sideRgb, endRgb, alpha, rimCol);
    }

    private void drawTaperedBox3dEx(Canvas c, float[] m, float vx, float vy, float vw, float vh,
                                    float wx, float wz, float cos, float sin,
                                    float bw, float bl, float tw, float tl, float topFwdShift,
                                    float y0, float y1,
                                    int topRgb, int sideRgb, int endRgb, float alpha, int rimCol) {
        float bhw = bw * 0.5f, bhl = bl * 0.5f;
        float thw = tw * 0.5f, thl = tl * 0.5f;
        float[] blx = {-bhw, bhw, bhw, -bhw};
        float[] blf = {bhl, bhl, -bhl, -bhl};
        float[] tlx = {-thw, thw, thw, -thw};
        float[] tlf = {thl + topFwdShift, thl + topFwdShift, -thl + topFwdShift, -thl + topFwdShift};
        for (int i = 0; i < 4; i++) {
            float btx = wx + blx[i] * cos + blf[i] * sin;
            float btz = wz + blx[i] * sin - blf[i] * cos;
            bx[i] = btx; by[i] = y0; bz[i] = btz;
            sok[i] = proj(m, vx, vy, vw, vh, btx, y0, btz, ptOut);
            if (sok[i]) { sx[i] = ptOut[0]; sy[i] = ptOut[1]; }

            float ttx = wx + tlx[i] * cos + tlf[i] * sin;
            float ttz = wz + tlx[i] * sin - tlf[i] * cos;
            bx[i + 4] = ttx; by[i + 4] = y1; bz[i + 4] = ttz;
            sok[i + 4] = proj(m, vx, vy, vw, vh, ttx, y1, ttz, ptOut);
            if (sok[i + 4]) { sx[i + 4] = ptOut[0]; sy[i + 4] = ptOut[1]; }
        }
        pFill.setShader(null);
        int[][] faces = {{3, 0, 4, 7, sideRgb}, {1, 2, 6, 5, sideRgb}, {0, 1, 5, 4, endRgb}, {2, 3, 7, 6, endRgb}};
        float[] fw = new float[4];
        int[] fIdx = {0, 1, 2, 3};
        for (int f = 0; f < 4; f++) {
            int a = faces[f][0], b = faces[f][1];
            float mx = 0.5f * (bx[a] + bx[b]), mz = 0.5f * (bz[a] + bz[b]);
            fw[f] = m[3] * mx + m[11] * mz + m[15];
        }
        for (int i = 1; i < 4; i++) {
            int key = fIdx[i];
            float kd = fw[key];
            int j = i - 1;
            while (j >= 0 && fw[fIdx[j]] < kd) {
                fIdx[j + 1] = fIdx[j];
                j--;
            }
            fIdx[j + 1] = key;
        }
        for (int i = 0; i < 4; i++) {
            int[] fc = faces[fIdx[i]];
            drawFace(c, fc[0], fc[1], fc[2], fc[3], withAlpha(fc[4], alpha), rimCol);
        }
        drawFace(c, 4, 5, 6, 7, withAlpha(topRgb, alpha), rimCol);
    }

    private void drawFace(Canvas c, int a, int b, int cc, int d, int col, int rimCol) {
        if (!sok[a] || !sok[b] || !sok[cc] || !sok[d]) return;
        path.reset();
        path.moveTo(sx[a], sy[a]);
        path.lineTo(sx[b], sy[b]);
        path.lineTo(sx[cc], sy[cc]);
        path.lineTo(sx[d], sy[d]);
        path.close();
        pFill.setColor(col);
        c.drawPath(path, pFill);
        if (rimCol != 0) {
            pStroke.setColor(rimCol);
            pStroke.setStrokeWidth(0.75f);
            c.drawPath(path, pStroke);
        }
    }

    private boolean proj(float[] m, float vx, float vy, float vw, float vh,
                         float x, float y, float z, float[] out) {
        float w = m[3] * x + m[7] * y + m[11] * z + m[15];
        if (w < NEAR_W) return false;
        float iw = 1f / w;
        out[0] = vx + vw * (0.5f + 0.5f * (m[0] * x + m[4] * y + m[8] * z + m[12]) * iw);
        out[1] = vy + vh * (0.5f - 0.5f * (m[1] * x + m[5] * y + m[9] * z + m[13]) * iw);
        out[2] = w;
        return true;
    }

    private boolean clipAddQuad(Path dst, float[] m, float vx, float vy, float vw, float vh,
                                float x0, float y0, float z0, float x1, float y1, float z1,
                                float x2, float y2, float z2, float x3, float y3, float z3) {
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

        int outN = 0;
        boolean allIn = clipIn[0][2] >= NEAR_W && clipIn[1][2] >= NEAR_W
                && clipIn[2][2] >= NEAR_W && clipIn[3][2] >= NEAR_W;
        if (allIn) {
            outN = 4;
            for (int i = 0; i < 4; i++) {
                clipOut[i][0] = clipIn[i][0];
                clipOut[i][1] = clipIn[i][1];
                clipOut[i][2] = clipIn[i][2];
            }
        } else {
            if (clipIn[0][2] < NEAR_W && clipIn[1][2] < NEAR_W
                    && clipIn[2][2] < NEAR_W && clipIn[3][2] < NEAR_W) {
                return false;
            }
            for (int i = 0; i < 4; i++) {
                float[] a = clipIn[i], b = clipIn[(i + 1) & 3];
                boolean ain = a[2] >= NEAR_W, bin = b[2] >= NEAR_W;
                if (ain) {
                    clipOut[outN][0] = a[0]; clipOut[outN][1] = a[1]; clipOut[outN][2] = a[2];
                    outN++;
                }
                if (ain != bin && outN < 6) {
                    float t = (NEAR_W - a[2]) / (b[2] - a[2]);
                    clipOut[outN][0] = a[0] + (b[0] - a[0]) * t;
                    clipOut[outN][1] = a[1] + (b[1] - a[1]) * t;
                    clipOut[outN][2] = NEAR_W;
                    outN++;
                }
            }
        }
        if (outN < 3) return false;
        for (int i = 0; i < outN; i++) {
            float iw = 1f / clipOut[i][2];
            float px = vx + vw * (0.5f + 0.5f * clipOut[i][0] * iw);
            float py = vy + vh * (0.5f - 0.5f * clipOut[i][1] * iw);
            if (i == 0) dst.moveTo(px, py);
            else dst.lineTo(px, py);
        }
        dst.close();
        return true;
    }

    private static int blendRgb(int fgRgb, int bgRgb, float amt) {
        if (amt <= 0.001f) return fgRgb & 0x00FFFFFF;
        if (amt >= 0.999f) return bgRgb & 0x00FFFFFF;
        int fr = (fgRgb >> 16) & 0xFF, fg = (fgRgb >> 8) & 0xFF, fb = fgRgb & 0xFF;
        int br = (bgRgb >> 16) & 0xFF, bg = (bgRgb >> 8) & 0xFF, bb = bgRgb & 0xFF;
        int r = Math.round(fr + (br - fr) * amt);
        int g = Math.round(fg + (bg - fg) * amt);
        int b = Math.round(fb + (bb - fb) * amt);
        return (r << 16) | (g << 8) | b;
    }

    private static int withAlpha(int rgb, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (a << 24) | (rgb & 0x00FFFFFF);
    }
}
