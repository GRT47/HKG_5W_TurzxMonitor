package com.hkg.huddisplay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

/**
 * Vsync-driven coordinator + change-throttled dashboard renderer for the 1920x720 Battery/Media/Climate cards.
 * Runs 3D pipeline on exact 2-vsync cadence (29.5 FPS / 33.9 ms) with separated GL->HWUI passes to eliminate judder.
 */
public final class HudView extends View implements Choreographer.FrameCallback {

    private final HudRenderer renderer;
    private final GestureDetector gestureDetector;
    private final Car3dState car3dState = new Car3dState();
    private Runnable onOpenSettings;

    public interface ManualStateProvider {
        HudState buildSnapshot(double tSec);
    }

    private TelemetryClient telemetryClient;
    private ManualStateProvider manualProvider;
    private boolean manualMode = false;
    private HudVizBgView vizBgView;
    private CarrotVisionView carrotVisionView;
    private Car3dView car3dView;
    private HudOverlayView overlayView;
    private CarrotVisionClient carrotVisionClient;
    private static final long VISION_FADE_NS = 450_000_000L;
    private long visionFadeNs;
    private long lastVisionFrameNs;
    private boolean prevVisionVisible;

    private boolean demoMode = false;
    private boolean demoParked = false;
    private int themeMode = HudState.THEME_AUTO;
    private int powertrainMode = HudState.PT_AUTO;
    private boolean standbyOnScreenOff = true;
    private boolean showStatusPill = true;
    private boolean car3dEnabled = true;
    private int carColorId = 0;
    private int trafficMode = HudState.TRAFFIC_CLEAN;
    private int hudStyle = HudState.STYLE_CLASSIC;
    private int eqStyle = HudState.EQ_BARS;
    private boolean virtualIntersectionEnabled = true;

    private HudState latestSnap = new HudState();
    private final long startMs = SystemClock.uptimeMillis();
    private long lastDashDrawMs = 0L;
    private int lastDashHash = 0;
    private boolean vsyncSkipOdd = false;

    private volatile boolean pendingVizBgDraw = false;
    private volatile HudState pendingOverlaySnap;
    private volatile boolean pendingOverlayActive3d = false;
    private volatile boolean pendingOverlayParked = false;

    private final Runnable on3dFrameReady = new Runnable() {
        @Override
        public void run() {
            HudState snap = pendingOverlaySnap;
            if (!attached || snap == null) return;
            if (pendingVizBgDraw && vizBgView != null) {
                pendingVizBgDraw = false;
                vizBgView.updateFrame(snap, pendingOverlayActive3d);
            }
            if (overlayView != null) {
                overlayView.updateFrame(snap, demoMode, showStatusPill, pendingOverlayActive3d, pendingOverlayParked);
            }
        }
    };

    private boolean prevInit = false;
    private boolean prevActive = false;
    private boolean prevParked = false;
    private boolean prevLight = false;
    private boolean prevIce = false;
    private boolean prevActive3d = false;
    private volatile boolean attached = false;

    public HudView(Context context) {
        super(context);
        this.renderer = new HudRenderer(context.getAssets());
        this.gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (onOpenSettings == null || getWidth() <= 0 || getHeight() <= 0) return false;
                if (renderer.isLastStandby()) {
                    onOpenSettings.run();
                    return true;
                }
                float nx = e.getX() / getWidth();
                float ny = e.getY() / getHeight();
                if (nx >= 1392f / 1920f && nx <= 1904f / 1920f
                        && ny >= 16f / 720f && ny <= 592f / 720f) {
                    onOpenSettings.run();
                    return true;
                }
                return false;
            }
        });
    }

    public HudRenderer getRenderer() {
        return renderer;
    }

    public void setVizBgView(HudVizBgView view) {
        this.vizBgView = view;
    }

    public void setCarrotVisionView(CarrotVisionView view) {
        this.carrotVisionView = view;
    }

    public void setCarrotVisionClient(CarrotVisionClient client) {
        this.carrotVisionClient = client;
        if (overlayView != null) {
            overlayView.setCarrotVisionClient(client);
        }
    }

    public void setCar3dView(Car3dView view) {
        this.car3dView = view;
        if (view != null) {
            view.setOnFrameRendered(on3dFrameReady);
        }
    }

    public void setOverlayView(HudOverlayView view) {
        this.overlayView = view;
    }

    public void setTelemetryClient(TelemetryClient client) {
        this.telemetryClient = client;
        if (overlayView != null) {
            overlayView.setTelemetryClient(client);
        }
    }

    public void setManualStateProvider(ManualStateProvider provider) {
        this.manualProvider = provider;
    }

    public void setManualMode(boolean enabled) {
        this.manualMode = enabled;
        this.prevInit = false;
        this.lastDashDrawMs = 0L;
        this.lastDashHash = 0;
        invalidate();
    }

    public void forceDashboardRefresh() {
        this.lastDashDrawMs = 0L;
        this.lastDashHash = 0;
        invalidate();
    }

    public void setOnOpenSettings(Runnable listener) {
        this.onOpenSettings = listener;
    }

    public void setHudStyle(int style) {
        int clamped = HudState.clampHudStyle(style);
        this.hudStyle = clamped;
        this.renderer.setHudStyle(clamped);
        this.prevInit = false;
        forceDashboardRefresh();
    }

    public void setEqStyle(int style) {
        int clamped = HudState.clampEqStyle(style);
        this.eqStyle = clamped;
        this.renderer.setEqStyle(clamped);
        forceDashboardRefresh();
    }

    public void setVirtualIntersectionEnabled(boolean enabled) {
        this.virtualIntersectionEnabled = enabled;
        this.renderer.setVirtualIntersectionEnabled(enabled);
        this.prevInit = false;
        forceDashboardRefresh();
    }

    public void configure(boolean demo, boolean demoParked, int themeMode, int powertrainMode,
                          boolean standbyOnScreenOff, boolean showStatusPill,
                          boolean car3dEnabled, int carColorId) {
        configure(demo, demoParked, themeMode, powertrainMode, standbyOnScreenOff,
                showStatusPill, car3dEnabled, carColorId, HudState.TRAFFIC_CLEAN);
    }

    public void configure(boolean demo, boolean demoParked, int themeMode, int powertrainMode,
                          boolean standbyOnScreenOff, boolean showStatusPill,
                          boolean car3dEnabled, int carColorId, int trafficMode) {
        this.demoMode = demo;
        this.demoParked = demoParked;
        this.themeMode = themeMode;
        this.powertrainMode = powertrainMode;
        this.standbyOnScreenOff = standbyOnScreenOff;
        this.showStatusPill = showStatusPill;
        this.car3dEnabled = car3dEnabled;
        this.carColorId = carColorId;
        this.trafficMode = (trafficMode == HudState.TRAFFIC_WIDE) ? HudState.TRAFFIC_WIDE : HudState.TRAFFIC_CLEAN;
        this.renderer.setTrafficMode(this.trafficMode);
        this.prevInit = false;
        this.vsyncSkipOdd = false;
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        attached = false;
        Choreographer.getInstance().removeFrameCallback(this);
        super.onDetachedFromWindow();
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!attached) return;
        Choreographer.getInstance().postFrameCallback(this);

        boolean use3dReady = car3dEnabled && car3dView != null && car3dView.isSurfaceReady();
        if (use3dReady) {
            vsyncSkipOdd = !vsyncSkipOdd;
            if (vsyncSkipOdd) return;
        }
        stepFrame(frameTimeNanos);
    }

    private float advanceVisionFade(long frameNs, boolean showVideo, boolean allowFadeOut) {
        // Reverse in place on a quick stop/start. Smoothstep keeps both endpoints gentle.
        long dt = lastVisionFrameNs == 0L ? 0L : Math.max(0L, frameNs - lastVisionFrameNs);
        lastVisionFrameNs = frameNs;
        if (showVideo) {
            visionFadeNs = Math.min(VISION_FADE_NS, visionFadeNs + dt);
        } else {
            visionFadeNs = allowFadeOut ? Math.max(0L, visionFadeNs - dt) : 0L;
        }
        float t = (float) visionFadeNs / VISION_FADE_NS;
        return t * t * (3f - 2f * t);
    }

    private void stepFrame(long frameTimeNanos) {
        long nowMs = SystemClock.uptimeMillis();
        HudState snap;
        if (manualMode && manualProvider != null) {
            snap = manualProvider.buildSnapshot((nowMs - startMs) / 1000.0);
            if (snap.albumArt == null) {
                Bitmap demoArt = renderer.getDemoAlbumArt();
                if (demoArt != null) {
                    snap.hasAlbumArt = true;
                    snap.albumArt = demoArt;
                }
            }
        } else if (demoMode) {
            boolean ice = powertrainMode == HudState.PT_ICE;
            snap = HudState.buildDemoSnapshot((nowMs - startMs) / 1000.0, ice, demoParked);
            Bitmap demoArt = renderer.getDemoAlbumArt();
            if (demoArt != null) {
                snap.hasAlbumArt = true;
                snap.albumArt = demoArt;
            }
        } else if (telemetryClient != null) {
            snap = telemetryClient.snapshot();
        } else {
            snap = new HudState();
        }
        latestSnap = snap;

        // Keep the session warm at a stop, but never fade through a lost or disabled stream.
        long wallMs = System.currentTimeMillis();
        boolean visionMode = carrotVisionClient != null && !demoMode && !manualMode;
        boolean wantVision = visionMode && !renderer.isForceParkView() && snap.isDrivingForVision(wallMs);
        boolean streamLive = visionMode && (wantVision || visionFadeNs > 0L) && carrotVisionClient.isLive();
        float visionAlpha = advanceVisionFade(frameTimeNanos, wantVision && streamLive,
                streamLive && snap.canFadeOutVision(wallMs));
        boolean use3d = car3dEnabled && car3dView != null && visionAlpha < 1f;
        if (wantVision && !streamLive) {
            CarrotVisionClient.Status cvSt = carrotVisionClient.getStatus();
            renderer.setCarrotVisionBanner(cvSt.enabled ? cvSt.badgeText() : "");
        } else {
            renderer.setCarrotVisionBanner("");
        }
        boolean active = renderer.stepSimulation(
                frameTimeNanos,
                snap,
                themeMode,
                powertrainMode,
                standbyOnScreenOff && !demoMode && !manualMode,
                use3d,
                carColorId,
                demoMode,
                car3dState
        );
        if (carrotVisionClient != null) {
            carrotVisionClient.setStandby(!active);
        }
        if (!active) {
            visionFadeNs = 0L;
            visionAlpha = 0f;
        }
        boolean visionVisible = visionAlpha > 0f;
        renderer.setCarrotVisionActive(visionVisible);

        boolean light = renderer.isLightThemeActive();
        boolean ice = renderer.isIceModeActive();
        boolean parked = car3dState.parked;
        boolean active3d = use3d && active;

        boolean immediateMode = !prevInit || active != prevActive || light != prevLight || ice != prevIce || visionVisible != prevVisionVisible;
        boolean modeChanged = immediateMode || parked != prevParked || active3d != prevActive3d;

        // 1. Slow dashboard cards: 60fps during track transition; 30fps during EQ animation; 50ms when animated borderless style, else >= 400ms
        int dh = renderer.computeDashboardHash(snap);
        boolean trackAnim = renderer.isTrackTransitioning();
        boolean eqAnim = renderer.isEqualizerAnimating(snap);
        long dashIntervalMs = trackAnim ? 0L : (eqAnim ? 33L : (renderer.hasAnimatedDashboard() ? 50L : 400L));
        boolean dashDue = (trackAnim || eqAnim || renderer.hasAnimatedDashboard())
                ? (active && (nowMs - lastDashDrawMs >= dashIntervalMs))
                : (active && dh != lastDashHash && (nowMs - lastDashDrawMs >= dashIntervalMs));
        if (immediateMode || dashDue) {
            lastDashHash = dh;
            lastDashDrawMs = nowMs;
            invalidate();
        }

        // 2. The car and road underneath stay opaque until the camera fully covers them.
        boolean showScene = active && visionAlpha < 1f;
        if (carrotVisionView != null) {
            int wantCv = visionVisible ? View.VISIBLE : View.INVISIBLE;
            if (carrotVisionView.getAlpha() != visionAlpha) carrotVisionView.setAlpha(visionAlpha);
            if (carrotVisionView.getVisibility() != wantCv) carrotVisionView.setVisibility(wantCv);
        }
        if (vizBgView != null) {
            int wantViz = showScene ? View.VISIBLE : View.INVISIBLE;
            if (vizBgView.getVisibility() != wantViz) vizBgView.setVisibility(wantViz);
        }
        if (overlayView != null) {
            int wantOv = active ? View.VISIBLE : View.INVISIBLE;
            if (overlayView.getVisibility() != wantOv) overlayView.setVisibility(wantOv);
        }
        if (car3dView != null) {
            int wantCar = active3d ? View.VISIBLE : View.INVISIBLE;
            if (car3dView.getVisibility() != wantCar) car3dView.setVisibility(wantCar);
            car3dView.setRenderPaused(!active3d);
        }

        // 3. Synchronized GL -> HWUI handoff when 3D surface is active; direct draw otherwise
        boolean parkTrans = renderer.isParkTransitioning();
        if (active3d && car3dView.isSurfaceReady() && !visionVisible && !prevVisionVisible) {
            pendingOverlaySnap = snap;
            pendingOverlayActive3d = true;
            pendingOverlayParked = parked;
            if (!parked || modeChanged || parkTrans) {
                pendingVizBgDraw = true;
            }
            car3dView.pushState(car3dState);
        } else {
            // During a blend, submit video and AR on the same tick. Discard delayed GL callbacks.
            pendingOverlaySnap = null;
            pendingVizBgDraw = false;
            if (car3dView != null) car3dView.pushState(car3dState);
            if (vizBgView != null && showScene && (!active3d || !parked || modeChanged || parkTrans)) {
                vizBgView.updateFrame(snap, active3d);
            }
            if (overlayView != null && active) {
                overlayView.updateFrame(snap, demoMode, showStatusPill, active3d && !visionVisible, parked, visionAlpha);
            }
        }

        prevInit = true;
        prevActive = active;
        prevParked = parked;
        prevLight = light;
        prevIce = ice;
        prevActive3d = active3d;
        prevVisionVisible = visionVisible;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        gestureDetector.onTouchEvent(event);
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        renderer.renderDashboardOnly(canvas, getWidth(), getHeight(), latestSnap);
    }
}
