package com.hkg.huddisplay;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Outline;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.File;
import java.util.Locale;

/**
 * Fullscreen 1920x720 activity for t88 secondary HUD display.
 */
public final class MainActivity extends Activity {

    public static final String PREFS_NAME = "hkg_hud_prefs";
    public static final String KEY_DEMO = "demo_mode";
    public static final String KEY_DEMO_PARK = "demo_park";
    public static final String KEY_HUB_IP = "hub_ip";
    public static final String KEY_COMMA_IP = "comma_ip";
    public static final String KEY_COMMA_DIRECT = "comma_direct";
    public static final String KEY_THEME = "theme_mode";
    public static final String KEY_HUD_STYLE = "hud_style";
    public static final String KEY_EQ_STYLE = "media_eq_style";
    public static final String KEY_PT = "pt_mode";
    public static final String KEY_AUTO_START = "auto_start";
    public static final String KEY_STANDBY = "standby_screen_off";
    public static final String KEY_STATUS_PILL = "show_status_pill";
    public static final String KEY_CAR3D = "car3d_enabled";
    public static final String KEY_CAR3D_COLOR = "car3d_color";
    public static final String KEY_TRAFFIC_MODE = "traffic_mode";
    public static final String KEY_CARROT_VISION = "carrot_vision_enabled";
    public static final String KEY_CARROT_VISION_TAKEOVER = "carrot_vision_takeover";
    public static final String KEY_CARROT_VISION_AR = "carrot_vision_ar_enabled";
    public static final String KEY_REALITY_VIEW = "reality_view_enabled";
    public static final String KEY_RV_DEMO_SCENARIO = "rv_demo_scenario";
    public static final String KEY_AUTO_UPDATE = "auto_update";
    public static final String KEY_UPDATE_REPO = "update_repo";
    public static final String KEY_UPDATE_BRANCH = "update_branch";
    public static final String KEY_DISMISSED_UPDATE_VER = "dismissed_update_ver";

    private static final long AUTO_UPDATE_INITIAL_DELAY_MS = 8000L;
    private static final long AUTO_UPDATE_INTERVAL_MS = 3L * 3600L * 1000L;

    private FrameLayout rootLayout;
    private FrameLayout.LayoutParams vizBgLp;
    private FrameLayout.LayoutParams visionLp;
    private FrameLayout.LayoutParams carLp;
    private FrameLayout.LayoutParams overlayLp;
    private HudView hudView;
    private HudVizBgView vizBgView;
    private CarrotVisionView carrotVisionView;
    private Car3dView car3dView;
    private HudOverlayView overlayView;
    private TelemetryClient telemetryClient;
    private RealityViewClient realityViewClient;
    private CarrotVisionClient carrotVisionClient;
    private HudDebugWebServer debugWebServer;
    private AppUpdater appUpdater;
    private SharedPreferences prefs;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean manualModeActive = false;
    private volatile boolean pendingPermissionInstall = false;
    private Dialog activeSettingsDialog;
    private boolean isResumedNow = false;
    private long lastResumeUptimeMs = 0L;
    private long lastPauseUptimeMs = 0L;
    private long lastSwitchToLauncherMs = 0L;
    private final Runnable commaIpSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            if (carrotVisionClient != null && telemetryClient != null) {
                carrotVisionClient.setCommaIp(telemetryClient.getActiveCommaIp());
            }
            uiHandler.postDelayed(this, 1000L);
        }
    };
    private final Runnable autoUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) return;
            if (prefs != null && prefs.getBoolean(KEY_AUTO_UPDATE, true) && appUpdater != null) {
                appUpdater.checkForUpdateAsync(null, (ok, avail, msg) -> uiHandler.post(() -> {
                    if (hudView != null) {
                        hudView.getRenderer().setAvailableUpdateVersion(avail != null ? avail.versionName : "");
                    }
                    if (ok && avail != null && !isFinishing() && !isDrivingNow()) {
                        String dismissed = prefs.getString(KEY_DISMISSED_UPDATE_VER, "");
                        if (!avail.versionName.equals(dismissed)) {
                            showUpdateAvailableDialog(avail);
                        }
                    }
                }));
            }
            uiHandler.postDelayed(this, AUTO_UPDATE_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        );

        try {
            prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        } catch (IllegalStateException e) {
            prefs = createDeviceProtectedStorageContext().getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        }
        applyLaunchIntent(getIntent());

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        this.rootLayout = root;

        hudView = new HudView(this);
        hudView.setBackgroundColor(Color.BLACK);
        vizBgView = new HudVizBgView(this, hudView.getRenderer());
        carrotVisionView = new CarrotVisionView(this);
        carrotVisionView.setVisibility(View.INVISIBLE);
        car3dView = new Car3dView(this);
        overlayView = new HudOverlayView(this, hudView.getRenderer());
        overlayView.setCar3dView(car3dView);

        hudView.setVizBgView(vizBgView);
        hudView.setCarrotVisionView(carrotVisionView);
        hudView.setCar3dView(car3dView);
        hudView.setOverlayView(overlayView);

        Runnable openSettings = new Runnable() {
            @Override
            public void run() {
                showSettingsDialog();
            }
        };
        hudView.setOnOpenSettings(openSettings);

        root.addView(hudView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        ViewOutlineProvider vizOutline = new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float sc = Math.max(0.25f, view.getHeight() / HudRenderer.VIZ_H);
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), 28f * sc);
            }
        };

        vizBgLp = new FrameLayout.LayoutParams(864, 576, Gravity.TOP | Gravity.START);
        vizBgLp.leftMargin = 16;
        vizBgLp.topMargin = 16;
        vizBgView.setOutlineProvider(vizOutline);
        vizBgView.setClipToOutline(true);
        root.addView(vizBgView, vizBgLp);

        carLp = new FrameLayout.LayoutParams(864, 576, Gravity.TOP | Gravity.START);
        carLp.leftMargin = 16;
        carLp.topMargin = 16;
        car3dView.setOutlineProvider(vizOutline);
        car3dView.setClipToOutline(true);
        root.addView(car3dView, carLp);

        // Blend video over the complete road + car scene, below the independent HUD overlays.
        visionLp = new FrameLayout.LayoutParams(864, 576, Gravity.TOP | Gravity.START);
        visionLp.leftMargin = 16;
        visionLp.topMargin = 16;
        carrotVisionView.setOutlineProvider(vizOutline);
        carrotVisionView.setClipToOutline(true);
        root.addView(carrotVisionView, visionLp);

        overlayLp = new FrameLayout.LayoutParams(864, 576, Gravity.TOP | Gravity.START);
        overlayLp.leftMargin = 16;
        overlayLp.topMargin = 16;
        root.addView(overlayView, overlayLp);

        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateVizBounds());

        setContentView(root);

        telemetryClient = new TelemetryClient(this);
        realityViewClient = new RealityViewClient();
        hudView.setRealityViewClient(realityViewClient);
        carrotVisionClient = new CarrotVisionClient(this, prefs, carrotVisionView, status -> {
            uiHandler.post(() -> {
                if (hudView != null && !isFinishing()) {
                    hudView.forceDashboardRefresh();
                }
            });
        });
        hudView.setCarrotVisionClient(carrotVisionClient);
        appUpdater = new AppUpdater(this);
        AppUpdater.setInstallStatusListener((status, message) -> uiHandler.post(() -> {
            if (isFinishing()) return;
            if (status != PackageInstaller.STATUS_PENDING_USER_ACTION && message != null && !message.isEmpty()) {
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            }
        }));
        hudView.setTelemetryClient(telemetryClient);
        debugWebServer = new HudDebugWebServer(getAssets(), new HudDebugWebServer.Listener() {
            @Override
            public void onApplyAppConfig(final String mode, final Integer theme, final Integer hudStyle,
                                         final Integer eqStyle, final Integer pt, final Boolean car3d, final Integer carColor,
                                         final Boolean statusPill, final Integer trafficMode,
                                         final Boolean carrotVision, final Boolean carrotVisionTakeover, final Boolean carrotVisionAr) {
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        SharedPreferences.Editor ed = prefs.edit();
                        boolean changed = false;
                        if ("live".equals(mode)) {
                            manualModeActive = false;
                            ed.putBoolean(KEY_DEMO, false);
                            changed = true;
                        } else if ("manual".equals(mode)) {
                            manualModeActive = true;
                        } else if ("demo_drive".equals(mode)) {
                            manualModeActive = false;
                            ed.putBoolean(KEY_DEMO, true);
                            ed.putBoolean(KEY_DEMO_PARK, false);
                            changed = true;
                        } else if ("demo_park".equals(mode)) {
                            manualModeActive = false;
                            ed.putBoolean(KEY_DEMO, true);
                            ed.putBoolean(KEY_DEMO_PARK, true);
                            changed = true;
                        }
                        if (theme != null) { ed.putInt(KEY_THEME, theme.intValue()); changed = true; }
                        if (hudStyle != null) {
                            ed.putInt(KEY_HUD_STYLE, HudState.clampHudStyle(hudStyle.intValue()));
                            changed = true;
                        }
                        if (eqStyle != null) {
                            ed.putInt(KEY_EQ_STYLE, HudState.clampEqStyle(eqStyle.intValue()));
                            changed = true;
                        }
                        if (pt != null) { ed.putInt(KEY_PT, pt.intValue()); changed = true; }
                        if (car3d != null) { ed.putBoolean(KEY_CAR3D, car3d.booleanValue()); changed = true; }
                        if (carColor != null) { ed.putInt(KEY_CAR3D_COLOR, Math.max(0, Math.min(4, carColor.intValue()))); changed = true; }
                        if (statusPill != null) { ed.putBoolean(KEY_STATUS_PILL, statusPill.booleanValue()); changed = true; }
                        if (trafficMode != null) {
                            int tm = (trafficMode.intValue() == HudState.TRAFFIC_WIDE) ? HudState.TRAFFIC_WIDE : HudState.TRAFFIC_CLEAN;
                            ed.putInt(KEY_TRAFFIC_MODE, tm);
                            changed = true;
                        }
                        if (carrotVision != null) {
                            ed.putBoolean(KEY_CARROT_VISION, carrotVision.booleanValue());
                            changed = true;
                        }
                        if (carrotVisionTakeover != null) {
                            ed.putBoolean(KEY_CARROT_VISION_TAKEOVER, carrotVisionTakeover.booleanValue());
                            changed = true;
                        }
                        if (carrotVisionAr != null) {
                            ed.putBoolean(KEY_CARROT_VISION_AR, carrotVisionAr.booleanValue());
                            changed = true;
                        }
                        if (changed) ed.apply();
                        if (hudView != null) hudView.setManualMode(manualModeActive);
                        applyConfigToRuntime();
                    }
                });
            }

            @Override
            public void onApplyRealityView(final Boolean enabled, final Integer scenario) {
                uiHandler.post(() -> {
                    SharedPreferences.Editor ed = prefs.edit();
                    if (enabled != null) ed.putBoolean(KEY_REALITY_VIEW, enabled.booleanValue());
                    if (scenario != null) ed.putInt(KEY_RV_DEMO_SCENARIO, scenario.intValue());
                    ed.apply();
                    applyConfigToRuntime();
                });
            }

            @Override
            public void onManualStateUpdated() {
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (hudView != null) hudView.forceDashboardRefresh();
                    }
                });
            }

            @Override
            public void onCameraPreset(final String preset, final float yawDeg, final float pitchDeg) {
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (hudView == null) return;
                        HudRenderer r = hudView.getRenderer();
                        boolean parked = r.isLastParked();
                        if ("default".equals(preset)) {
                            if (parked) r.setOrbitAngles(true, 0f, 0f);
                            else r.resetDriveOrbit();
                        } else if ("front".equals(preset)) {
                            r.setOrbitAngles(parked, parked ? -34f : -145f, parked ? -13f : 16f);
                        } else if ("side".equals(preset)) {
                            r.setOrbitAngles(parked, parked ? 56f : -90f, parked ? -17f : 14f);
                        } else if ("rear".equals(preset)) {
                            r.setOrbitAngles(parked, parked ? 146f : -36f, parked ? -12f : 10f);
                        } else if ("top".equals(preset)) {
                            r.setOrbitAngles(parked, 0f, parked ? 33f : 52f);
                        } else {
                            r.setOrbitAngles(parked, yawDeg, pitchDeg);
                        }
                    }
                });
            }

            @Override
            public JSONObject readAppConfigJson() {
                JSONObject app = new JSONObject();
                try {
                    boolean d = prefs.getBoolean(KEY_DEMO, false);
                    boolean dp = prefs.getBoolean(KEY_DEMO_PARK, false);
                    String m = manualModeActive ? "manual" : (!d ? "live" : (dp ? "demo_park" : "demo_drive"));
                    int th = prefs.getInt(KEY_THEME, HudState.THEME_AUTO);
                    int hs = HudState.clampHudStyle(prefs.getInt(KEY_HUD_STYLE, HudState.STYLE_CLASSIC));
                    int eqs = HudState.clampEqStyle(prefs.getInt(KEY_EQ_STYLE, HudState.EQ_BARS));
                    int ptm = prefs.getInt(KEY_PT, HudState.PT_AUTO);
                    app.put("mode", m);
                    app.put("theme", th == HudState.THEME_DARK ? "dark" : (th == HudState.THEME_LIGHT ? "light" : "auto"));
                    app.put("hudStyle", HudState.hudStyleKey(hs));
                    app.put("eqStyle", HudState.eqStyleKey(eqs));
                    app.put("pt", ptm == HudState.PT_EV ? "ev" : (ptm == HudState.PT_ICE ? "ice" : "auto"));
                    app.put("car3d", prefs.getBoolean(KEY_CAR3D, true));
                    app.put("carColor", prefs.getInt(KEY_CAR3D_COLOR, 0));
                    app.put("statusPill", prefs.getBoolean(KEY_STATUS_PILL, true));
                    int tm = prefs.getInt(KEY_TRAFFIC_MODE, HudState.TRAFFIC_CLEAN);
                    app.put("trafficMode", tm == HudState.TRAFFIC_WIDE ? "wide" : "clean");
                    app.put("carrotVision", prefs.getBoolean(KEY_CARROT_VISION, false));
                    app.put("carrotVisionTakeover", prefs.getBoolean(KEY_CARROT_VISION_TAKEOVER, false));
                    app.put("carrotVisionAr", prefs.getBoolean(KEY_CARROT_VISION_AR, true));
                    app.put("realityView", prefs.getBoolean(KEY_REALITY_VIEW, true));
                    app.put("rvScenario", prefs.getInt(KEY_RV_DEMO_SCENARIO, 3));
                    if (realityViewClient != null) {
                        app.put("realityViewStatus", realityViewClient.getStatusText());
                    }
                    if (carrotVisionClient != null) {
                        CarrotVisionClient.Status cvSt = carrotVisionClient.getStatus();
                        app.put("carrotVisionLive", cvSt.live);
                        app.put("carrotVisionStatus", cvSt.badgeText());
                    }
                } catch (Throwable ignored) {
                }
                return app;
            }

            @Override
            public JSONObject readUpdateStatusJson() {
                return appUpdater != null ? appUpdater.toStatusJson() : new JSONObject();
            }

            @Override
            public void onTriggerUpdateAction(final String action, final String manifestUrl) {
                if (appUpdater == null) return;
                if ("install".equals(action)) {
                    AppUpdater.UpdateInfo avail = appUpdater.getLatestAvailable();
                    if (avail != null && !avail.apkUrl.isEmpty()) {
                        uiHandler.post(() -> {
                            if (!isFinishing()) startUpdateDownloadAndInstall(avail);
                        });
                    } else {
                        appUpdater.checkForUpdateAsync(manifestUrl, (ok, found, msg) -> uiHandler.post(() -> {
                            if (hudView != null) {
                                hudView.getRenderer().setAvailableUpdateVersion(found != null ? found.versionName : "");
                            }
                            if (ok && found != null && !isFinishing()) {
                                startUpdateDownloadAndInstall(found);
                            }
                        }));
                    }
                } else {
                    appUpdater.checkForUpdateAsync(manifestUrl, (ok, found, msg) -> uiHandler.post(() -> {
                        if (hudView != null) {
                            hudView.getRenderer().setAvailableUpdateVersion(found != null ? found.versionName : "");
                        }
                    }));
                }
            }
        });
        hudView.setManualStateProvider(debugWebServer::buildManualSnapshot);
        applyConfigToRuntime();
        telemetryClient.start();
        realityViewClient.start();
        debugWebServer.start();
        applyImmersiveUi();
        uiHandler.postDelayed(autoUpdateRunnable, AUTO_UPDATE_INITIAL_DELAY_MS);
        uiHandler.postDelayed(commaIpSyncRunnable, 1000L);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && Intent.ACTION_MAIN.equals(intent.getAction())
                && intent.hasCategory(Intent.CATEGORY_HOME)
                && (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            long now = SystemClock.uptimeMillis();
            boolean wasJustOnHud = isResumedNow || (lastPauseUptimeMs > 0L && (now - lastPauseUptimeMs) < 500L);
            long dwellMs = isResumedNow
                    ? (now - lastResumeUptimeMs)
                    : (lastPauseUptimeMs - lastResumeUptimeMs);
            if (isCurrentDefaultHome() && wasJustOnHud && dwellMs > 1200L
                    && (now - lastSwitchToLauncherMs) > 1200L) {
                lastSwitchToLauncherMs = now;
                openStockLauncher();
                return;
            }
        }
        applyLaunchIntent(intent);
        applyConfigToRuntime();
        applyImmersiveUi();
    }

    private void applyLaunchIntent(Intent intent) {
        if (intent == null) return;
        SharedPreferences.Editor ed = prefs.edit();
        boolean changed = false;
        if (intent.hasExtra("demo")) {
            ed.putBoolean(KEY_DEMO, intent.getBooleanExtra("demo", false));
            changed = true;
        }
        if (intent.hasExtra("parked")) {
            ed.putBoolean(KEY_DEMO_PARK, intent.getBooleanExtra("parked", false));
            changed = true;
        }
        String theme = intent.getStringExtra("theme");
        if (theme != null) {
            int t = "dark".equalsIgnoreCase(theme) ? HudState.THEME_DARK
                    : ("light".equalsIgnoreCase(theme) ? HudState.THEME_LIGHT : HudState.THEME_AUTO);
            ed.putInt(KEY_THEME, t);
            changed = true;
        }
        String styleStr = intent.getStringExtra("hud_style");
        if (styleStr != null) {
            ed.putInt(KEY_HUD_STYLE, HudState.parseHudStyle(styleStr));
            changed = true;
        }
        String pt = intent.getStringExtra("pt");
        if (pt != null) {
            int p = "ev".equalsIgnoreCase(pt) ? HudState.PT_EV
                    : ("ice".equalsIgnoreCase(pt) ? HudState.PT_ICE : HudState.PT_AUTO);
            ed.putInt(KEY_PT, p);
            changed = true;
        }
        if (intent.hasExtra("hub_ip")) {
            ed.putString(KEY_HUB_IP, intent.getStringExtra("hub_ip"));
            changed = true;
        }
        if (intent.hasExtra("comma_ip")) {
            ed.putString(KEY_COMMA_IP, intent.getStringExtra("comma_ip"));
            changed = true;
        }
        if (intent.hasExtra("status_pill")) {
            ed.putBoolean(KEY_STATUS_PILL, intent.getBooleanExtra("status_pill", true));
            changed = true;
        }
        if (intent.hasExtra("car3d")) {
            ed.putBoolean(KEY_CAR3D, intent.getBooleanExtra("car3d", true));
            changed = true;
        }
        String carColor = intent.getStringExtra("car_color");
        if (carColor != null) {
            int cid = "graphite".equalsIgnoreCase(carColor) ? 1
                    : ("white".equalsIgnoreCase(carColor) ? 2
                    : ("blue".equalsIgnoreCase(carColor) ? 3
                    : ("black".equalsIgnoreCase(carColor) ? 4 : 0)));
            ed.putInt(KEY_CAR3D_COLOR, cid);
            changed = true;
        }
        String trafficModeStr = intent.getStringExtra("traffic_mode");
        if (trafficModeStr != null) {
            int tm = ("wide".equalsIgnoreCase(trafficModeStr) || "1".equals(trafficModeStr))
                    ? HudState.TRAFFIC_WIDE : HudState.TRAFFIC_CLEAN;
            ed.putInt(KEY_TRAFFIC_MODE, tm);
            changed = true;
        }
        String eqStyleStr = intent.getStringExtra("eq_style");
        if (eqStyleStr != null) {
            ed.putInt(KEY_EQ_STYLE, HudState.parseEqStyle(eqStyleStr));
            changed = true;
        }
        if (intent.hasExtra("carrot_vision")) {
            ed.putBoolean(KEY_CARROT_VISION, intent.getBooleanExtra("carrot_vision", false));
            changed = true;
        }
        if (intent.hasExtra("carrot_vision_takeover")) {
            ed.putBoolean(KEY_CARROT_VISION_TAKEOVER, intent.getBooleanExtra("carrot_vision_takeover", false));
            changed = true;
        }
        if (intent.hasExtra("carrot_vision_ar")) {
            ed.putBoolean(KEY_CARROT_VISION_AR, intent.getBooleanExtra("carrot_vision_ar", true));
            changed = true;
        }
        if (intent.hasExtra("reality_view")) {
            ed.putBoolean(KEY_REALITY_VIEW, intent.getBooleanExtra("reality_view", true));
            changed = true;
        }
        if (intent.hasExtra("rv_scenario")) {
            ed.putInt(KEY_RV_DEMO_SCENARIO, intent.getIntExtra("rv_scenario", 3));
            changed = true;
        }
        if (changed) ed.apply();
    }

    private void applyConfigToRuntime() {
        boolean demo = prefs.getBoolean(KEY_DEMO, false);
        boolean parked = prefs.getBoolean(KEY_DEMO_PARK, false);
        int theme = prefs.getInt(KEY_THEME, HudState.THEME_AUTO);
        int hudStyle = HudState.clampHudStyle(prefs.getInt(KEY_HUD_STYLE, HudState.STYLE_CLASSIC));
        int eqStyle = HudState.clampEqStyle(prefs.getInt(KEY_EQ_STYLE, HudState.EQ_BARS));
        int pt = prefs.getInt(KEY_PT, HudState.PT_AUTO);
        boolean standby = prefs.getBoolean(KEY_STANDBY, true);
        boolean pill = prefs.getBoolean(KEY_STATUS_PILL, true);
        boolean car3d = prefs.getBoolean(KEY_CAR3D, true);
        int carColor = prefs.getInt(KEY_CAR3D_COLOR, 0);
        int trafficMode = prefs.getInt(KEY_TRAFFIC_MODE, HudState.TRAFFIC_CLEAN);
        boolean carrotVision = prefs.getBoolean(KEY_CARROT_VISION, false);
        boolean carrotVisionTakeover = prefs.getBoolean(KEY_CARROT_VISION_TAKEOVER, false);
        boolean carrotVisionAr = prefs.getBoolean(KEY_CARROT_VISION_AR, true);
        boolean realityView = prefs.getBoolean(KEY_REALITY_VIEW, true);
        int rvScenario = prefs.getInt(KEY_RV_DEMO_SCENARIO, 3);
        if (overlayView != null) {
            overlayView.setCarrotVisionArEnabled(carrotVisionAr);
        }
        String hubIp = prefs.getString(KEY_HUB_IP, "");
        String commaIp = prefs.getString(KEY_COMMA_IP, "");
        boolean commaDirect = prefs.getBoolean(KEY_COMMA_DIRECT, true);

        if (hudView != null) {
            hudView.setManualMode(manualModeActive);
            hudView.configure(demo, parked, theme, pt, standby, pill, car3d, carColor, trafficMode);
            hudView.setHudStyle(hudStyle);
            hudView.setEqStyle(eqStyle);
            hudView.setRealityViewOptions(realityView, rvScenario);
        }
        boolean clipClassic = (hudStyle == HudState.STYLE_CLASSIC);
        if (vizBgView != null) vizBgView.setClipToOutline(clipClassic);
        if (carrotVisionView != null) carrotVisionView.setClipToOutline(clipClassic);
        if (car3dView != null) car3dView.setClipToOutline(clipClassic);
        updateVizBounds();
        if (car3dView != null) {
            car3dView.setVisibility(car3d ? View.VISIBLE : View.INVISIBLE);
            car3dView.setRenderPaused(!car3d);
        }
        if (telemetryClient != null) {
            telemetryClient.configure(hubIp, commaIp, commaDirect, demo);
        }
        if (realityViewClient != null) {
            realityViewClient.configure(realityView, commaIp, demo || manualModeActive);
        }
        if (carrotVisionClient != null) {
            String activeComma = !commaIp.trim().isEmpty() ? commaIp.trim()
                    : (telemetryClient != null ? telemetryClient.getActiveCommaIp() : "");
            carrotVisionClient.configure(carrotVision, carrotVisionTakeover, demo || manualModeActive, false, activeComma);
        }
        if (appUpdater != null) {
            String repo = prefs.getString(KEY_UPDATE_REPO, AppUpdater.DEFAULT_REPO);
            String br = prefs.getString(KEY_UPDATE_BRANCH, AppUpdater.DEFAULT_BRANCH);
            appUpdater.configure(repo, br);
        }
    }

    private void updateVizBounds() {
        if (rootLayout == null || hudView == null || vizBgLp == null || carLp == null || overlayLp == null) {
            return;
        }
        int rw = rootLayout.getWidth();
        int rh = rootLayout.getHeight();
        if (rw <= 0 || rh <= 0) return;
        float sx = rw / HudRenderer.HUD_W;
        float sy = rh / HudRenderer.HUD_H;
        float vizW = hudView.getRenderer().getVizWidth();
        float vizH = hudView.getRenderer().getVizHeight();
        int nx = Math.round(16f * sx);
        int ny = Math.round(16f * sy);
        int nw = Math.round(vizW * sx);
        int nh = Math.round(vizH * sy);
        if (carLp.leftMargin != nx || carLp.topMargin != ny || carLp.width != nw || carLp.height != nh) {
            vizBgLp.leftMargin = nx;
            vizBgLp.topMargin = ny;
            vizBgLp.width = nw;
            vizBgLp.height = nh;
            vizBgView.requestLayout();
            vizBgView.invalidateOutline();
            if (visionLp != null && carrotVisionView != null) {
                visionLp.leftMargin = nx;
                visionLp.topMargin = ny;
                visionLp.width = nw;
                visionLp.height = nh;
                carrotVisionView.requestLayout();
                carrotVisionView.invalidateOutline();
            }
            carLp.leftMargin = nx;
            carLp.topMargin = ny;
            carLp.width = nw;
            carLp.height = nh;
            car3dView.requestLayout();
            car3dView.invalidateOutline();
            overlayLp.leftMargin = nx;
            overlayLp.topMargin = ny;
            overlayLp.width = nw;
            overlayLp.height = nh;
            overlayView.requestLayout();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumedNow = true;
        lastResumeUptimeMs = SystemClock.uptimeMillis();
        if (car3dView != null && prefs != null) {
            car3dView.setRenderPaused(!prefs.getBoolean(KEY_CAR3D, true));
        }
        if (carrotVisionClient != null) {
            carrotVisionClient.onResume();
        }
        if (realityViewClient != null) {
            realityViewClient.onResume();
        }
        if (pendingPermissionInstall && appUpdater != null) {
            File apk = appUpdater.getPendingInstallApk();
            if (apk != null && apk.isFile()) {
                boolean canInstall = Build.VERSION.SDK_INT < 26
                        || getPackageManager().canRequestPackageInstalls();
                if (canInstall) {
                    pendingPermissionInstall = false;
                    appUpdater.startInstall(this, apk);
                }
            } else {
                pendingPermissionInstall = false;
            }
        }
        applyImmersiveUi();
    }

    @Override
    protected void onPause() {
        isResumedNow = false;
        lastPauseUptimeMs = SystemClock.uptimeMillis();
        if (car3dView != null) car3dView.setRenderPaused(true);
        if (carrotVisionClient != null) carrotVisionClient.onPause();
        if (realityViewClient != null) realityViewClient.onPause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveUi();
    }

    private void applyImmersiveUi() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
        );
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(autoUpdateRunnable);
        uiHandler.removeCallbacks(commaIpSyncRunnable);
        if (activeSettingsDialog != null && activeSettingsDialog.isShowing()) {
            try {
                activeSettingsDialog.dismiss();
            } catch (Throwable ignored) {
            }
            activeSettingsDialog = null;
        }
        AppUpdater.setInstallStatusListener(null);
        if (debugWebServer != null) debugWebServer.stop();
        if (carrotVisionClient != null) carrotVisionClient.release();
        if (realityViewClient != null) realityViewClient.stop();
        if (telemetryClient != null) telemetryClient.stop();
        super.onDestroy();
    }

    private boolean isDrivingNow() {
        if (telemetryClient == null) return false;
        HudState st = telemetryClient.snapshot();
        if (!st.hubConnected && !st.commaConnected && !st.commaDirectConnected) {
            return false;
        }
        String g = st.gearPos != null ? st.gearPos.trim().toUpperCase(Locale.US) : "P";
        return st.speedKph > 0 || !"P".equals(g);
    }

    private void showUpdateAvailableDialog(final AppUpdater.UpdateInfo info) {
        if (info == null || isFinishing()) return;
        StringBuilder sb = new StringBuilder();
        sb.append("현재 버전: v").append(appUpdater.getLocalVersionName())
          .append(" (").append(appUpdater.getLocalVersionCode()).append(")\n")
          .append("새 버전: v").append(info.versionName);
        if (info.versionCode > 0) sb.append(" (").append(info.versionCode).append(")");
        if (info.apkSize > 0) {
            sb.append(String.format(Locale.US, "\n크기: %.2f MB", info.apkSize / (1024.0 * 1024.0)));
        }
        if (info.notes != null && !info.notes.isEmpty()) {
            sb.append("\n\n변경 내용:\n").append(info.notes);
        }
        new AlertDialog.Builder(this)
                .setTitle("HKG HUD Display 업데이트 가능")
                .setMessage(sb.toString())
                .setPositiveButton("지금 업데이트", (d, w) -> startUpdateDownloadAndInstall(info))
                .setNeutralButton("이 버전 건너뛰기", (d, w) -> {
                    prefs.edit().putString(KEY_DISMISSED_UPDATE_VER, info.versionName).apply();
                    applyImmersiveUi();
                })
                .setNegativeButton("나중에", (d, w) -> applyImmersiveUi())
                .show();
    }

    private void startUpdateDownloadAndInstall(final AppUpdater.UpdateInfo info) {
        if (appUpdater == null || info == null || isFinishing()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(36, 24, 36, 16);

        final TextView tvStage = new TextView(this);
        tvStage.setText("GitHub에서 APK 다운로드 준비 중...");
        tvStage.setPadding(0, 0, 0, 14);
        box.addView(tvStage);

        final ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setProgress(0);
        box.addView(pb);

        final AlertDialog progDlg = new AlertDialog.Builder(this)
                .setTitle("업데이트 다운로드 (v" + info.versionName + ")")
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("취소", (d, w) -> {
                    appUpdater.cancelDownload();
                    applyImmersiveUi();
                })
                .create();
        progDlg.show();

        appUpdater.downloadApkAsync(info, new AppUpdater.DownloadCallback() {
            @Override
            public void onProgress(final long downloaded, final long total, final String stage) {
                uiHandler.post(() -> {
                    if (isFinishing() || !progDlg.isShowing()) return;
                    if (total > 0) {
                        int pct = (int) Math.max(0, Math.min(100, (downloaded * 100L) / total));
                        pb.setIndeterminate(false);
                        pb.setProgress(pct);
                        tvStage.setText(String.format(Locale.US, "%s (%d%% · %.2f / %.2f MB)",
                                stage, pct, downloaded / 1048576.0, total / 1048576.0));
                    } else {
                        pb.setIndeterminate(true);
                        tvStage.setText(String.format(Locale.US, "%s (%.2f MB)", stage, downloaded / 1048576.0));
                    }
                });
            }

            @Override
            public void onComplete(final boolean ok, final File apkFile, final String message) {
                uiHandler.post(() -> {
                    if (progDlg.isShowing()) progDlg.dismiss();
                    if (isFinishing()) return;
                    if (!ok || apkFile == null) {
                        Toast.makeText(MainActivity.this, message != null ? message : "다운로드 실패", Toast.LENGTH_LONG).show();
                        applyImmersiveUi();
                        return;
                    }
                    boolean started = appUpdater.startInstall(MainActivity.this, apkFile);
                    if (!started && Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                        pendingPermissionInstall = true;
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("앱 설치 권한 필요")
                                .setMessage("자동 업데이트 APK 설치를 위해 '이 출처의 앱 허용' 권한을 켜주세요.")
                                .setPositiveButton("권한 설정 열기", (d2, w2) -> {
                                    try {
                                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                Uri.parse("package:" + getPackageName())));
                                    } catch (Throwable ignored) {
                                        Toast.makeText(MainActivity.this, "설정 화면을 열 수 없습니다", Toast.LENGTH_SHORT).show();
                                    }
                                })
                                .setNegativeButton("취소", (d2, w2) -> {
                                    pendingPermissionInstall = false;
                                    applyImmersiveUi();
                                })
                                .show();
                    }
                });
            }
        });
    }

    private boolean isLowRamDevice() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            return am != null && am.isLowRamDevice();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isCurrentDefaultHome() {
        try {
            Intent homeIntent = new Intent(Intent.ACTION_MAIN);
            homeIntent.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null && getPackageName().equals(ri.activityInfo.packageName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void openHomeSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
        } catch (Throwable ignored) {
            try {
                Intent home = new Intent(Intent.ACTION_MAIN);
                home.addCategory(Intent.CATEGORY_HOME);
                startActivity(Intent.createChooser(home, "기본 홈 앱 선택"));
            } catch (Throwable ignored2) {
                Toast.makeText(this, "홈 앱 설정을 열 수 없습니다", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void openStockLauncher() {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            i.setComponent(new ComponentName("com.tc.launcher", "com.tc.launcher.ui.entry.ActivityEntry"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(Intent.createChooser(home, "기본 런처 선택"));
        } catch (Throwable ignored) {
            Toast.makeText(this, "기본 런처를 열 수 없습니다", Toast.LENGTH_SHORT).show();
        }
    }

    private void showOverlayPermissionDialog() {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("부팅 자동실행 권한 필요")
                .setMessage("Android 10 이상에서는 재부팅 시 전체화면 자동실행을 위해 '다른 앱 위에 표시' 권한 허용이 필요합니다.")
                .setPositiveButton("권한 설정 열기", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Throwable ignored) {
                        Toast.makeText(MainActivity.this, "권한 설정 화면을 열 수 없습니다", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("나중에", (d, w) -> applyImmersiveUi())
                .show();
    }

    private void showSettingsDialog() {
        if (isFinishing() || (activeSettingsDialog != null && activeSettingsDialog.isShowing())) {
            return;
        }
        activeSettingsDialog = HudSettingsDialog.show(this, prefs, appUpdater, uiHandler, new HudSettingsDialog.Host() {
            @Override
            public HudState snapshotTelemetry() {
                return telemetryClient != null ? telemetryClient.snapshot() : new HudState();
            }

            @Override
            public String carrotVisionStatusText() {
                if (carrotVisionClient == null) return "미초기화";
                CarrotVisionClient.Status st = carrotVisionClient.getStatus();
                if (!st.enabled) return "꺼짐 (OFF)";
                String b = st.badgeText();
                return b.isEmpty() ? "대기 중" : b;
            }

            @Override
            public String realityViewStatusText() {
                return realityViewClient != null ? realityViewClient.getStatusText() : "미초기화";
            }

            @Override
            public boolean isLowRamDevice() {
                return MainActivity.this.isLowRamDevice();
            }

            @Override
            public boolean isCurrentDefaultHome() {
                return MainActivity.this.isCurrentDefaultHome();
            }

            @Override
            public void openHomeSettings() {
                MainActivity.this.openHomeSettings();
            }

            @Override
            public void openStockLauncher() {
                MainActivity.this.openStockLauncher();
            }

            @Override
            public void showOverlayPermissionDialog() {
                MainActivity.this.showOverlayPermissionDialog();
            }

            @Override
            public void onSettingsChanged(boolean exitManualMode) {
                if (exitManualMode) {
                    manualModeActive = false;
                    if (debugWebServer != null) debugWebServer.setManualModeFlag(false);
                }
                applyConfigToRuntime();
            }

            @Override
            public void onAvailableUpdateChanged(String versionName) {
                if (hudView != null) {
                    hudView.getRenderer().setAvailableUpdateVersion(versionName);
                }
            }

            @Override
            public void showUpdateAvailableDialog(AppUpdater.UpdateInfo info) {
                MainActivity.this.showUpdateAvailableDialog(info);
            }

            @Override
            public void onDialogDismissed() {
                activeSettingsDialog = null;
                applyImmersiveUi();
            }
        });
    }
}
