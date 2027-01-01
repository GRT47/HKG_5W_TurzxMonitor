package com.hkg.huddisplay;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;

/**
 * Ultrawide landscape cockpit settings modal designed for easy touch operation in-car
 * on both 1920x720 T88 units and wide landscape Android devices.
 */
public final class HudSettingsDialog {

    public interface Host {
        HudState snapshotTelemetry();
        String carrotVisionStatusText();
        String realityViewStatusText();
        boolean isLowRamDevice();
        boolean isCurrentDefaultHome();
        void openHomeSettings();
        void openStockLauncher();
        void showOverlayPermissionDialog();
        void onSettingsChanged(boolean exitManualMode);
        void onAvailableUpdateChanged(String versionName);
        void showUpdateAvailableDialog(AppUpdater.UpdateInfo info);
        void onDialogDismissed();
    }

    private interface IntConsumer {
        void accept(int value);
    }

    private interface BoolConsumer {
        void accept(boolean value);
    }

    private static final int C_BACKDROP = 0xA805080F;
    private static final int C_PANEL_BG = 0xFF0F141D;
    private static final int C_PANEL_BORDER = 0xFF263248;
    private static final int C_SIDEBAR_BG = 0xFF0B1019;
    private static final int C_DIVIDER = 0xFF1E293B;
    private static final int C_CARD_BG = 0xFF151C28;
    private static final int C_CARD_BORDER = 0xFF222E42;
    private static final int C_PILL_BG = 0xFF1C2536;
    private static final int C_PILL_BORDER = 0xFF2B384F;
    private static final int C_INPUT_BG = 0xFF0D131F;
    private static final int C_INPUT_BORDER = 0xFF2D3B55;
    private static final int C_ACCENT = 0xFF2563EB;
    private static final int C_ACCENT_SOFT = 0xFF1E3A8A;
    private static final int C_TEXT_PRI = 0xFFF1F5F9;
    private static final int C_TEXT_SEC = 0xFFCBD5E1;
    private static final int C_TEXT_MUTED = 0xFF94A3B8;
    private static final int C_TEXT_DIM = 0xFF64748B;
    private static final int C_TOGGLE_OFF = 0xFF334155;
    private static final int C_OK = 0xFF22C55E;
    private static final int C_WARN = 0xFFF59E0B;

    private static final String[] THEME_SHORT_NAMES = {
            "기본 테슬라",
            "A · 옵시디언",
            "B · 타이칸",
            "C · 오로라",
            "D · OLED 골드",
            "E · N 픽셀",
            "F · 에비에이션",
            "G · 레트로 VFD",
            "H · 크로노"
    };

    private static final int[] THEME_ACCENTS = {
            0xFF60A5FA,
            0xFFD4A373,
            0xFF38BDF8,
            0xFF34D399,
            0xFFF5C451,
            0xFF7DD3FC,
            0xFF4ADE80,
            0xFF2DD4BF,
            0xFFE2E8F0
    };

    private static final String[] CAR_COLOR_NAMES = {"실버", "그라파이트", "화이트", "블루", "블랙"};
    private static final int[] CAR_COLOR_HEX = {0xFFB9C2D0, 0xFF4B5563, 0xFFF1F5F9, 0xFF2557A7, 0xFF1C1F26};

    private final Activity activity;
    private final SharedPreferences prefs;
    private final AppUpdater appUpdater;
    private final Handler uiHandler;
    private final Host host;
    private final float density;
    private final float uiScale;
    private final int screenW;
    private final int screenH;

    private Dialog dialog;
    private TextView[] tabButtons;
    private View[] tabPages;
    private ScrollView rightScroll;
    private EditText etHub;
    private EditText etComma;
    private EditText etUpdateRepo;
    private EditText etUpdateBranch;
    private boolean committedOnDismiss = false;

    private HudSettingsDialog(Activity activity, SharedPreferences prefs, AppUpdater appUpdater,
                              Handler uiHandler, Host host) {
        this.activity = activity;
        this.prefs = prefs;
        this.appUpdater = appUpdater;
        this.uiHandler = uiHandler;
        this.host = host;

        DisplayMetrics dm = new DisplayMetrics();
        activity.getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        this.density = dm.density > 0f ? dm.density : 1f;
        this.screenW = dm.widthPixels;
        this.screenH = dm.heightPixels;
        float screenHDp = this.screenH / this.density;
        this.uiScale = Math.max(0.82f, Math.min(1.0f, screenHDp / 400f));
    }

    public static Dialog show(Activity activity, SharedPreferences prefs, AppUpdater appUpdater,
                              Handler uiHandler, Host host) {
        HudSettingsDialog modal = new HudSettingsDialog(activity, prefs, appUpdater, uiHandler, host);
        return modal.buildAndShow();
    }

    private int dp(float v) {
        return Math.max(1, Math.round(v * density * uiScale));
    }

    private float px(float sp) {
        return sp * density * uiScale;
    }

    private Dialog buildAndShow() {
        dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        FrameLayout backdrop = new FrameLayout(activity);
        backdrop.setBackgroundColor(C_BACKDROP);
        backdrop.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        backdrop.setOnClickListener(v -> dialog.dismiss());

        int panelW = Math.round(screenW * 0.93f);
        int panelH = Math.round(screenH * 0.92f);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(makeRoundRect(C_PANEL_BG, C_PANEL_BORDER, dp(1), dp(18)));
        panel.setClickable(true);
        panel.setClipToOutline(true);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(panelW, panelH, Gravity.CENTER);
        backdrop.addView(panel, panelLp);

        // Top Header (~44dp)
        panel.addView(buildHeader(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));

        View topDiv = new View(activity);
        topDiv.setBackgroundColor(C_DIVIDER);
        panel.addView(topDiv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        // Main Split Body
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Left Category Sidebar
        LinearLayout sidebar = new LinearLayout(activity);
        sidebar.setOrientation(LinearLayout.VERTICAL);
        sidebar.setBackgroundColor(C_SIDEBAR_BG);
        sidebar.setPadding(dp(10), dp(12), dp(10), dp(12));
        body.addView(sidebar, new LinearLayout.LayoutParams(
                dp(176), LinearLayout.LayoutParams.MATCH_PARENT));

        String[] tabNames = {"화면 · 테마", "주행 · 차량", "연결 · 네트워크", "시스템 · 업데이트"};
        tabButtons = new TextView[tabNames.length];
        for (int i = 0; i < tabNames.length; i++) {
            final int idx = i;
            TextView tab = new TextView(activity);
            tab.setText(tabNames[i]);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(13.5f));
            tab.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            tab.setPadding(dp(14), dp(10), dp(12), dp(10));
            tab.setMinimumHeight(dp(46));
            tab.setSingleLine(true);
            tab.setOnClickListener(v -> selectTab(idx));
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tLp.bottomMargin = dp(8);
            sidebar.addView(tab, tLp);
            tabButtons[i] = tab;
        }

        TextView sidebarHint = new TextView(activity);
        sidebarHint.setText("항목 탭 시 즉시 적용");
        sidebarHint.setTextColor(C_TEXT_DIM);
        sidebarHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(11f));
        sidebarHint.setGravity(Gravity.BOTTOM | Gravity.START);
        sidebarHint.setPadding(dp(8), dp(8), dp(8), dp(4));
        sidebar.addView(sidebarHint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        View sideDiv = new View(activity);
        sideDiv.setBackgroundColor(C_DIVIDER);
        body.addView(sideDiv, new LinearLayout.LayoutParams(
                dp(1), LinearLayout.LayoutParams.MATCH_PARENT));

        // Right Scrollable Pane
        rightScroll = new ScrollView(activity);
        rightScroll.setFillViewport(true);
        rightScroll.setVerticalScrollBarEnabled(true);
        FrameLayout rightHost = new FrameLayout(activity);
        rightHost.setPadding(dp(12), dp(8), dp(12), dp(8));
        rightScroll.addView(rightHost, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        body.addView(rightScroll, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        tabPages = new View[4];
        tabPages[0] = buildDisplayTab();
        tabPages[1] = buildDrivingTab();
        tabPages[2] = buildNetworkTab();
        tabPages[3] = buildSystemTab();
        for (View page : tabPages) {
            rightHost.addView(page, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        }

        selectTab(0);

        dialog.setContentView(backdrop);
        dialog.setOnDismissListener(d -> {
            commitPendingTextInputs(false);
            host.onDialogDismissed();
        });

        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN);
            w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            applyImmersiveFlags(w.getDecorView());
        }

        dialog.show();

        if (w != null) {
            applyImmersiveFlags(w.getDecorView());
            w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
        return dialog;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(6), dp(14), dp(6));

        TextView title = new TextView(activity);
        title.setText("HUD 설정");
        title.setTextColor(C_TEXT_PRI);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(17f));
        header.addView(title);

        HudState st = host.snapshotTelemetry();
        String hubTxt = st.hubConnected
                ? String.format(Locale.US, "헤드유닛 %.0fHz", st.hubHz)
                : "헤드유닛 대기";
        String commaTxt = st.commaDirectConnected
                ? String.format(Locale.US, "콤마 직결 %.0fHz", st.commaHz)
                : (st.commaConnected ? String.format(Locale.US, "콤마 경유 %.0fHz", st.commaHz) : "콤마 미연결");

        TextView badgeHub = makeStatusBadge(hubTxt, st.hubConnected);
        LinearLayout.LayoutParams bhLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bhLp.leftMargin = dp(14);
        header.addView(badgeHub, bhLp);

        TextView badgeComma = makeStatusBadge(commaTxt, st.commaDirectConnected || st.commaConnected);
        LinearLayout.LayoutParams bcLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bcLp.leftMargin = dp(8);
        header.addView(badgeComma, bcLp);

        String verStr = appUpdater != null ? ("v" + appUpdater.getLocalVersionName()) : "";
        if (!verStr.isEmpty()) {
            TextView tvVer = new TextView(activity);
            tvVer.setText(verStr);
            tvVer.setTextColor(C_TEXT_DIM);
            tvVer.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12f));
            LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            vLp.leftMargin = dp(10);
            header.addView(tvVer, vLp);
        }

        View spacer = new View(activity);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView btnDone = makeActionButton("완료", true, () -> {
            if (dialog != null && dialog.isShowing()) {
                dialog.dismiss();
            }
        });
        btnDone.setMinimumWidth(dp(84));
        btnDone.setMinimumHeight(dp(34));
        btnDone.setPadding(dp(14), dp(5), dp(14), dp(5));
        header.addView(btnDone);
        return header;
    }

    private TextView makeStatusBadge(String text, boolean online) {
        TextView tv = new TextView(activity);
        tv.setText((online ? "● " : "○ ") + text);
        tv.setTextColor(online ? 0xFF86EFAC : C_TEXT_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(11.5f));
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        tv.setBackground(makeRoundRect(online ? 0xFF0F291E : C_PILL_BG,
                online ? 0xFF1E563B : C_PILL_BORDER, dp(1), dp(999)));
        tv.setSingleLine(true);
        return tv;
    }

    private void selectTab(int index) {
        for (int i = 0; i < tabButtons.length; i++) {
            boolean active = (i == index);
            TextView tb = tabButtons[i];
            tb.setTextColor(active ? Color.WHITE : C_TEXT_SEC);
            tb.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tb.setBackground(active
                    ? makeRoundRect(C_ACCENT, C_ACCENT, 0, dp(11))
                    : makeRoundRect(Color.TRANSPARENT, Color.TRANSPARENT, 0, dp(11)));
            tabPages[i].setVisibility(active ? View.VISIBLE : View.GONE);
        }
        if (rightScroll != null) {
            rightScroll.scrollTo(0, 0);
        }
    }

    private View buildDisplayTab() {
        LinearLayout page = makePageColumn();

        // Row 1: Display Mode + Screen Theme side-by-side
        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        page.addView(topRow, makeRowParams(dp(7)));

        LinearLayout modeCard = makeSectionCard("표시 모드");
        boolean curDemo = prefs.getBoolean(MainActivity.KEY_DEMO, false);
        boolean curPark = prefs.getBoolean(MainActivity.KEY_DEMO_PARK, false);
        int modeIdx = !curDemo ? 0 : (curPark ? 2 : 1);
        modeCard.addView(makeSegmentedRow(new String[]{"실시간", "데모 주행", "데모 주차"}, modeIdx, idx -> {
            prefs.edit()
                    .putBoolean(MainActivity.KEY_DEMO, idx != 0)
                    .putBoolean(MainActivity.KEY_DEMO_PARK, idx == 2)
                    .apply();
            host.onSettingsChanged(true);
        }));
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        mcLp.rightMargin = dp(8);
        topRow.addView(modeCard, mcLp);

        LinearLayout themeCard = makeSectionCard("화면 테마");
        int curTheme = prefs.getInt(MainActivity.KEY_THEME, HudState.THEME_AUTO);
        int themeIdx = curTheme == HudState.THEME_DARK ? 1 : (curTheme == HudState.THEME_LIGHT ? 2 : 0);
        themeCard.addView(makeSegmentedRow(new String[]{"자동 (전조등)", "다크", "라이트"}, themeIdx, idx -> {
            int val = idx == 1 ? HudState.THEME_DARK : (idx == 2 ? HudState.THEME_LIGHT : HudState.THEME_AUTO);
            prefs.edit().putInt(MainActivity.KEY_THEME, val).apply();
            host.onSettingsChanged(false);
        }));
        topRow.addView(themeCard, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // Row 2: 3x3 HUD Design Theme Tile Grid
        LinearLayout styleCard = makeSectionCard("HUD 디자인 테마 (기본 비율 · 즉시 전환)");
        int savedHudStyle = HudState.clampHudStyle(prefs.getInt(MainActivity.KEY_HUD_STYLE, HudState.STYLE_CLASSIC));
        final LinearLayout[] styleTiles = new LinearLayout[HudState.STYLE_COUNT];
        final int[] selectedHud = {savedHudStyle};

        for (int r = 0; r < 3; r++) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < 3; c++) {
                final int sIdx = r * 3 + c;
                if (sIdx >= HudState.STYLE_COUNT) break;
                LinearLayout tile = makeThemeTile(
                        THEME_SHORT_NAMES[sIdx],
                        sIdx == 0 ? "3카드" : "경계없음",
                        THEME_ACCENTS[sIdx],
                        sIdx == selectedHud[0]
                );
                tile.setOnClickListener(v -> {
                    selectedHud[0] = sIdx;
                    for (int k = 0; k < styleTiles.length; k++) {
                        styleThemeTile(styleTiles[k], k == sIdx);
                    }
                    prefs.edit().putInt(MainActivity.KEY_HUD_STYLE, sIdx).apply();
                    host.onSettingsChanged(false);
                });
                styleTiles[sIdx] = tile;
                LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (c < 2) tLp.rightMargin = dp(6);
                row.addView(tile, tLp);
            }
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (r < 2) rLp.bottomMargin = dp(5);
            styleCard.addView(row, rLp);
        }
        page.addView(styleCard, makeRowParams(dp(7)));

        // Row 3: Media Equalizer (FFT)
        LinearLayout eqCard = makeSectionCard("미디어 이퀄라이저 (실시간 오디오 FFT)");
        int savedEqStyle = HudState.clampEqStyle(prefs.getInt(MainActivity.KEY_EQ_STYLE, HudState.EQ_BARS));
        String[] eqLabels = new String[HudState.EQ_COUNT];
        for (int i = 0; i < HudState.EQ_COUNT; i++) {
            eqLabels[i] = HudState.eqStyleLabel(i);
        }
        eqCard.addView(makeSegmentedRow(eqLabels, savedEqStyle, idx -> {
            prefs.edit().putInt(MainActivity.KEY_EQ_STYLE, HudState.clampEqStyle(idx)).apply();
            host.onSettingsChanged(false);
        }));
        page.addView(eqCard, makeRowParams(0));

        return page;
    }

    private View buildDrivingTab() {
        LinearLayout page = makePageColumn();

        // Row 1: Powertrain + Traffic Mode
        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        page.addView(topRow, makeRowParams(dp(7)));

        LinearLayout ptCard = makeSectionCard("차종 표시");
        int curPt = prefs.getInt(MainActivity.KEY_PT, HudState.PT_AUTO);
        int ptIdx = curPt == HudState.PT_EV ? 1 : (curPt == HudState.PT_ICE ? 2 : 0);
        ptCard.addView(makeSegmentedRow(new String[]{"자동", "EV", "ICE 내연"}, ptIdx, idx -> {
            int val = idx == 1 ? HudState.PT_EV : (idx == 2 ? HudState.PT_ICE : HudState.PT_AUTO);
            prefs.edit().putInt(MainActivity.KEY_PT, val).apply();
            host.onSettingsChanged(false);
        }));
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        ptLp.rightMargin = dp(8);
        topRow.addView(ptCard, ptLp);

        LinearLayout trCard = makeSectionCard("주변 차량 표시");
        int curTr = prefs.getInt(MainActivity.KEY_TRAFFIC_MODE, HudState.TRAFFIC_CLEAN);
        int trIdx = curTr == HudState.TRAFFIC_WIDE ? 1 : 0;
        trCard.addView(makeSegmentedRow(new String[]{"깔끔형 (인접 1차로)", "광역형 (1~2차로)"}, trIdx, idx -> {
            int val = idx == 1 ? HudState.TRAFFIC_WIDE : HudState.TRAFFIC_CLEAN;
            prefs.edit().putInt(MainActivity.KEY_TRAFFIC_MODE, val).apply();
            host.onSettingsChanged(false);
        }));
        topRow.addView(trCard, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f));

        // Row 2: Reality View (UDP 7707 RVB1 / SSE :7001)
        LinearLayout rvCard = makeSectionCard("리얼리티뷰 3D 씬 (UDP 7707 RVB1 / SSE :7001)");
        boolean rvOn = prefs.getBoolean(MainActivity.KEY_REALITY_VIEW, true);
        int rvSc = prefs.getInt(MainActivity.KEY_RV_DEMO_SCENARIO, 3);
        rvCard.addView(makeToggleRow(
                "리얼리티뷰 주행화면 사용 (기본 ON)",
                "다차종·대향차·보행자·바닥 화살표·신호등·정지선 표시 · 상태: " + host.realityViewStatusText(),
                rvOn,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_REALITY_VIEW, checked).apply();
                    host.onSettingsChanged(false);
                }), makeRowParams(dp(6)));
        int rvIdx = (rvSc == 0) ? 1 : (rvSc == 1 ? 2 : (rvSc == 2 ? 3 : (rvSc < 0 ? 4 : 0)));
        rvCard.addView(makeSegmentedRow(new String[]{"자동순환", "교차로정지", "차선변경", "보행자/BSM", "기존데모"}, rvIdx, idx -> {
            int val = (idx == 1) ? 0 : (idx == 2 ? 1 : (idx == 3 ? 2 : (idx == 4 ? -1 : 3)));
            prefs.edit().putInt(MainActivity.KEY_RV_DEMO_SCENARIO, val).apply();
            host.onSettingsChanged(false);
        }));
        page.addView(rvCard, makeRowParams(dp(7)));

        // Row 2.5: Carrot Vision (WebRTC) native road camera stream
        LinearLayout cvCard = makeSectionCard("당근비전 실시간 카메라 (WebRTC)");
        boolean cvOn = prefs.getBoolean(MainActivity.KEY_CARROT_VISION, false);
        boolean cvTakeover = prefs.getBoolean(MainActivity.KEY_CARROT_VISION_TAKEOVER, false);
        boolean cvAr = prefs.getBoolean(MainActivity.KEY_CARROT_VISION_AR, true);
        String cvStatus = host.carrotVisionStatusText();
        cvCard.addView(makeToggleRow(
                "D단 주행 중에만 당근비전 영상 표시 (964×604 H.264)",
                "콤마 CarrotVisionEnabled=1 필요 · 상태: " + cvStatus,
                cvOn,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_CARROT_VISION, checked).apply();
                    host.onSettingsChanged(false);
                }), makeRowParams(dp(6)));
        cvCard.addView(makeToggleRow(
                "주행 라인 · 앞차 인식 마커 표시 (AR 오버레이)",
                "주행 경로, 차선, 도로 경계선 및 앞차(레이더/비전) 거리 마커를 영상 위에 표시합니다",
                cvAr,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_CARROT_VISION_AR, checked).apply();
                    host.onSettingsChanged(false);
                }), makeRowParams(dp(6)));
        cvCard.addView(makeToggleRow(
                "다른 기기 시청 중 강제 전환 (Takeover)",
                "웹당근 등 다른 클라이언트가 점유 중일 때(409) 이 HUD로 가져옵니다",
                cvTakeover,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_CARROT_VISION_TAKEOVER, checked).apply();
                    host.onSettingsChanged(false);
                }));
        page.addView(cvCard, makeRowParams(dp(7)));

        // Row 3: 3D Car Model + Body Color Swatches
        LinearLayout carCard = makeSectionCard("3D 차량 모델 · 차체 색상");
        boolean curCar3d = prefs.getBoolean(MainActivity.KEY_CAR3D, true);

        final LinearLayout swatchRow = new LinearLayout(activity);
        swatchRow.setOrientation(LinearLayout.HORIZONTAL);
        swatchRow.setAlpha(curCar3d ? 1.0f : 0.45f);

        View car3dToggle = makeToggleRow(
                "실시간 3D 니로 EV 모델 (OpenGL)",
                "끄면 가벼운 2D 차량 그래픽으로 표시됩니다",
                curCar3d,
                checked -> {
                    swatchRow.setAlpha(checked ? 1.0f : 0.45f);
                    prefs.edit().putBoolean(MainActivity.KEY_CAR3D, checked).apply();
                    host.onSettingsChanged(false);
                });
        carCard.addView(car3dToggle, makeRowParams(dp(7)));

        int curCol = Math.max(0, Math.min(4, prefs.getInt(MainActivity.KEY_CAR3D_COLOR, 0)));
        final LinearLayout[] swatchBtns = new LinearLayout[CAR_COLOR_NAMES.length];
        for (int i = 0; i < CAR_COLOR_NAMES.length; i++) {
            final int colIdx = i;
            LinearLayout sw = makeColorSwatch(CAR_COLOR_NAMES[i], CAR_COLOR_HEX[i], i == curCol);
            sw.setOnClickListener(v -> {
                for (int k = 0; k < swatchBtns.length; k++) {
                    styleColorSwatch(swatchBtns[k], k == colIdx);
                }
                prefs.edit().putInt(MainActivity.KEY_CAR3D_COLOR, colIdx).apply();
                host.onSettingsChanged(false);
            });
            swatchBtns[i] = sw;
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i < CAR_COLOR_NAMES.length - 1) sLp.rightMargin = dp(6);
            swatchRow.addView(sw, sLp);
        }
        carCard.addView(swatchRow);
        page.addView(carCard, makeRowParams(dp(7)));

        // Row 4: Top Status / FPS Pill
        boolean curPill = prefs.getBoolean(MainActivity.KEY_STATUS_PILL, true);
        page.addView(makeToggleRow(
                "상단 연결 · FPS 배지 표시",
                "화면 상단 중앙에 연결 상태 및 FPS 배지를 표시합니다",
                curPill,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_STATUS_PILL, checked).apply();
                    host.onSettingsChanged(false);
                }), makeRowParams(0));

        return page;
    }

    private View buildNetworkTab() {
        LinearLayout page = makePageColumn();

        // Card 1: Live telemetry connection summary
        LinearLayout statusCard = makeSectionCard("실시간 연결 상태");
        HudState st = host.snapshotTelemetry();
        LinearLayout cols = new LinearLayout(activity);
        cols.setOrientation(LinearLayout.HORIZONTAL);

        String hubLine = String.format(Locale.US, "헤드유닛: %s\n주소: %s · %.1f Hz",
                st.hubConnected ? "연결됨" : "대기중",
                (st.hubIp != null && !st.hubIp.isEmpty()) ? st.hubIp : "자동탐색",
                st.hubHz);
        TextView tvHub = new TextView(activity);
        tvHub.setText(hubLine);
        tvHub.setTextColor(C_TEXT_SEC);
        tvHub.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12.5f));
        tvHub.setPadding(dp(10), dp(8), dp(10), dp(8));
        tvHub.setBackground(makeRoundRect(C_INPUT_BG, C_CARD_BORDER, dp(1), dp(10)));
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        c1.rightMargin = dp(8);
        cols.addView(tvHub, c1);

        String commaLine = String.format(Locale.US, "콤마 3X: %s\n주소: %s · %.1f Hz",
                st.commaDirectConnected ? "직결" : (st.commaConnected ? "경유" : "미연결"),
                (st.commaIp != null && !st.commaIp.isEmpty()) ? st.commaIp : "-",
                st.commaHz);
        TextView tvComma = new TextView(activity);
        tvComma.setText(commaLine);
        tvComma.setTextColor(C_TEXT_SEC);
        tvComma.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12.5f));
        tvComma.setPadding(dp(10), dp(8), dp(10), dp(8));
        tvComma.setBackground(makeRoundRect(C_INPUT_BG, C_CARD_BORDER, dp(1), dp(10)));
        cols.addView(tvComma, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusCard.addView(cols, makeRowParams(dp(6)));

        TextView tvWeb = new TextView(activity);
        tvWeb.setText(String.format(Locale.US, "웹 테스트 콘솔: http://%s:%d",
                HudDebugWebServer.getLocalIpv4(), HudDebugWebServer.PORT));
        tvWeb.setTextColor(C_TEXT_MUTED);
        tvWeb.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12f));
        statusCard.addView(tvWeb);
        page.addView(statusCard, makeRowParams(dp(7)));

        // Card 2: Comma Direct WebSocket toggle
        boolean commaDirect = prefs.getBoolean(MainActivity.KEY_COMMA_DIRECT, true);
        page.addView(makeToggleRow(
                "콤마 3X WebSocket 직결 (초저지연 3D 주행)",
                "헤드유닛 경유 대신 콤마 3X에 직접 연결해 차선 · 주변차량 지연을 줄입니다",
                commaDirect,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_COMMA_DIRECT, checked).apply();
                    host.onSettingsChanged(false);
                }), makeRowParams(dp(7)));

        // Card 3: Manual IPs
        LinearLayout ipCard = makeSectionCard("수동 IP 설정 (비워두면 UDP :8767 자동탐색 · 비콘 사용)");
        LinearLayout ipInputs = new LinearLayout(activity);
        ipInputs.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout hubBox = new LinearLayout(activity);
        hubBox.setOrientation(LinearLayout.VERTICAL);
        TextView lblHub = makeSmallLabel("헤드유닛 IP");
        etHub = makeStyledEditText(prefs.getString(MainActivity.KEY_HUB_IP, ""),
                "자동탐색 (예: 192.168.43.10)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hubBox.addView(lblHub);
        hubBox.addView(etHub);
        LinearLayout.LayoutParams hbLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        hbLp.rightMargin = dp(8);
        ipInputs.addView(hubBox, hbLp);

        LinearLayout commaBox = new LinearLayout(activity);
        commaBox.setOrientation(LinearLayout.VERTICAL);
        TextView lblComma = makeSmallLabel("콤마 3X IP");
        etComma = makeStyledEditText(prefs.getString(MainActivity.KEY_COMMA_IP, ""),
                "자동 비콘 (예: 192.168.43.55)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        commaBox.addView(lblComma);
        commaBox.addView(etComma);
        ipInputs.addView(commaBox, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ipCard.addView(ipInputs, makeRowParams(dp(6)));

        LinearLayout ipBtnRow = new LinearLayout(activity);
        ipBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        ipBtnRow.setGravity(Gravity.END);
        TextView btnClearIp = makeActionButton("자동탐색으로 초기화", false, () -> {
            etHub.setText("");
            etComma.setText("");
            prefs.edit()
                    .putString(MainActivity.KEY_HUB_IP, "")
                    .putString(MainActivity.KEY_COMMA_IP, "")
                    .apply();
            host.onSettingsChanged(false);
            Toast.makeText(activity, "자동탐색으로 전환했습니다", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.rightMargin = dp(8);
        ipBtnRow.addView(btnClearIp, clp);

        TextView btnApplyIp = makeActionButton("IP 적용", true, () -> {
            commitPendingTextInputs(true);
            Toast.makeText(activity, "네트워크 설정이 적용되었습니다", Toast.LENGTH_SHORT).show();
        });
        btnApplyIp.setMinimumWidth(dp(96));
        ipBtnRow.addView(btnApplyIp);
        ipCard.addView(ipBtnRow);

        page.addView(ipCard, makeRowParams(0));
        return page;
    }

    private View buildSystemTab() {
        LinearLayout page = makePageColumn();

        // Card 1: Standby on screen off
        boolean standby = prefs.getBoolean(MainActivity.KEY_STANDBY, true);
        page.addView(makeToggleRow(
                "시동 OFF 수신 시 절전 대기화면",
                "차량 시동이 꺼지면 화면을 절전 대기 상태로 전환합니다",
                standby,
                checked -> {
                    prefs.edit().putBoolean(MainActivity.KEY_STANDBY, checked).apply();
                    host.onSettingsChanged(false);
                }), makeRowParams(dp(10)));

        // Card 2: Boot / Home Launcher
        LinearLayout bootCard = makeSectionCard("부팅 자동 실행 · 홈 런처");
        boolean lowRam = host.isLowRamDevice() && Build.VERSION.SDK_INT >= 29;
        if (!lowRam) {
            boolean hasOverlayPerm = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(activity);
            bootCard.addView(makeToggleRow(
                    "부팅 시 자동 전체화면 실행",
                    hasOverlayPerm ? "다른 앱 위에 표시 권한 허용됨" : "권한 필요: 활성화 시 권한 설정 화면으로 이동합니다",
                    prefs.getBoolean(MainActivity.KEY_AUTO_START, false),
                    checked -> {
                        prefs.edit().putBoolean(MainActivity.KEY_AUTO_START, checked).apply();
                        if (checked && Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(activity)) {
                            host.showOverlayPermissionDialog();
                        }
                    }), makeRowParams(dp(8)));
        }

        boolean isDefHome = host.isCurrentDefaultHome();
        TextView homeStatus = new TextView(activity);
        homeStatus.setText(isDefHome
                ? "기본 홈 앱 모드: 활성 ✓  (HUD 좌측 🏠 버튼으로 T88 기본 런처 전환)"
                : "기본 홈 앱 모드: 미설정  (HKG HUD Display를 기본 홈으로 선택하면 부팅 직후 자동 실행)");
        homeStatus.setTextColor(isDefHome ? 0xFF86EFAC : C_TEXT_MUTED);
        homeStatus.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12f));
        bootCard.addView(homeStatus, makeRowParams(dp(8)));

        LinearLayout homeBtns = new LinearLayout(activity);
        homeBtns.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnHome = makeActionButton("기본 홈 앱 선택 열기", false, host::openHomeSettings);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        hLp.rightMargin = dp(8);
        homeBtns.addView(btnHome, hLp);

        TextView btnLauncher = makeActionButton("T88 기본 런처 열기", false, host::openStockLauncher);
        homeBtns.addView(btnLauncher, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bootCard.addView(homeBtns);
        page.addView(bootCard, makeRowParams(dp(10)));

        // Card 3: GitHub OTA Updates
        LinearLayout updCard = makeSectionCard("GitHub 자동 업데이트");
        updCard.addView(makeToggleRow(
                "GitHub 자동 업데이트 확인 (주차 시 안내)",
                "주차 상태에서 새 릴리즈가 감지되면 설치 안내를 표시합니다",
                prefs.getBoolean(MainActivity.KEY_AUTO_UPDATE, true),
                checked -> prefs.edit().putBoolean(MainActivity.KEY_AUTO_UPDATE, checked).apply()),
                makeRowParams(dp(8)));

        String verLine = appUpdater != null
                ? String.format(Locale.US, "현재 버전: v%s (%d) · %s",
                        appUpdater.getLocalVersionName(), appUpdater.getLocalVersionCode(), appUpdater.getStatusText())
                : "업데이터 초기화 안 됨";
        TextView tvVerInfo = new TextView(activity);
        tvVerInfo.setText(verLine);
        tvVerInfo.setTextColor(C_TEXT_SEC);
        tvVerInfo.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12f));
        updCard.addView(tvVerInfo, makeRowParams(dp(8)));

        LinearLayout repoRow = new LinearLayout(activity);
        repoRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout repoCol = new LinearLayout(activity);
        repoCol.setOrientation(LinearLayout.VERTICAL);
        repoCol.addView(makeSmallLabel("저장소 (owner/repo)"));
        etUpdateRepo = makeStyledEditText(prefs.getString(MainActivity.KEY_UPDATE_REPO, AppUpdater.DEFAULT_REPO),
                AppUpdater.DEFAULT_REPO,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        repoCol.addView(etUpdateRepo);
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f);
        rcLp.rightMargin = dp(8);
        repoRow.addView(repoCol, rcLp);

        LinearLayout brCol = new LinearLayout(activity);
        brCol.setOrientation(LinearLayout.VERTICAL);
        brCol.addView(makeSmallLabel("브랜치"));
        etUpdateBranch = makeStyledEditText(prefs.getString(MainActivity.KEY_UPDATE_BRANCH, AppUpdater.DEFAULT_BRANCH),
                AppUpdater.DEFAULT_BRANCH,
                InputType.TYPE_CLASS_TEXT);
        brCol.addView(etUpdateBranch);
        repoRow.addView(brCol, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        updCard.addView(repoRow, makeRowParams(dp(10)));

        LinearLayout updBtnRow = new LinearLayout(activity);
        updBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView btnApplyRepo = makeActionButton("저장소 적용", false, () -> {
            commitPendingTextInputs(false);
            Toast.makeText(activity, "업데이트 저장소 설정이 저장되었습니다", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.rightMargin = dp(8);
        updBtnRow.addView(btnApplyRepo, arLp);

        AppUpdater.UpdateInfo curAvail = appUpdater != null ? appUpdater.getLatestAvailable() : null;
        final TextView btnCheckUpdate = makeActionButton(
                curAvail != null
                        ? ("새 버전 v" + curAvail.versionName + " 다운로드 · 설치")
                        : "GitHub 지금 업데이트 확인",
                true,
                null);
        btnCheckUpdate.setOnClickListener(v -> {
            if (appUpdater == null) return;
            commitPendingTextInputs(false);

            AppUpdater.UpdateInfo ready = appUpdater.getLatestAvailable();
            if (ready != null && !ready.apkUrl.isEmpty()) {
                host.showUpdateAvailableDialog(ready);
                return;
            }
            btnCheckUpdate.setEnabled(false);
            btnCheckUpdate.setAlpha(0.6f);
            btnCheckUpdate.setText("GitHub 확인 중...");
            appUpdater.checkForUpdateAsync(null, (ok, found, msg) -> uiHandler.post(() -> {
                if (activity.isFinishing()) return;
                btnCheckUpdate.setEnabled(true);
                btnCheckUpdate.setAlpha(1.0f);
                host.onAvailableUpdateChanged(found != null ? found.versionName : "");
                if (found != null) {
                    btnCheckUpdate.setText("새 버전 v" + found.versionName + " 다운로드 · 설치");
                    host.showUpdateAvailableDialog(found);
                } else {
                    btnCheckUpdate.setText("GitHub 지금 업데이트 확인");
                    Toast.makeText(activity, msg != null ? msg : "확인 완료", Toast.LENGTH_LONG).show();
                }
            }));
        });
        updBtnRow.addView(btnCheckUpdate, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        updCard.addView(updBtnRow);

        page.addView(updCard, makeRowParams(0));
        return page;
    }

    private void commitPendingTextInputs(boolean forceRuntimeApply) {
        if (committedOnDismiss && !forceRuntimeApply) return;
        String newHub = etHub != null ? etHub.getText().toString().trim()
                : prefs.getString(MainActivity.KEY_HUB_IP, "");
        String newComma = etComma != null ? etComma.getText().toString().trim()
                : prefs.getString(MainActivity.KEY_COMMA_IP, "");
        String newRepo = etUpdateRepo != null ? etUpdateRepo.getText().toString().trim()
                : prefs.getString(MainActivity.KEY_UPDATE_REPO, AppUpdater.DEFAULT_REPO);
        String newBranch = etUpdateBranch != null ? etUpdateBranch.getText().toString().trim()
                : prefs.getString(MainActivity.KEY_UPDATE_BRANCH, AppUpdater.DEFAULT_BRANCH);
        if (newRepo.isEmpty()) newRepo = AppUpdater.DEFAULT_REPO;
        if (newBranch.isEmpty()) newBranch = AppUpdater.DEFAULT_BRANCH;

        String oldHub = prefs.getString(MainActivity.KEY_HUB_IP, "");
        String oldComma = prefs.getString(MainActivity.KEY_COMMA_IP, "");
        String oldRepo = prefs.getString(MainActivity.KEY_UPDATE_REPO, AppUpdater.DEFAULT_REPO);
        String oldBranch = prefs.getString(MainActivity.KEY_UPDATE_BRANCH, AppUpdater.DEFAULT_BRANCH);

        boolean changed = !TextUtils.equals(newHub, oldHub)
                || !TextUtils.equals(newComma, oldComma)
                || !TextUtils.equals(newRepo, oldRepo)
                || !TextUtils.equals(newBranch, oldBranch);

        if (changed || forceRuntimeApply) {
            prefs.edit()
                    .putString(MainActivity.KEY_HUB_IP, newHub)
                    .putString(MainActivity.KEY_COMMA_IP, newComma)
                    .putString(MainActivity.KEY_UPDATE_REPO, newRepo)
                    .putString(MainActivity.KEY_UPDATE_BRANCH, newBranch)
                    .apply();
            if (appUpdater != null) {
                appUpdater.configure(newRepo, newBranch);
            }
            host.onSettingsChanged(false);
        }
        if (!forceRuntimeApply) {
            committedOnDismiss = true;
        }
    }

    private LinearLayout makePageColumn() {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        return col;
    }

    private LinearLayout makeSectionCard(String title) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundRect(C_CARD_BG, C_CARD_BORDER, dp(1), dp(12)));
        card.setPadding(dp(12), dp(8), dp(12), dp(9));

        TextView lbl = new TextView(activity);
        lbl.setText(title);
        lbl.setTextColor(C_TEXT_MUTED);
        lbl.setTypeface(Typeface.DEFAULT_BOLD);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(11.5f));
        lbl.setPadding(0, 0, 0, dp(6));
        card.addView(lbl);
        return card;
    }

    private LinearLayout makeSegmentedRow(String[] labels, int initialIdx, IntConsumer onSelect) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final TextView[] pills = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView pill = new TextView(activity);
            pill.setText(labels[i]);
            pill.setGravity(Gravity.CENTER);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12.5f));
            pill.setMinimumHeight(dp(35));
            pill.setPadding(dp(8), dp(6), dp(8), dp(6));
            pill.setSingleLine(true);
            pill.setEllipsize(TextUtils.TruncateAt.END);
            styleSegPill(pill, i == initialIdx);
            pill.setOnClickListener(v -> {
                for (int k = 0; k < pills.length; k++) {
                    styleSegPill(pills[k], k == idx);
                }
                if (onSelect != null) onSelect.accept(idx);
            });
            pills[i] = pill;
            LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i < labels.length - 1) pLp.rightMargin = dp(6);
            row.addView(pill, pLp);
        }
        return row;
    }

    private void styleSegPill(TextView pill, boolean active) {
        pill.setTextColor(active ? Color.WHITE : C_TEXT_SEC);
        pill.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        pill.setBackground(makeRoundRect(
                active ? C_ACCENT : C_PILL_BG,
                active ? C_ACCENT : C_PILL_BORDER,
                dp(1),
                dp(10)));
    }

    private LinearLayout makeThemeTile(String name, String tag, int accentRgb, boolean selected) {
        LinearLayout tile = new LinearLayout(activity);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setMinimumHeight(dp(36));
        tile.setPadding(dp(9), dp(5), dp(9), dp(5));

        View dot = new View(activity);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(accentRgb);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dLp.rightMargin = dp(8);
        tile.addView(dot, dLp);

        LinearLayout textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView tvName = new TextView(activity);
        tvName.setText(name);
        tvName.setTextColor(C_TEXT_PRI);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12.5f));
        tvName.setSingleLine(true);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(tvName);

        TextView tvTag = new TextView(activity);
        tvTag.setText(tag);
        tvTag.setTextColor(C_TEXT_DIM);
        tvTag.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(10.5f));
        tvTag.setSingleLine(true);
        textCol.addView(tvTag);

        tile.addView(textCol, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        styleThemeTile(tile, selected);
        return tile;
    }

    private void styleThemeTile(LinearLayout tile, boolean selected) {
        tile.setBackground(makeRoundRect(
                selected ? 0xFF172B4D : C_PILL_BG,
                selected ? C_ACCENT : C_PILL_BORDER,
                selected ? dp(1.5f) : dp(1),
                dp(10)));
    }

    private LinearLayout makeToggleRow(String title, String subtitle, boolean initialChecked,
                                       BoolConsumer onToggle) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(makeRoundRect(C_CARD_BG, C_CARD_BORDER, dp(1), dp(12)));
        row.setPadding(dp(12), dp(7), dp(12), dp(7));
        row.setMinimumHeight(dp(42));

        LinearLayout textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView tvTitle = new TextView(activity);
        tvTitle.setText(title);
        tvTitle.setTextColor(C_TEXT_PRI);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(13.5f));
        textCol.addView(tvTitle);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(activity);
            tvSub.setText(subtitle);
            tvSub.setTextColor(C_TEXT_MUTED);
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(11.5f));
            tvSub.setPadding(0, dp(2), 0, 0);
            textCol.addView(tvSub);
        }

        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.rightMargin = dp(12);
        row.addView(textCol, tcLp);

        // Custom high-contrast pill switch
        final FrameLayout swTrack = new FrameLayout(activity);
        final View swThumb = new View(activity);
        GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setShape(GradientDrawable.OVAL);
        thumbBg.setColor(Color.WHITE);
        swThumb.setBackground(thumbBg);

        int trackW = dp(50);
        int trackH = dp(28);
        int thumbSize = dp(22);
        int pad = dp(3);
        FrameLayout.LayoutParams thLp = new FrameLayout.LayoutParams(thumbSize, thumbSize, Gravity.CENTER_VERTICAL);
        swTrack.addView(swThumb, thLp);
        row.addView(swTrack, new LinearLayout.LayoutParams(trackW, trackH));

        final boolean[] state = {initialChecked};
        applySwitchVisual(swTrack, swThumb, state[0], trackW, thumbSize, pad);

        row.setOnClickListener(v -> {
            state[0] = !state[0];
            applySwitchVisual(swTrack, swThumb, state[0], trackW, thumbSize, pad);
            if (onToggle != null) onToggle.accept(state[0]);
        });
        return row;
    }

    private void applySwitchVisual(FrameLayout track, View thumb, boolean on,
                                   int trackW, int thumbSize, int pad) {
        track.setBackground(makeRoundRect(
                on ? C_ACCENT : C_TOGGLE_OFF,
                on ? C_ACCENT : C_PILL_BORDER,
                dp(1),
                dp(999)));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) thumb.getLayoutParams();
        lp.leftMargin = on ? (trackW - thumbSize - pad) : pad;
        thumb.setLayoutParams(lp);
    }

    private LinearLayout makeColorSwatch(String label, int colorHex, boolean selected) {
        LinearLayout sw = new LinearLayout(activity);
        sw.setOrientation(LinearLayout.HORIZONTAL);
        sw.setGravity(Gravity.CENTER);
        sw.setMinimumHeight(dp(35));
        sw.setPadding(dp(6), dp(6), dp(6), dp(6));

        View circle = new View(activity);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(colorHex);
        gd.setStroke(dp(1), 0x80FFFFFF);
        circle.setBackground(gd);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        cLp.rightMargin = dp(6);
        sw.addView(circle, cLp);

        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(C_TEXT_PRI);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12f));
        tv.setSingleLine(true);
        sw.addView(tv);

        styleColorSwatch(sw, selected);
        return sw;
    }

    private void styleColorSwatch(LinearLayout sw, boolean selected) {
        sw.setBackground(makeRoundRect(
                selected ? 0xFF172B4D : C_PILL_BG,
                selected ? C_ACCENT : C_PILL_BORDER,
                selected ? dp(1.5f) : dp(1),
                dp(10)));
    }

    private TextView makeSmallLabel(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(C_TEXT_MUTED);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(11.5f));
        tv.setPadding(dp(2), 0, 0, dp(4));
        return tv;
    }

    private EditText makeStyledEditText(String value, String hint, int inputType) {
        EditText et = new EditText(activity);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_DONE);
        et.setText(value != null ? value : "");
        et.setHint(hint);
        et.setTextColor(C_TEXT_PRI);
        et.setHintTextColor(C_TEXT_DIM);
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12.5f));
        et.setMinimumHeight(dp(36));
        et.setPadding(dp(10), dp(6), dp(10), dp(6));
        et.setBackground(makeRoundRect(C_INPUT_BG, C_INPUT_BORDER, dp(1), dp(9)));
        return et;
    }

    private TextView makeActionButton(String text, boolean primary, Runnable onClick) {
        TextView btn = new TextView(activity);
        btn.setText(text);
        btn.setGravity(Gravity.CENTER);
        btn.setTextColor(primary ? Color.WHITE : C_TEXT_SEC);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12.5f));
        btn.setMinimumHeight(dp(36));
        btn.setPadding(dp(14), dp(6), dp(14), dp(6));
        btn.setSingleLine(true);
        btn.setBackground(makeRoundRect(
                primary ? C_ACCENT : C_PILL_BG,
                primary ? C_ACCENT : C_PILL_BORDER,
                dp(1),
                dp(10)));
        if (onClick != null) {
            btn.setOnClickListener(v -> onClick.run());
        }
        return btn;
    }

    private LinearLayout.LayoutParams makeRowParams(int bottomMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = bottomMargin;
        return lp;
    }

    private GradientDrawable makeRoundRect(int fillColor, int strokeColor, int strokePx, float radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(radiusPx);
        gd.setColor(fillColor);
        if (strokePx > 0) {
            gd.setStroke(strokePx, strokeColor);
        }
        return gd;
    }

    private static void applyImmersiveFlags(View decor) {
        if (decor == null) return;
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
        );
    }
}
