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
        public final float[] pathY = new float[NUM_STATIONS];
        public boolean pathValid = false;
        public float curveC2 = 0f;
        public float laneConfPct = 0f;

        public final float[][] laneY = new float[NUM_LANES][NUM_STATIONS];
        public final boolean[] laneValid = new boolean[NUM_LANES];
        public final float[] laneProb = new float[NUM_LANES];

        public final float[][] edgeY = new float[NUM_EDGES][NUM_STATIONS];
        public final boolean[] edgeValid = new boolean[NUM_EDGES];
        public final float[] edgeStd = new float[]{1.5f, 1.5f};

        private final float[] tmpX = new float[MAX_RAW_PTS];
        private final float[] tmpY = new float[MAX_RAW_PTS];

        public void clear() {
            pathValid = false;
            curveC2 = 0f;
            laneConfPct = 0f;
            for (int i = 0; i < NUM_LANES; i++) {
                laneValid[i] = false;
                laneProb[i] = 0f;
            }
            for (int i = 0; i < NUM_EDGES; i++) {
                edgeValid[i] = false;
                edgeStd[i] = 1.5f;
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

        // 1. position (XYZ_SCHEMA: x u16_cm_list, y i16_mm_list, z i16_mm_list)
        int posN = parseXyAndSkipZ(buf, bb, p, end, out.tmpX, out.tmpY);
        if (posN < 0) return false;
        p = skipXyz(bb, p, end);
        if (p < 0) return false;

        if (posN >= 6) {
            int k1 = Math.max(1, posN / 3);
            int k2 = Math.max(k1 + 1, (posN * 2) / 3);
            float x1 = out.tmpX[k1], x2 = out.tmpX[k2];
            float y0 = out.tmpY[0], dy1 = out.tmpY[k1] - y0, dy2 = out.tmpY[k2] - y0;
            if (x1 > 2f && x2 > x1 + 2f) {
                float c2 = ((dy2 / x2) - (dy1 / x1)) / (x2 - x1);
                if (!Float.isNaN(c2) && Math.abs(c2) < 0.05f) out.curveC2 = c2;
            }
        }
        out.pathValid = resampleOntoStations(out.tmpX, out.tmpY, posN, 8f, 12f, out.pathY);

        // 2. velocity.x (i16_cm_list)
        if (p + 2 > end) return true;
        int velCnt = bb.getShort(p) & 0xFFFF;
        p += 2 + velCnt * 2;
        if (p > end) return true;

        // 3. laneLines (struct_list XYZ_SCHEMA -> u8 count!)
        if (p + 1 > end) return true;
        int lineCnt = buf[p++] & 0xFF;
        for (int li = 0; li < lineCnt && p <= end; li++) {
            if (li < NUM_LANES) {
                int ln = parseXyAndSkipZ(buf, bb, p, end, out.tmpX, out.tmpY);
                if (ln >= 0) {
                    out.laneValid[li] = resampleOntoStations(out.tmpX, out.tmpY, ln, 8f, 24f, out.laneY[li]);
                }
            }
            p = skipXyz(bb, p, end);
            if (p < 0) return true;
        }

        // 4. laneLineProbs (f32_list: u16 count + count * f32)
        if (p + 2 > end) return true;
        int probCnt = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + probCnt * 4 > end) return true;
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
        if (p + 1 > end) return true;
        int edgeCnt = buf[p++] & 0xFF;
        for (int ei = 0; ei < edgeCnt && p <= end; ei++) {
            if (ei < NUM_EDGES) {
                int en = parseXyAndSkipZ(buf, bb, p, end, out.tmpX, out.tmpY);
                if (en >= 0) {
                    out.edgeValid[ei] = resampleOntoStations(out.tmpX, out.tmpY, en, 8f, 28f, out.edgeY[ei]);
                }
            }
            p = skipXyz(bb, p, end);
            if (p < 0) return true;
        }

        // 6. roadEdgeStds (f32_list: u16 count + count * f32)
        if (p + 2 > end) return true;
        int stdCnt = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + stdCnt * 4 > end) return true;
        for (int i = 0; i < stdCnt && i < NUM_EDGES; i++) {
            float std = bb.getFloat(p + i * 4);
            if (!Float.isNaN(std) && std >= 0f) {
                out.edgeStd[i] = std;
            }
        }

        return true;
    }

    private static int parseXyAndSkipZ(byte[] buf, ByteBuffer bb, int p, int end, float[] xOut, float[] yOut) {
        if (p + 2 > end) return -1;
        int nx = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (nx > MAX_RAW_PTS && p + nx * 2 > end) return -1;
        if (p + nx * 2 + 2 > end) return -1;
        int xStart = p;
        p += nx * 2;
        int ny = bb.getShort(p) & 0xFFFF;
        p += 2;
        if (p + ny * 2 > end) return -1;
        int yStart = p;
        int n = Math.min(Math.min(nx, ny), MAX_RAW_PTS);
        for (int i = 0; i < n; i++) {
            xOut[i] = (bb.getShort(xStart + i * 2) & 0xFFFF) * 0.01f;
            yOut[i] = bb.getShort(yStart + i * 2) * 0.001f;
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
        if (n < 4 || rawX == null || rawY == null || outY == null) return false;
        float maxX = rawX[n - 1];
        if (Float.isNaN(maxX) || maxX < minSpanX) return false;

        int cursor = 0;
        for (int si = 0; si < NUM_STATIONS; si++) {
            float sx = STATIONS_X[si];
            float yVal;
            if (sx <= rawX[0]) {
                yVal = rawY[0];
            } else if (sx >= maxX) {
                int j = n - 1;
                while (j > 0 && (rawX[n - 1] - rawX[j]) < 1.5f) j--;
                float dx = rawX[n - 1] - rawX[j];
                float slope = (dx > 0.25f) ? clamp((rawY[n - 1] - rawY[j]) / dx, -0.35f, 0.35f) : 0f;
                yVal = rawY[n - 1] + slope * (sx - rawX[n - 1]);
            } else {
                while (cursor + 1 < n - 1 && rawX[cursor + 1] < sx) cursor++;
                float x0 = rawX[cursor], x1 = rawX[cursor + 1];
                float dx = x1 - x0;
                float t = (dx > 1e-4f) ? clamp((sx - x0) / dx, 0f, 1f) : 0f;
                yVal = rawY[cursor] + (rawY[cursor + 1] - rawY[cursor]) * t;
            }
            if (Float.isNaN(yVal)) yVal = 0f;
            outY[si] = clamp(yVal, -maxAbsY, maxAbsY);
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

    public static float edgeConfidenceFromStd(float std) {
        if (Float.isNaN(std) || std < 0f) return 0f;
        return clamp(1.0f - std, 0f, 1f);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
