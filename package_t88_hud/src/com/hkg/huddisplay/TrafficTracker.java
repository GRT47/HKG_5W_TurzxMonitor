package com.hkg.huddisplay;

/**
 * Multi-object radar tracker with asymmetric EMA smoothing, soft lane snapping,
 * deduplication, confirm/coast hysteresis, and sprite angle hysteresis.
 * Supports two display modes:
 * - TRAFFIC_CLEAN (0): adjacent lanes only (~5.4 m), strong lane centering, max 5 cars.
 * - TRAFFIC_WIDE (1): up to 2nd lanes (~9.1 m), wider range (90 m), softer centering, max 8 cars.
 */
public final class TrafficTracker {

    public static final int TRAFFIC_CLEAN = 0;
    public static final int TRAFFIC_WIDE = 1;

    private static final int MAX_SLOTS = 16;
    private static final int MAX_OBS = 12;

    public static final class Track {
        public boolean active = false;
        public boolean confirmed = false;
        public boolean hasMatch = false;
        public float d = 0f;
        public float y = 0f;
        public float targetD = 0f;
        public float targetY = 0f;
        public float vMps = Float.NaN;
        public float aMps2 = 0f;
        public float seenSec = 0f;
        public float missSec = 0f;
        public float alpha = 0f;
        public float visAlpha = 0f;
        public boolean brakeOn = false;
        public int lastNavIdx = -1;
        public int lastPitchIdx = -1;
    }

    private final float laneWidth;
    private final Track[] slots = new Track[MAX_SLOTS];
    private final Track[] visible = new Track[MAX_SLOTS];
    private int visibleCount = 0;
    private long lastTrafficMs = Long.MIN_VALUE;

    private final float[] obsD = new float[MAX_OBS];
    private final float[] obsY = new float[MAX_OBS];
    private final float[] obsA = new float[MAX_OBS];
    private final float[] obsV = new float[MAX_OBS];
    private final int[] obsCnt = new int[MAX_OBS];
    private final int[] obsVCnt = new int[MAX_OBS];
    private final boolean[] trackUsed = new boolean[MAX_SLOTS];
    private final boolean[] obsUsed = new boolean[MAX_OBS];

    public TrafficTracker(float laneWidth) {
        this.laneWidth = laneWidth;
        for (int i = 0; i < MAX_SLOTS; i++) {
            slots[i] = new Track();
        }
    }

    public void reset() {
        for (int i = 0; i < MAX_SLOTS; i++) {
            slots[i].active = false;
            slots[i].confirmed = false;
            slots[i].hasMatch = false;
            slots[i].alpha = 0f;
            slots[i].visAlpha = 0f;
            slots[i].seenSec = 0f;
            slots[i].missSec = 0f;
            slots[i].lastNavIdx = -1;
            slots[i].lastPitchIdx = -1;
        }
        visibleCount = 0;
        lastTrafficMs = Long.MIN_VALUE;
    }

    public static boolean isFilteredTarget(int egoKph, String gear, float vMps) {
        if (Float.isNaN(vMps)) return false;
        if (!"R".equals(gear) && vMps < -1.5f) return true;
        if (egoKph >= 45 && vMps < 2.5f) return true;
        if (egoKph >= 20 && vMps < 1.8f) return true;
        return false;
    }

    public static float applyLaneSnap(float rawY, int mode, float laneW) {
        float half = laneW * 0.5f;
        if (Math.abs(rawY) < half) return rawY;
        float c;
        if (mode == TRAFFIC_WIDE && Math.abs(rawY) >= laneW * 1.5f) {
            c = (rawY >= 0f ? 2f : -2f) * laneW;
        } else {
            c = (rawY >= 0f ? 1f : -1f) * laneW;
        }
        float laneSnapBand = (mode == TRAFFIC_WIDE) ? 0.90f : 1.15f;
        float laneSnapStrength = (mode == TRAFFIC_WIDE) ? 0.38f : 0.78f;
        float err = rawY - c;
        float absErr = Math.abs(err);
        if (absErr >= laneSnapBand) return rawY;
        float u = 1f - (absErr / laneSnapBand);
        float w = u * u * (3f - 2f * u);
        return rawY - err * (laneSnapStrength * w);
    }

    public static int hysteresisYawIndex(double relDeg, int prevIdx) {
        int raw = Math.max(0, Math.min(24, (int) Math.round(relDeg / 2.0) + 12));
        if (prevIdx >= 0 && prevIdx <= 24 && Math.abs(relDeg - (prevIdx - 12) * 2.0) < 1.65) {
            return prevIdx;
        }
        return raw;
    }

    public static int hysteresisPitchSet(float[] setPitches, float elevDeg, int prevSet) {
        if (setPitches == null || setPitches.length == 0) return 0;
        int best = 0;
        float bestDiff = Math.abs(setPitches[0] - elevDeg);
        for (int i = 1; i < setPitches.length; i++) {
            float diff = Math.abs(setPitches[i] - elevDeg);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        if (prevSet >= 0 && prevSet < setPitches.length && best != prevSet) {
            if (Math.abs(setPitches[prevSet] - elevDeg) - bestDiff < 0.7f) {
                return prevSet;
            }
        }
        return best;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        if (edge1 <= edge0) return x >= edge1 ? 1f : 0f;
        float t = Math.max(0f, Math.min(1f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    public void update(float dt, long nowMs, int egoKph, String gear,
                       boolean hasLead, float leadD, float leadY,
                       float[] rawTraffic, long trafficMs, boolean dataFresh, int trafficMode) {
        if (dt <= 0f) dt = 0.016f;
        int mode = (trafficMode == TRAFFIC_WIDE) ? TRAFFIC_WIDE : TRAFFIC_CLEAN;

        float minD = -12.0f;
        float maxD = (mode == TRAFFIC_WIDE) ? 90.0f : 65.0f;
        float maxAbsY = laneWidth * ((mode == TRAFFIC_WIDE) ? 2.60f : 1.55f);
        int maxCars = (mode == TRAFFIC_WIDE) ? 8 : 5;
        float confirmSec = (mode == TRAFFIC_WIDE) ? 0.15f : 0.22f;
        float coastSec = (mode == TRAFFIC_WIDE) ? 0.38f : 0.45f;
        float fadeInSec = (mode == TRAFFIC_WIDE) ? 0.22f : 0.28f;
        float fadeOutSec = (mode == TRAFFIC_WIDE) ? 0.26f : 0.32f;
        float dRate = (mode == TRAFFIC_WIDE) ? 8.5f : 6.5f;
        float yRate = (mode == TRAFFIC_WIDE) ? 4.2f : 2.6f;
        float yDeadband = (mode == TRAFFIC_WIDE) ? 0.12f : 0.22f;
        float farFadeStart = (mode == TRAFFIC_WIDE) ? 58.0f : 42.0f;
        float farFadeEnd = (mode == TRAFFIC_WIDE) ? 90.0f : 65.0f;

        boolean fresh = dataFresh && rawTraffic != null && (nowMs - trafficMs) < 1500L;
        boolean newPacket = fresh && (trafficMs != lastTrafficMs);
        float egoMps = egoKph / 3.6f;

        if (!fresh || (nowMs - trafficMs) > 650L) {
            for (int i = 0; i < MAX_SLOTS; i++) {
                Track t = slots[i];
                if (!t.active) continue;
                t.hasMatch = false;
                float vRel = Float.isNaN(t.vMps) ? 0f : Math.max(-20f, Math.min(20f, t.vMps - egoMps));
                t.targetD += vRel * dt;
            }
        } else if (newPacket) {
            lastTrafficMs = trafficMs;

            int obsCount = 0;
            for (int i = 0; i + 3 < rawTraffic.length; i += 4) {
                float d = rawTraffic[i];
                float y = rawTraffic[i + 1];
                float a = rawTraffic[i + 2];
                float v = rawTraffic[i + 3];
                if (Float.isNaN(d) || Float.isNaN(y)) continue;
                if (isFilteredTarget(egoKph, gear, v)) continue;
                if (d < minD || d > maxD || Math.abs(y) > maxAbsY) continue;
                if (d >= -2.5f && d < 3.5f && Math.abs(y) < 1.55f) continue;
                if (hasLead && Math.abs(d - leadD) < 4.5f && Math.abs(y - leadY) < 1.75f) continue;
                if (mode == TRAFFIC_CLEAN && hasLead && Math.abs(y) < 1.45f && Math.abs(d - leadD) < 10.0f) continue;

                int mergeIdx = -1;
                for (int k = 0; k < obsCount; k++) {
                    if (Math.abs(d - obsD[k]) < 4.5f && Math.abs(y - obsY[k]) < 1.7f) {
                        mergeIdx = k;
                        break;
                    }
                }
                if (mergeIdx >= 0) {
                    int cnt = obsCnt[mergeIdx];
                    obsD[mergeIdx] = (obsD[mergeIdx] * cnt + d) / (cnt + 1);
                    obsY[mergeIdx] = (obsY[mergeIdx] * cnt + y) / (cnt + 1);
                    if (!Float.isNaN(a)) {
                        obsA[mergeIdx] = Math.min(obsA[mergeIdx], a);
                    }
                    if (!Float.isNaN(v)) {
                        int vc = obsVCnt[mergeIdx];
                        obsV[mergeIdx] = (vc == 0) ? v : (obsV[mergeIdx] * vc + v) / (vc + 1);
                        obsVCnt[mergeIdx] = vc + 1;
                    }
                    obsCnt[mergeIdx] = cnt + 1;
                } else if (obsCount < MAX_OBS) {
                    obsD[obsCount] = d;
                    obsY[obsCount] = y;
                    obsA[obsCount] = Float.isNaN(a) ? 0f : a;
                    obsV[obsCount] = v;
                    obsCnt[obsCount] = 1;
                    obsVCnt[obsCount] = Float.isNaN(v) ? 0 : 1;
                    obsCount++;
                }
            }

            for (int i = 0; i < MAX_SLOTS; i++) {
                trackUsed[i] = false;
                if (slots[i].active) {
                    float vRel = Float.isNaN(slots[i].vMps) ? 0f : Math.max(-20f, Math.min(20f, slots[i].vMps - egoMps));
                    slots[i].targetD += vRel * dt;
                }
            }
            for (int k = 0; k < obsCount; k++) obsUsed[k] = false;

            // Greedy nearest-neighbor matching
            while (true) {
                int bestTi = -1;
                int bestOi = -1;
                float bestCost = Float.MAX_VALUE;
                for (int ti = 0; ti < MAX_SLOTS; ti++) {
                    Track t = slots[ti];
                    if (!t.active || trackUsed[ti]) continue;
                    for (int oi = 0; oi < obsCount; oi++) {
                        if (obsUsed[oi]) continue;
                        float dd = t.targetD - obsD[oi];
                        float dy = t.targetY - obsY[oi];
                        if (Math.abs(dd) > 7.5f || Math.abs(dy) > 2.2f) continue;
                        float nd = dd / 4.0f;
                        float ny = dy / 1.1f;
                        float cost = nd * nd + ny * ny;
                        if (cost < bestCost) {
                            bestCost = cost;
                            bestTi = ti;
                            bestOi = oi;
                        }
                    }
                }
                if (bestTi < 0) break;

                trackUsed[bestTi] = true;
                obsUsed[bestOi] = true;
                Track t = slots[bestTi];
                t.targetD = obsD[bestOi];
                t.targetY = obsY[bestOi];
                float ov = obsV[bestOi];
                if (!Float.isNaN(ov)) {
                    t.vMps = Float.isNaN(t.vMps) ? ov : (t.vMps * 0.65f + ov * 0.35f);
                }
                t.aMps2 = t.aMps2 * 0.75f + obsA[bestOi] * 0.25f;
                if (t.aMps2 < -1.6f) t.brakeOn = true;
                else if (t.aMps2 > -0.9f) t.brakeOn = false;
                t.missSec = 0f;
                t.hasMatch = true;
            }

            for (int ti = 0; ti < MAX_SLOTS; ti++) {
                if (slots[ti].active && !trackUsed[ti]) {
                    slots[ti].hasMatch = false;
                }
            }

            for (int oi = 0; oi < obsCount; oi++) {
                if (obsUsed[oi]) continue;
                int slotIdx = findFreeOrEvictSlot();
                Track t = slots[slotIdx];
                t.active = true;
                t.confirmed = false;
                t.hasMatch = true;
                t.targetD = obsD[oi];
                t.d = obsD[oi];
                t.targetY = obsY[oi];
                t.y = applyLaneSnap(obsY[oi], mode, laneWidth);
                t.vMps = obsV[oi];
                t.aMps2 = obsA[oi];
                t.brakeOn = t.aMps2 < -1.6f;
                t.seenSec = 0f;
                t.missSec = 0f;
                t.alpha = 0f;
                t.visAlpha = 0f;
                t.lastNavIdx = -1;
                t.lastPitchIdx = -1;
            }
        } else {
            // Intermediate frame between radar packets: dead-reckon gently along relative speed
            for (int i = 0; i < MAX_SLOTS; i++) {
                Track t = slots[i];
                if (!t.active) continue;
                float vRel = Float.isNaN(t.vMps) ? 0f : Math.max(-20f, Math.min(20f, t.vMps - egoMps));
                t.targetD += vRel * dt;
            }
        }

        // Smooth positions and advance lifecycle
        float kD = 1f - (float) Math.exp(-dt * dRate);
        float kY = 1f - (float) Math.exp(-dt * yRate);
        for (int i = 0; i < MAX_SLOTS; i++) {
            Track t = slots[i];
            if (!t.active) continue;

            t.d += (t.targetD - t.d) * kD;
            float wantY = applyLaneSnap(t.targetY, mode, laneWidth);
            float dy = wantY - t.y;
            if (Math.abs(dy) > yDeadband) {
                float eff = Math.signum(dy) * (Math.abs(dy) - yDeadband * 0.5f);
                t.y += eff * kY;
            }

            boolean outOfBounds = t.d < (minD - 2.0f) || t.d > (maxD + 3.0f) || Math.abs(t.y) > (maxAbsY + 0.5f);
            if (outOfBounds) {
                t.hasMatch = false;
                t.alpha = Math.max(0f, t.alpha - dt / fadeOutSec);
                if (t.alpha <= 0.005f) {
                    t.active = false;
                    continue;
                }
            } else if (t.hasMatch) {
                t.seenSec += dt;
                if (!t.confirmed && t.seenSec >= confirmSec) {
                    t.confirmed = true;
                }
                if (t.confirmed) {
                    t.alpha = Math.min(1f, t.alpha + dt / fadeInSec);
                }
            } else {
                t.missSec += dt;
                if (!t.confirmed) {
                    if (t.missSec > 0.18f) {
                        t.active = false;
                        continue;
                    }
                } else if (t.missSec > coastSec) {
                    t.alpha = Math.max(0f, t.alpha - dt / fadeOutSec);
                    if (t.alpha <= 0.005f) {
                        t.active = false;
                        continue;
                    }
                }
            }

            float distFade = 1f - smoothstep(farFadeStart, farFadeEnd, Math.max(0f, t.d)) * 0.72f;
            t.visAlpha = t.alpha * distFade;
        }

        // Collect visible confirmed tracks sorted nearest-first, capped at maxCars
        int nVis = 0;
        for (int i = 0; i < MAX_SLOTS; i++) {
            Track t = slots[i];
            if (!t.active || !t.confirmed || t.visAlpha <= 0.01f) continue;
            if (t.d < minD || t.d > maxD || Math.abs(t.y) > maxAbsY + 0.5f) continue;
            visible[nVis++] = t;
        }
        for (int i = 1; i < nVis; i++) {
            Track cur = visible[i];
            float curAbsD = Math.abs(cur.d);
            int j = i - 1;
            while (j >= 0 && Math.abs(visible[j].d) > curAbsD) {
                visible[j + 1] = visible[j];
                j--;
            }
            visible[j + 1] = cur;
        }
        visibleCount = Math.min(nVis, maxCars);
    }

    private int findFreeOrEvictSlot() {
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (!slots[i].active) return i;
        }
        int best = 0;
        float lowestScore = Float.MAX_VALUE;
        for (int i = 0; i < MAX_SLOTS; i++) {
            Track t = slots[i];
            float score = (t.confirmed ? 100f : 0f) + t.alpha * 10f - t.missSec;
            if (score < lowestScore) {
                lowestScore = score;
                best = i;
            }
        }
        return best;
    }

    public int getVisibleTracks(Track[] out) {
        int n = Math.min(visibleCount, out.length);
        for (int i = 0; i < n; i++) {
            out[i] = visible[i];
        }
        return n;
    }
}
