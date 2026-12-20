package com.hkg.huddisplay;

import java.nio.ByteBuffer;

/**
 * Decodes Comma 3X compact_state CVS1 modelV2 frames (position, laneLines[0..3],
 * laneLineProbs[0..3], roadEdges[0..1], roadEdgeStds[0..1]) onto a fixed 12-station
 * forward grid and provides fast allocation-free interpolation and tangent evaluation.
 */
public final class ModelRoadGeometry {

    public static final float[] STATIONS_X = {
        0f, 3f, 6f, 10f, 15f, 22f, 30f, 40f, 52f, 66f, 82f, 100f
    };
    public static final int NUM_STATIONS = 12;
    public static final int NUM_LANES = 4;
    public static final int NUM_EDGES = 2;

    private static final int MAX_RAW_PTS = 64;

    public static final class ParsedModel {
        public long frameId = -1L;
        public final float[] pathY = new float[NUM_STATIONS];
        public final float[] pathZ = new float[NUM_STATIONS];
        public boolean pathValid = false;
        public float curveC2 = 0f;
        public float laneConfPct = 0f;

        public final float[][] laneY = new float[NUM_LANES][NUM_STATIONS];
        public final float[][] laneZ = new float[NUM_LANES][NUM_STATIONS];
        public final boolean[] laneValid = new boolean[NUM_LANES];
        public final float[] laneProb = new float[NUM_LANES];

        public final float[][] edgeY = new float[NUM_EDGES][NUM_STATIONS];
        public final float[][] edgeZ = new float[NUM_EDGES][NUM_STATIONS];
        public final boolean[] edgeValid = new boolean[NUM_EDGES];
        public final float[] edgeStd = new float[]{1.5f, 1.5f};

        private final float[] tmpX = new float[MAX_RAW_PTS];
        private final float[] tmpY = new float[MAX_RAW_PTS];
        private final float[] tmpZ = new float[MAX_RAW_PTS];
        private final float[] tmpLaneW = new float[NUM_LANES];
        private final float[] tmpEdgeW = new float[NUM_EDGES];

        public void clear() {
            frameId = -1L;
            pathValid = false;
            curveC2 = 0f;
            laneConfPct = 0f;
            for (int i = 0; i < NUM_STATIONS; i++) {
                pathZ[i] = 0f;
            }
            for (int i = 0; i < NUM_LANES; i++) {
                laneValid[i] = false;
                laneProb[i] = 0f;
                for (int j = 0; j < NUM_STATIONS; j++) laneZ[i][j] = 0f;
            }
            for (int i = 0; i < NUM_EDGES; i++) {
                edgeValid[i] = false;
                edgeStd[i] = 1.5f;
                for (int j = 0; j < NUM_STATIONS; j++) edgeZ[i][j] = 0f;
            }
        }
    }

    private ModelRoadGeometry() {}

    public static boolean decodeModelV2Frame(byte[] buf, ByteBuffer bb, int base, int len, ParsedModel out) {
        if (buf == null || bb == null || out == null) return false;
        int end = base + len;
        int p = base + 16; // after 8B header + frameId(u32) + frameIdExtra(u32)
        if (p + 2 > end) return false;

        out.clear();
        out.frameId = bb.getInt(base + 8) & 0xFFFFFFFFL;

        // 1. position (XYZ_SCHEMA: x u16_cm_list, y i16_mm_list, z i16_mm_list)
        int posN = parseXyz(bb, p, end, out.tmpX, out.tmpY, out.tmpZ);
        if (posN < 0) return false;
        p = skipXyz(bb, p, end);
        if (p < 0) return false;

        out.pathValid = resampleOntoStationsXyz(out.tmpX, out.tmpY, out.tmpZ, posN, 8f, 12f, out.pathY, out.pathZ);

        // 2. velocity.x (i16_cm_list)
        if (p + 2 > end) return finalizeRoadCurvature(out);
        int velCnt = bb.getShort(p) & 0xFFFF;
        p += 2 + velCnt * 2;
        if (p > end) return finalizeRoadCurvature(out);

        // 3. laneLines (struct_list XYZ_SCHEMA -> u8 count!)
        if (p + 1 > end) return finalizeRoadCurvature(out);
        int lineCnt = buf[p++] & 0xFF;
        for (int li = 0; li < lineCnt && p <= end; li++) {
            if (li < NUM_LANES) {
                int ln = parseXyz(bb, p, end, out.tmpX, out.tmpY, out.tmpZ);
                if (ln >= 0) {
                    out.laneValid[li] = resampleOntoStationsXyz(out.tmpX, out.tmpY, out.tmpZ, ln, 8f, 24f, out.laneY[li], out.laneZ[li]);
                }
            }
            p = skipXyz(bb, p, end);
            if (p < 0) return finalizeRoadCurvature(out);
        }

        // 4. laneLineProbs (f32_list: u16 count + count * f32)
        if (p + 2 > end) return finalizeRoadCurvature(out);
        int probCnt = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + probCnt * 4 > end) return finalizeRoadCurvature(out);
        for (int i = 0; i < probCnt && i < NUM_LANES; i++) {
            float pr = bb.getFloat(p + i * 4);
            if (!Float.isNaN(pr)) {
                out.laneProb[i] = Math.max(0f, Math.min(1f, pr));
            }
        }
        float bestInner = Math.max(out.laneProb[1], out.laneProb[2]);
        out.laneConfPct = Math.round(bestInner * 100f);
        p += probCnt * 4;

        // 5. roadEdges (struct_list XYZ_SCHEMA -> u8 count!)
        if (p + 1 > end) return finalizeRoadCurvature(out);
        int edgeCnt = buf[p++] & 0xFF;
        for (int ei = 0; ei < edgeCnt && p <= end; ei++) {
            if (ei < NUM_EDGES) {
                int en = parseXyz(bb, p, end, out.tmpX, out.tmpY, out.tmpZ);
                if (en >= 0) {
                    out.edgeValid[ei] = resampleOntoStationsXyz(out.tmpX, out.tmpY, out.tmpZ, en, 8f, 28f, out.edgeY[ei], out.edgeZ[ei]);
                }
            }
            p = skipXyz(bb, p, end);
            if (p < 0) return finalizeRoadCurvature(out);
        }

        // 6. roadEdgeStds (f32_list: u16 count + count * f32)
        if (p + 2 > end) return finalizeRoadCurvature(out);
        int stdCnt = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + stdCnt * 4 > end) return finalizeRoadCurvature(out);
        for (int i = 0; i < stdCnt && i < NUM_EDGES; i++) {
            float std = bb.getFloat(p + i * 4);
            if (!Float.isNaN(std) && std >= 0f) {
                out.edgeStd[i] = std;
            }
        }

        return finalizeRoadCurvature(out);
    }

    private static int parseXyz(ByteBuffer bb, int p, int end, float[] xOut, float[] yOut, float[] zOut) {
        if (p + 2 > end) return -1;
        int nx = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + nx * 2 + 2 > end) return -1;
        int xStart = p;
        p += nx * 2;
        int ny = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + ny * 2 > end) return -1;
        int yStart = p;
        p += ny * 2;
        int nz = 0;
        int zStart = -1;
        if (p + 2 <= end) {
            int candZ = bb.getShort(p) & 0xFFFF;
            p += 2;
            if (p + candZ * 2 <= end) {
                nz = candZ;
                zStart = p;
            }
        }
        int n = Math.min(Math.min(nx, ny), MAX_RAW_PTS);
        for (int i = 0; i < n; i++) {
            xOut[i] = (bb.getShort(xStart + i * 2) & 0xFFFF) * 0.01f;
            yOut[i] = bb.getShort(yStart + i * 2) * 0.001f;
            zOut[i] = (zStart >= 0 && i < nz) ? (bb.getShort(zStart + i * 2) * 0.001f) : 0f;
        }
        return n;
    }

    private static int skipXyz(ByteBuffer bb, int p, int end) {
        for (int ax = 0; ax < 3; ax++) {
            if (p + 2 > end) return -1;
            int cnt = bb.getShort(p) & 0xFFFF;
            p += 2 + cnt * 2;
            if (p > end) return -1;
        }
        return p;
    }

    public static boolean resampleOntoStations(float[] rawX, float[] rawY, int n, float minSpanX, float maxAbsY, float[] outY) {
        return resampleOntoStationsXyz(rawX, rawY, null, n, minSpanX, maxAbsY, outY, null);
    }

    public static boolean resampleOntoStationsXyz(float[] rawX, float[] rawY, float[] rawZ, int n,
                                                  float minSpanX, float maxAbsY, float[] outY, float[] outZ) {
        if (n < 4 || rawX == null || rawY == null || outY == null) return false;
        float maxX = rawX[n - 1];
        if (Float.isNaN(maxX) || maxX < minSpanX) return false;

        int cursor = 0;
        for (int si = 0; si < NUM_STATIONS; si++) {
            float sx = STATIONS_X[si];
            float yVal;
            float zVal = 0f;
            if (sx <= rawX[0]) {
                yVal = rawY[0];
                if (rawZ != null) zVal = rawZ[0];
            } else if (sx >= maxX) {
                int j = n - 1;
                while (j > 0 && (rawX[n - 1] - rawX[j]) < 1.5f) j--;
                float dx = rawX[n - 1] - rawX[j];
                float slope = (dx > 0.25f) ? clamp((rawY[n - 1] - rawY[j]) / dx, -0.35f, 0.35f) : 0f;
                yVal = rawY[n - 1] + slope * (sx - rawX[n - 1]);
                if (rawZ != null) {
                    float zSlope = (dx > 0.25f) ? clamp((rawZ[n - 1] - rawZ[j]) / dx, -0.25f, 0.25f) : 0f;
                    zVal = rawZ[n - 1] + zSlope * (sx - rawX[n - 1]);
                }
            } else {
                while (cursor + 1 < n - 1 && rawX[cursor + 1] < sx) cursor++;
                float x0 = rawX[cursor], x1 = rawX[cursor + 1];
                float dx = x1 - x0;
                float t = (dx > 1e-4f) ? clamp((sx - x0) / dx, 0f, 1f) : 0f;
                yVal = rawY[cursor] + (rawY[cursor + 1] - rawY[cursor]) * t;
                if (rawZ != null) zVal = rawZ[cursor] + (rawZ[cursor + 1] - rawZ[cursor]) * t;
            }
            if (Float.isNaN(yVal)) yVal = 0f;
            if (Float.isNaN(zVal)) zVal = 0f;
            outY[si] = clamp(yVal, -maxAbsY, maxAbsY);
            if (outZ != null) outZ[si] = clamp(zVal, -8f, 8f);
        }
        return true;
    }

    public static float evalY(float[] stationY, float s, float fallbackCurve) {
        if (stationY == null || stationY.length < NUM_STATIONS) {
            return 0.5f * fallbackCurve * s * s;
        }
        if (s <= 0f) {
            float span = STATIONS_X[2] - STATIONS_X[0];
            float slope0 = (span > 0.1f) ? clamp((stationY[2] - stationY[0]) / span, -0.18f, 0.18f) : 0f;
            return stationY[0] + slope0 * s;
        }
        int last = NUM_STATIONS - 1;
        float maxS = STATIONS_X[last];
        if (s >= maxS) {
            float span = maxS - STATIONS_X[last - 1];
            float slopeLast = (span > 0.1f) ? clamp((stationY[last] - stationY[last - 1]) / span, -0.35f, 0.35f) : 0f;
            return stationY[last] + slopeLast * (s - maxS);
        }
        for (int k = 0; k < last; k++) {
            float x0 = STATIONS_X[k], x1 = STATIONS_X[k + 1];
            if (s <= x1) {
                float t = (s - x0) / Math.max(0.01f, x1 - x0);
                return stationY[k] + (stationY[k + 1] - stationY[k]) * t;
            }
        }
        return stationY[last];
    }

    public static float evalSlope(float[] stationY, float s) {
        float yPrev = evalY(stationY, s - 1.5f, 0f);
        float yNext = evalY(stationY, s + 1.5f, 0f);
        return clamp((yNext - yPrev) / 3.0f, -0.65f, 0.65f);
    }

    private static boolean finalizeRoadCurvature(ParsedModel out) {
        for (int li = 0; li < NUM_LANES; li++) {
            out.tmpLaneW[li] = out.laneValid[li] ? out.laneProb[li] : 0f;
        }
        for (int ei = 0; ei < NUM_EDGES; ei++) {
            out.tmpEdgeW[ei] = out.edgeValid[ei] ? edgeConfidenceFromStd(out.edgeStd[ei]) : 0f;
        }
        out.curveC2 = estimateRoadCurvature(
                out.laneY, out.tmpLaneW, out.edgeY, out.tmpEdgeW, out.pathY, out.pathValid);
        return true;
    }

    /**
     * Estimates quadratic curvature kappa (in y = y0 + c1*x + 0.5*kappa*x^2, right-positive)
     * from a 12-station polyline using two forward lookahead triplets.
     */
    public static float polylineCurvature(float[] stationY) {
        if (stationY == null || stationY.length < NUM_STATIONS) return 0f;
        float s01a = (stationY[5] - stationY[2]) / (STATIONS_X[5] - STATIONS_X[2]);
        float s12a = (stationY[8] - stationY[5]) / (STATIONS_X[8] - STATIONS_X[5]);
        float kA = 2.0f * (s12a - s01a) / (STATIONS_X[8] - STATIONS_X[2]);

        float s01b = (stationY[6] - stationY[3]) / (STATIONS_X[6] - STATIONS_X[3]);
        float s12b = (stationY[9] - stationY[6]) / (STATIONS_X[9] - STATIONS_X[6]);
        float kB = 2.0f * (s12b - s01b) / (STATIONS_X[9] - STATIONS_X[3]);

        float k = 0.60f * kA + 0.40f * kB;
        if (Float.isNaN(k)) return 0f;
        return clamp(k, -0.015f, 0.015f);
    }

    /**
     * Estimates physical road curvature primarily from Comma modelV2 lane lines and road edges
     * (invariant to ego lane changes), falling back to predicted path only when lane/edge evidence is weak.
     */
    public static float estimateRoadCurvature(float[][] laneY, float[] laneProb,
                                              float[][] edgeY, float[] edgeConf,
                                              float[] pathY, boolean pathValid) {
        float sumK = 0f;
        float sumW = 0f;
        if (laneY != null && laneProb != null) {
            int ln = Math.min(NUM_LANES, Math.min(laneY.length, laneProb.length));
            for (int li = 0; li < ln; li++) {
                float p = laneProb[li];
                if (p < 0.25f || laneY[li] == null) continue;
                float baseW = (li == 1 || li == 2) ? 1.0f : 0.45f;
                float w = baseW * p * p;
                sumK += polylineCurvature(laneY[li]) * w;
                sumW += w;
            }
        }
        if (edgeY != null && edgeConf != null) {
            int en = Math.min(NUM_EDGES, Math.min(edgeY.length, edgeConf.length));
            for (int ei = 0; ei < en; ei++) {
                float c = edgeConf[ei];
                if (c < 0.20f || edgeY[ei] == null) continue;
                float w = 0.70f * c * c;
                sumK += polylineCurvature(edgeY[ei]) * w;
                sumW += w;
            }
        }
        if (sumW >= 0.15f) {
            return clamp(sumK / sumW, -0.015f, 0.015f);
        }
        if (pathValid && pathY != null) {
            float pk = polylineCurvature(pathY);
            float res = (sumW > 0.01f) ? (sumK + pk * (0.15f - sumW)) / 0.15f : pk;
            return clamp(res, -0.015f, 0.015f);
        }
        return 0f;
    }

    public static float edgeConfidenceFromStd(float std) {
        if (Float.isNaN(std) || std < 0f) return 0f;
        return clamp(1.0f - std, 0f, 1f);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
