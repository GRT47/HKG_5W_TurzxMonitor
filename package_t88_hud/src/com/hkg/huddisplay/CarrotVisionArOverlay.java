package com.hkg.huddisplay;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import java.util.Locale;

/**
 * Calibrated AR overlay drawn on top of Carrot Vision live H.264 video frames.
 * Mirrors origin/carrot-wip home_drive.js + road_overlay_geometry_renderer.js:
 * - Intrinsics: ar_ox (1928x1208, f=2648) or os04c10 (1344x760, f=1141.5), scaled to videoW x videoH
 * - Extrinsics: VIEW_FROM_DEVICE * rotFromEuler(roll, pitch, yaw) from liveCalibration
 * - Road geometry: position (z + 1.22m), laneLines[0..3] (z + 0m), roadEdges[0..1] (z + 0m)
 * - Leads: leadOne & leadTwo chevrons at (dRel, -yRel +- 1.2, pathZ(dRel) + 1.22m) with radar/vision colors
 */
public final class CarrotVisionArOverlay {

    private static final float PATH_Z_OFFSET = 1.22f;
    private static final float PATH_HALF_WIDTH = 0.85f;
    private static final float LEAD_HALF_WIDTH = 1.20f;
    private static final float LEAD_EMA_ALPHA_20HZ = 0.85f;
    private static final float C3_FRAME_MS = 50f;
    private static final int MAX_STATIONS = ModelRoadGeometry.NUM_STATIONS;

    private static final class LeadEma {
        float fx = Float.NaN;
        float fy = Float.NaN;
        float fw = Float.NaN;
        int trackId = -1;
        long lastMs = 0L;

        void reset() {
            fx = Float.NaN;
            fy = Float.NaN;
            fw = Float.NaN;
            trackId = -1;
            lastMs = 0L;
        }
    }

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rf = new RectF();

    // Cached 3x3 calibTransform = intrinsics * (VIEW_FROM_DEVICE * rotFromEuler(r,p,y))
    private final float[] m = new float[9];
    private int cachedSensor = -1;
    private int cachedVideoW = -1;
    private int cachedVideoH = -1;
    private float cachedRoll = Float.NaN;
    private float cachedPitch = Float.NaN;
    private float cachedYaw = Float.NaN;
    private boolean matrixValid = false;

    // Reusable projected screen buffers (zero per-frame allocations)
    private final float[] leftX = new float[MAX_STATIONS];
    private final float[] leftY = new float[MAX_STATIONS];
    private final float[] rightX = new float[MAX_STATIONS];
    private final float[] rightY = new float[MAX_STATIONS];
    private final boolean[] ptOk = new boolean[MAX_STATIONS];
    private final float[] projOut = new float[2];
    private final float[] projOut2 = new float[2];

    private final LeadEma[] leadEmas = {new LeadEma(), new LeadEma()};
    private final TelemetryClient.ModelFrameEntry syncedModelScratch = new TelemetryClient.ModelFrameEntry();

    private float pathGradYTop = -1f;
    private float pathGradYBot = -1f;
    private int pathGradRgb = 0;
    private LinearGradient pathGrad;

    public CarrotVisionArOverlay() {
        pFill.setStyle(Paint.Style.FILL);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeJoin(Paint.Join.ROUND);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pText.setTypeface(Typeface.DEFAULT_BOLD);
        pText.setTextAlign(Paint.Align.CENTER);
    }

    public void reset() {
        leadEmas[0].reset();
        leadEmas[1].reset();
        matrixValid = false;
    }

    public void draw(Canvas c, int viewW, int viewH,
                     HudState s, TelemetryClient telemetry,
                     int videoW, int videoH, long syncFrameId,
                     float cornerRadiusPx) {
        if (s == null || viewW <= 0 || viewH <= 0 || videoW < 160 || videoH < 100) return;
        if (!s.commaConnected && !s.commaDirectConnected) return;
        if (!s.calibValid) return;

        ensureTransform(s.roadCamSensor, videoW, videoH, s.calibRoll, s.calibPitch, s.calibYaw);
        if (!matrixValid) return;

        // Exact symmetric CENTER_CROP mapping matching EglRenderer.setLayoutAspectRatio(viewW/viewH)
        float coverScale = Math.max((float) viewW / videoW, (float) viewH / videoH);
        float tx = (viewW - videoW * coverScale) * 0.5f;
        float ty = (viewH - videoH * coverScale) * 0.5f;

        // Pick CVF1 frame-synced modelV2 snapshot if available, else latest HudState modelV2
        boolean useSynced = false;
        if (telemetry != null && syncFrameId > 0L) {
            useSynced = telemetry.copySyncedModel(syncFrameId, syncedModelScratch) > 0L;
        }
        boolean modelOk = useSynced || s.modelValid;
        boolean pathOk = useSynced ? syncedModelScratch.pathValid : s.modelPathValid;
        float[] pathY = useSynced ? syncedModelScratch.pathY : s.modelPathY;
        float[] pathZ = useSynced ? syncedModelScratch.pathZ : s.modelPathZ;
        float[][] laneY = useSynced ? syncedModelScratch.laneY : s.modelLaneY;
        float[][] laneZ = useSynced ? syncedModelScratch.laneZ : s.modelLaneZ;
        boolean[] laneValid = useSynced ? syncedModelScratch.laneValid : s.modelLaneValid;
        float[] laneProb = useSynced ? syncedModelScratch.laneProb : s.modelLaneProb;
        float[][] edgeY = useSynced ? syncedModelScratch.edgeY : s.modelEdgeY;
        float[][] edgeZ = useSynced ? syncedModelScratch.edgeZ : s.modelEdgeZ;
        boolean[] edgeValid = useSynced ? syncedModelScratch.edgeValid : s.modelEdgeValid;
        float[] edgeStd = useSynced ? syncedModelScratch.edgeStd : s.modelEdgeStd;

        int sc = c.save();
        if (cornerRadiusPx > 0.5f) {
            rf.set(0f, 0f, viewW, viewH);
            path.reset();
            path.addRoundRect(rf, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW);
            c.clipPath(path);
        }

        if (modelOk) {
            // 1. Road edges (zOffset = 0)
            for (int ei = 0; ei < ModelRoadGeometry.NUM_EDGES; ei++) {
                if (!edgeValid[ei]) continue;
                float std = Math.max(0f, Math.min(1f, edgeStd[ei]));
                float alpha = Math.max(0.14f, Math.min(0.75f, 1.0f - std));
                drawPolyline(c, edgeY[ei], edgeZ[ei], 0f, coverScale, tx, ty,
                        withAlpha(0xFF5A36, alpha), 3.0f);
            }

            // 2. Lane lines (zOffset = 0)
            for (int li = 0; li < ModelRoadGeometry.NUM_LANES; li++) {
                if (!laneValid[li]) continue;
                float prob = Math.max(0f, Math.min(0.95f, laneProb[li]));
                if (prob < 0.10f) continue;
                boolean inner = (li == 1 || li == 2);
                float alpha = Math.max(0.16f, Math.min(0.85f, prob * (inner ? 1.0f : 0.72f)));
                int rgb = inner ? 0xF8FAFC : 0xCBD5E1;
                drawPolyline(c, laneY[li], laneZ[li], 0f, coverScale, tx, ty,
                        withAlpha(rgb, alpha), inner ? 3.2f : 2.2f);
            }

            // 3. Ego driving path ribbon (zOffset = +1.22m matching openpilot/home_drive.js)
            if (pathOk) {
                boolean active = s.isCruiseEngaged() || s.isSteeringEngaged();
                int rgb = active ? 0x22D3EE : 0x94A3B8;
                if (s.longActive && s.isTrafficStopping(System.currentTimeMillis())) {
                    rgb = 0xF97316;
                }
                drawPathRibbon(c, pathY, pathZ, PATH_Z_OFFSET, PATH_HALF_WIDTH,
                        coverScale, tx, ty, rgb, active ? 0.44f : 0.24f);
            }
        }

        // 4. Lead cars (draw leadTwo behind leadOne)
        long nowMs = SystemClock.uptimeMillis();
        if (s.leadTwoStatus && s.leadTwoRadar && s.leadTwoDistM > 0.5f) {
            drawLeadMarker(c, 1, s.leadTwoDistM, s.leadTwoYRelM, s.leadTwoVRelMs,
                    true, s.leadTwoRadarTrackId, pathOk, pathZ,
                    coverScale, tx, ty, viewW, viewH, nowMs, true);
        }
        if (s.leadOneStatus && s.leadOneDistM > 0.5f) {
            boolean isRadar = s.leadOneRadar || s.leadOneRadarTrackId >= 0;
            drawLeadMarker(c, 0, s.leadOneDistM, s.leadOneYRelM, s.leadOneVRelMs,
                    isRadar, s.leadOneRadarTrackId, pathOk, pathZ,
                    coverScale, tx, ty, viewW, viewH, nowMs, false);
        } else {
            leadEmas[0].reset();
        }
        if (!(s.leadTwoStatus && s.leadTwoRadar)) {
            leadEmas[1].reset();
        }

        c.restoreToCount(sc);
    }

    private void ensureTransform(int sensor, int videoW, int videoH,
                                 float roll, float pitch, float yaw) {
        if (matrixValid && sensor == cachedSensor
                && videoW == cachedVideoW && videoH == cachedVideoH
                && roll == cachedRoll && pitch == cachedPitch && yaw == cachedYaw) {
            return;
        }
        cachedSensor = sensor;
        cachedVideoW = videoW;
        cachedVideoH = videoH;
        cachedRoll = roll;
        cachedPitch = pitch;
        cachedYaw = yaw;

        // Mirror of home_drive.js ROAD_CAMERA_PROFILES
        float baseW = (sensor == 3) ? 1344f : 1928f;
        float baseH = (sensor == 3) ? 760f : 1208f;
        float focal = (sensor == 3) ? 1141.5f : 2648.0f;

        float fx = focal * (videoW / baseW);
        float fy = focal * (videoH / baseH);
        float cx = videoW * 0.5f;
        float cy = videoH * 0.5f;

        double sr = Math.sin(roll), cr = Math.cos(roll);
        double sp = Math.sin(pitch), cp = Math.cos(pitch);
        double sy = Math.sin(yaw), cyaw = Math.cos(yaw);

        // rotFromEuler (3x3)
        float r00 = (float) (cyaw * cp);
        float r01 = (float) (cyaw * sp * sr - sy * cr);
        float r02 = (float) (cyaw * sp * cr + sy * sr);
        float r10 = (float) (sy * cp);
        float r11 = (float) (sy * sp * sr + cyaw * cr);
        float r12 = (float) (sy * sp * cr - cyaw * sr);
        float r20 = (float) (-sp);
        float r21 = (float) (cp * sr);
        float r22 = (float) (cp * cr);

        // VIEW_FROM_DEVICE = [[0,1,0],[0,0,1],[1,0,0]] => rows of (V*R) are [R_row1, R_row2, R_row0]
        // calibTransform = intrinsics * (V*R)
        m[0] = fx * r10 + cx * r00;
        m[1] = fx * r11 + cx * r01;
        m[2] = fx * r12 + cx * r02;

        m[3] = fy * r20 + cy * r00;
        m[4] = fy * r21 + cy * r01;
        m[5] = fy * r22 + cy * r02;

        m[6] = r00;
        m[7] = r01;
        m[8] = r02;

        matrixValid = true;
    }

    private boolean projectToStage(float x, float y, float z,
                                   float scale, float tx, float ty, float[] out) {
        float vz = m[6] * x + m[7] * y + m[8] * z;
        if (Float.isNaN(vz) || vz <= 0.1f) return false;
        float vx = (m[0] * x + m[1] * y + m[2] * z) / vz;
        float vy = (m[3] * x + m[4] * y + m[5] * z) / vz;
        if (Float.isNaN(vx) || Float.isNaN(vy)) return false;
        out[0] = vx * scale + tx;
        out[1] = vy * scale + ty;
        return true;
    }

    private void drawPolyline(Canvas c, float[] ys, float[] zs, float zOffset,
                              float scale, float tx, float ty,
                              int color, float strokeWidth) {
        path.reset();
        boolean started = false;
        for (int i = 0; i < MAX_STATIONS; i++) {
            float x = Math.max(2.0f, ModelRoadGeometry.STATIONS_X[i]);
            if (x > 95f) break;
            if (!projectToStage(x, ys[i], zs[i] + zOffset, scale, tx, ty, projOut)) continue;
            if (!started) {
                path.moveTo(projOut[0], projOut[1]);
                started = true;
            } else {
                path.lineTo(projOut[0], projOut[1]);
            }
        }
        if (!started) return;
        pStroke.setColor(color);
        pStroke.setStrokeWidth(strokeWidth);
        c.drawPath(path, pStroke);
    }

    private void drawPathRibbon(Canvas c, float[] ys, float[] zs, float zOffset,
                                float halfW, float scale, float tx, float ty,
                                int rgb, float maxAlpha) {
        int validCount = 0;
        float minY = Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (int i = 0; i < MAX_STATIONS; i++) {
            float x = (i == 0) ? 3.0f : ModelRoadGeometry.STATIONS_X[i];
            if (x > 85f) {
                ptOk[i] = false;
                continue;
            }
            float y = (i == 0) ? ModelRoadGeometry.evalY(ys, x, 0f) : ys[i];
            float z = (i == 0) ? ModelRoadGeometry.evalY(zs, x, 0f) : zs[i];
            float taper = Math.max(0.55f, 1.0f - (x / 160f));
            float hw = halfW * taper;
            boolean okL = projectToStage(x, y - hw, z + zOffset, scale, tx, ty, projOut);
            boolean okR = projectToStage(x, y + hw, z + zOffset, scale, tx, ty, projOut2);
            if (okL && okR) {
                ptOk[i] = true;
                leftX[i] = projOut[0];
                leftY[i] = projOut[1];
                rightX[i] = projOut2[0];
                rightY[i] = projOut2[1];
                float avgY = 0.5f * (projOut[1] + projOut2[1]);
                if (avgY < minY) minY = avgY;
                if (avgY > maxY) maxY = avgY;
                validCount++;
            } else {
                ptOk[i] = false;
            }
        }
        if (validCount < 2 || maxY <= minY + 2f) return;

        path.reset();
        boolean started = false;
        for (int i = 0; i < MAX_STATIONS; i++) {
            if (!ptOk[i]) continue;
            if (!started) {
                path.moveTo(leftX[i], leftY[i]);
                started = true;
            } else {
                path.lineTo(leftX[i], leftY[i]);
            }
        }
        for (int i = MAX_STATIONS - 1; i >= 0; i--) {
            if (!ptOk[i]) continue;
            path.lineTo(rightX[i], rightY[i]);
        }
        path.close();

        if (pathGrad == null || Math.abs(minY - pathGradYTop) > 4f
                || Math.abs(maxY - pathGradYBot) > 4f || rgb != pathGradRgb) {
            pathGradYTop = minY;
            pathGradYBot = maxY;
            pathGradRgb = rgb;
            pathGrad = new LinearGradient(0f, maxY, 0f, minY,
                    new int[]{withAlpha(rgb, maxAlpha), withAlpha(rgb, maxAlpha * 0.45f), withAlpha(rgb, 0.04f)},
                    new float[]{0f, 0.58f, 1f}, Shader.TileMode.CLAMP);
        }
        pFill.setShader(pathGrad);
        c.drawPath(path, pFill);
        pFill.setShader(null);

        pStroke.setColor(withAlpha(rgb, Math.min(0.85f, maxAlpha + 0.25f)));
        pStroke.setStrokeWidth(2.0f);
        path.reset();
        started = false;
        for (int i = 0; i < MAX_STATIONS; i++) {
            if (!ptOk[i]) continue;
            if (!started) { path.moveTo(leftX[i], leftY[i]); started = true; }
            else path.lineTo(leftX[i], leftY[i]);
        }
        c.drawPath(path, pStroke);
        path.reset();
        started = false;
        for (int i = 0; i < MAX_STATIONS; i++) {
            if (!ptOk[i]) continue;
            if (!started) { path.moveTo(rightX[i], rightY[i]); started = true; }
            else path.lineTo(rightX[i], rightY[i]);
        }
        c.drawPath(path, pStroke);
    }

    private void drawLeadMarker(Canvas c, int slot, float distM, float yRelM, float vRelMs,
                                boolean radarConfirmed, int trackId,
                                boolean pathOk, float[] pathZ,
                                float scale, float tx, float ty,
                                int viewW, int viewH, long nowMs, boolean secondary) {
        // radarState.yRel is left-positive; calibrated device frame y is right-positive
        float yCenter = -yRelM;
        float zRoad = pathOk ? ModelRoadGeometry.evalY(pathZ, distM, 0f) : 0f;
        float z = zRoad + PATH_Z_OFFSET;

        if (!projectToStage(distM, yCenter - LEAD_HALF_WIDTH, z, scale, tx, ty, projOut)) return;
        if (!projectToStage(distM, yCenter + LEAD_HALF_WIDTH, z, scale, tx, ty, projOut2)) return;

        float rawW = Math.abs(projOut2[0] - projOut[0]);
        if (Float.isNaN(rawW) || rawW < 4f) return;

        float rawCx = 0.5f * (projOut[0] + projOut2[0]);
        float rawCy = 0.5f * (projOut[1] + projOut2[1]);
        float minW = secondary ? 28f : 38f;
        float maxW = secondary ? 150f : 230f;
        float clampedW = Math.max(minW, Math.min(maxW, rawW));
        float clampedCx = Math.max(24f, Math.min(viewW - 24f, rawCx));
        float clampedCy = Math.max(48f, Math.min(viewH - 26f, rawCy));

        LeadEma ema = leadEmas[slot];
        float dt = ema.lastMs > 0L ? Math.max(0f, Math.min(500f, nowMs - ema.lastMs)) : C3_FRAME_MS;
        float alpha = (float) Math.pow(LEAD_EMA_ALPHA_20HZ, dt / C3_FRAME_MS);
        boolean same = ema.trackId == trackId && !Float.isNaN(ema.fx);
        float cx = same ? (ema.fx * alpha + clampedCx * (1f - alpha)) : clampedCx;
        float cy = same ? (ema.fy * alpha + clampedCy * (1f - alpha)) : clampedCy;
        float w = same ? (ema.fw * alpha + clampedW * (1f - alpha)) : clampedW;
        ema.fx = cx;
        ema.fy = cy;
        ema.fw = w;
        ema.trackId = trackId;
        ema.lastMs = nowMs;

        float hw = w * 0.5f;
        float triH = Math.max(18f, w * (secondary ? 0.42f : 0.50f));
        float apexY = cy;
        float topY = apexY - triH;

        int fillRgb = secondary ? 0x64748B : (radarConfirmed ? 0xEF4444 : 0xF59E0B);
        int edgeRgb = secondary ? 0xCBD5E1 : (radarConfirmed ? 0xFCA5A5 : 0xFDE68A);
        float fillAlpha = secondary ? 0.24f : 0.34f;
        float edgeAlpha = secondary ? 0.65f : 0.92f;

        // Openpilot / Carrot Vision style downward chevron triangle
        path.reset();
        path.moveTo(cx - hw, topY);
        path.lineTo(cx + hw, topY);
        path.lineTo(cx, apexY);
        path.close();

        pFill.setShader(null);
        pFill.setColor(withAlpha(fillRgb, fillAlpha));
        c.drawPath(path, pFill);
        pStroke.setColor(withAlpha(edgeRgb, edgeAlpha));
        pStroke.setStrokeWidth(secondary ? 1.8f : 2.6f);
        c.drawPath(path, pStroke);

        // Compact distance & radar indicator pill
        String label = secondary
                ? String.format(Locale.US, "%.0fm", distM)
                : (radarConfirmed
                ? String.format(Locale.US, "R %.0fm", distM)
                : String.format(Locale.US, "%.0fm", distM));
        pText.setTextSize(secondary ? 11.5f : 13.5f);
        float tw = pText.measureText(label);
        float pw = tw + 14f;
        float ph = secondary ? 18f : 21f;
        float py0 = Math.max(8f, topY - ph - 3f);
        float px0 = Math.max(8f, Math.min(viewW - pw - 8f, cx - pw * 0.5f));
        rf.set(px0, py0, px0 + pw, py0 + ph);
        pFill.setColor(withAlpha(secondary ? 0x0F172A : (radarConfirmed ? 0x7F1D1D : 0x78350F), 0.86f));
        c.drawRoundRect(rf, ph * 0.5f, ph * 0.5f, pFill);
        pStroke.setColor(withAlpha(edgeRgb, 0.78f));
        pStroke.setStrokeWidth(1.2f);
        c.drawRoundRect(rf, ph * 0.5f, ph * 0.5f, pStroke);
        pText.setColor(0xFFFFFFFF);
        c.drawText(label, px0 + pw * 0.5f, py0 + ph * 0.5f + (secondary ? 4.0f : 4.6f), pText);
    }

    private static int withAlpha(int rgb, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
        return (a << 24) | (rgb & 0x00FFFFFF);
    }
}
