package dev.amautomix.diagnostics;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** MIUIX-styled AutoMix settings UI, launchable both from Apple Music's
 *  top-level Settings entry and from the module's launcher icon. */
public final class SettingsActivity extends Activity {
    private static final String APP_DIAG_LOG =
            "/sdcard/Android/data/com.apple.android.music/files/amautomix.log";
    private static final String APP_SETTINGS_MIRROR =
            "/sdcard/Android/data/com.apple.android.music/files/amautomix_settings.txt";

    private static final String[] ENGINE_LABELS = {
            "SoXR VHQ（默认推荐）",
            "Kaiser-Windowed Sinc（轻量低延迟）"
    };
    private static final String[] ENGINE_SHORT = {"SoXR VHQ", "Kaiser Sinc"};
    private static final String[] ENGINE_VALUES = {
            ModuleSettings.ENGINE_SOXR,
            ModuleSettings.ENGINE_KAISER
    };

    private static final String[] RATE_LABELS = {
            "自动（非独占跟随系统 / 独占默认 96 kHz）",
            "44.1 kHz", "48 kHz", "88.2 kHz", "96 kHz", "176.4 kHz", "192 kHz"
    };
    private static final String[] RATE_SHORT = {
            "自动", "44.1 kHz", "48 kHz", "88.2 kHz", "96 kHz", "176.4 kHz", "192 kHz"
    };
    private static final int[] RATE_VALUES = {
            ModuleSettings.RATE_AUTO,
            ModuleSettings.RATE_44100, ModuleSettings.RATE_48000,
            ModuleSettings.RATE_88200, ModuleSettings.RATE_96000,
            ModuleSettings.RATE_176400, ModuleSettings.RATE_192000
    };

    private static final String[] AUTOMIX_MODE_LABELS = {
            "26 核心（默认 · 经典乐段质感好，支持曲目略少/跨风格较弱）",
            "27 核心（27.2.1 · 贴合新数据/新增 10 种风格，部分老歌可能偏激进）",
            "安卓原生（关闭 AutoMix · 使用 Apple Music 原生切歌）"
    };
    private static final String[] AUTOMIX_MODE_SHORT = {"26 核心", "27 核心", "安卓原生"};
    private static final String[] AUTOMIX_MODE_SUMMARY = {
            "macOS 26 原版：经典滤波过渡质感好；支持曲目偏少，跨风格较弱（切歌生效）",
            "macOS 27.2.1：尾段锚定更贴合新数据、风格更广；少数曲目可能偏激进（切歌生效）",
            "已关闭 AutoMix，使用安卓 Apple Music 原生切歌（切歌生效）"
    };
    private static final String[] AUTOMIX_MODE_VALUES = {
            ModuleSettings.MODE_26,
            ModuleSettings.MODE_27,
            ModuleSettings.MODE_NATIVE
    };

    private static final String[] BITS_LABELS = {
            "自动（跟随源/设备）",
            "16-bit",
            "24-bit（系统通道 Float32）",
            "Float32 / 32-bit（免 int24 转换）"
    };
    private static final String[] BITS_SHORT = {"自动", "16-bit", "24-bit", "Float32"};
    private static final String[] BITS_VALUES = {"auto", "16", "24", "32"};

    private static volatile SharedPreferences remotePrefs;
    private static volatile boolean xposedServiceBound;
    private static volatile boolean serviceListenerRegistered;

    private Palette palette;
    private float density;
    private SharedPreferences preferences;

    private View statusDotView;
    private TextView runtimeStatusTitleView;
    private TextView runtimeStatusDetailView;
    private View autoMixModeRow;
    private TextView autoMixModeValueView;
    private TextView autoMixModeSummaryView;
    private Switch hqResampleSwitch;
    private View hqResampleRow;
    private TextView hqResampleSummaryView;
    private Switch exclusiveSwitch;
    private View exclusiveRow;
    private TextView exclusiveStatusView;
    private View engineRow;
    private TextView engineValueView;
    private View rateRow;
    private TextView rateValueView;
    private View bitsRow;
    private TextView bitsValueView;
    private TextView exportStatusView;
    private View exportRow;

    private int selectedAutoMixModeIdx;
    private int selectedEngineIdx;
    private int selectedRateIdx;
    private int selectedBitsIdx;

    private boolean updatingUi;
    private boolean coreRunning;
    private boolean coreProbeTimedOut;
    private boolean coreExclusiveActive;
    private boolean coreBitPerfectActive;
    private String coreExclusiveMode = "none";
    private boolean coreUsbGranted;
    private String coreVersion;
    private String lastExclusiveNote;
    private String detectedDacName;
    private AudioManager audioManager;
    private AudioDeviceCallback dacCallback;
    private BroadcastReceiver statusReceiver;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable probeTimeoutTask = () -> {
        if (!coreRunning) {
            coreProbeTimedOut = true;
            refreshModuleStatusBanner();
            refreshDacAndExclusiveUi(false);
        }
    };

    private static final class Palette {
        final boolean dark;
        final int background;
        final int surface;
        final int surfaceVariant;
        final int primary;
        final int onSurface;
        final int onSurfaceSecondary;
        final int sectionTitle;
        final int disabledText;
        final int divider;
        final int ripple;
        final int trackOff;
        final int okGreen;
        final int warnOrange;
        final int errRed;

        Palette(boolean dark) {
            this.dark = dark;
            if (dark) {
                this.background = 0xFF000000;
                this.surface = 0xFF1C1C1E;
                this.surfaceVariant = 0xFF2C2C2E;
                this.primary = 0xFFFF6B83;
                this.onSurface = 0xFFF5F5F7;
                this.onSurfaceSecondary = 0xFF98989F;
                this.sectionTitle = 0xFF8E8E93;
                this.disabledText = 0xFF636366;
                this.divider = 0x1AFFFFFF;
                this.ripple = 0x22FFFFFF;
                this.trackOff = 0xFF3A3A3C;
                this.okGreen = 0xFF4CD964;
                this.warnOrange = 0xFFFF9F0A;
                this.errRed = 0xFFFF453A;
            } else {
                this.background = 0xFFF7F7F7;
                this.surface = 0xFFFFFFFF;
                this.surfaceVariant = 0xFFEFEFF4;
                this.primary = 0xFFC91D40;
                this.onSurface = 0xFF1C1C1E;
                this.onSurfaceSecondary = 0xFF6E6E73;
                this.sectionTitle = 0xFF7A7A82;
                this.disabledText = 0xFFA0A0A8;
                this.divider = 0x12000000;
                this.ripple = 0x18000000;
                this.trackOff = 0xFFDCDCE0;
                this.okGreen = 0xFF2E7D32;
                this.warnOrange = 0xFFEF6C00;
                this.errRed = 0xFFC62828;
            }
        }
    }

    @Override protected void onCreate(Bundle state) {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(state);
        density = getResources().getDisplayMetrics().density;
        palette = new Palette(resolveNightMode());
        applySystemBars();

        preferences = getSharedPreferences(ModuleSettings.PREFS, 0);
        var snapshot = ModuleSettings.read(preferences);
        selectedAutoMixModeIdx = autoMixModeIndex(snapshot.autoMixMode());
        selectedEngineIdx = ModuleSettings.ENGINE_KAISER.equalsIgnoreCase(snapshot.resampleEngine()) ? 1 : 0;
        selectedRateIdx = 0;
        for (int i = 0; i < RATE_VALUES.length; i++) {
            if (RATE_VALUES[i] == snapshot.presetRate()) { selectedRateIdx = i; break; }
        }
        selectedBitsIdx = 0;
        for (int i = 0; i < BITS_VALUES.length; i++) {
            if (BITS_VALUES[i].equalsIgnoreCase(snapshot.outputBits())) { selectedBitsIdx = i; break; }
        }

        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(palette.background);

        // Top navigation bar + MIUIX large title header.
        root.addView(buildTopBar());

        var scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_ALWAYS);

        var content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(4), dp(12), dp(28));

        // Large MIUIX page title.
        var titleBlock = new LinearLayout(this);
        titleBlock.setOrientation(LinearLayout.VERTICAL);
        titleBlock.setPadding(dp(14), dp(2), dp(14), dp(14));

        var title = new TextView(this);
        title.setText("AutoMix");
        title.setTextSize(30);
        title.setTextColor(palette.onSurface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleBlock.addView(title);

        var version = new TextView(this);
        version.setText("版本 " + readVersionName());
        version.setTextSize(13);
        version.setTextColor(palette.onSurfaceSecondary);
        version.setPadding(0, dp(3), 0, 0);
        titleBlock.addView(version);
        content.addView(titleBlock);

        // 1. Runtime status card.
        content.addView(buildStatusCard());

        // 2. AutoMix & HQ Resampling card.
        content.addView(buildSectionTitle("混音与音频引擎"));
        var mixCard = buildCard();

        var autoMixHolder = buildPickerRow(
                "AutoMix 模式",
                AUTOMIX_MODE_SUMMARY[selectedAutoMixModeIdx],
                AUTOMIX_MODE_SHORT[selectedAutoMixModeIdx],
                () -> showMiuixPicker("AutoMix 模式", AUTOMIX_MODE_LABELS, selectedAutoMixModeIdx, idx -> {
                    selectedAutoMixModeIdx = idx;
                    autoMixModeValueView.setText(AUTOMIX_MODE_SHORT[idx]);
                    autoMixModeSummaryView.setText(AUTOMIX_MODE_SUMMARY[idx]);
                    syncConstraintAndPublish();
                }));
        autoMixModeRow = autoMixHolder.row;
        autoMixModeValueView = autoMixHolder.value;
        autoMixModeSummaryView = autoMixHolder.summary;
        mixCard.addView(autoMixHolder.row);
        mixCard.addView(buildDivider());

        var hqHolder = buildSwitchRow(
                "高质量重采样（HQ Resample）",
                "用高精度重采样替代系统 SRC，减少混音与切歌采样率切换失真",
                snapshot.hqResample(),
                checked -> syncConstraintAndPublish());
        hqResampleSwitch = hqHolder.toggle;
        hqResampleRow = hqHolder.row;
        hqResampleSummaryView = hqHolder.summary;
        mixCard.addView(hqHolder.row);
        mixCard.addView(buildDivider());

        var engineHolder = buildPickerRow(
                "重采样引擎",
                "soxr 精度最高，Kaiser 更省电（播放中热切换）",
                ENGINE_SHORT[selectedEngineIdx],
                () -> showMiuixPicker("重采样引擎", ENGINE_LABELS, selectedEngineIdx, idx -> {
                    selectedEngineIdx = idx;
                    engineValueView.setText(ENGINE_SHORT[idx]);
                    syncConstraintAndPublish();
                }));
        engineRow = engineHolder.row;
        engineValueView = engineHolder.value;
        mixCard.addView(engineHolder.row);
        mixCard.addView(buildDivider());

        var rateHolder = buildPickerRow(
                "目标采样率",
                "切换后在下一首歌建轨时生效，当前曲目不会中断重握手",
                RATE_SHORT[selectedRateIdx],
                () -> showMiuixPicker("目标采样率", RATE_LABELS, selectedRateIdx, idx -> {
                    selectedRateIdx = idx;
                    rateValueView.setText(RATE_SHORT[idx]);
                    syncConstraintAndPublish();
                }));
        rateRow = rateHolder.row;
        rateValueView = rateHolder.value;
        mixCard.addView(rateHolder.row);
        mixCard.addView(buildDivider());

        var bitsHolder = buildPickerRow(
                "输出位深",
                "自动跟随音源/DAC（Apple Music 最高 24-bit，切歌生效）",
                BITS_SHORT[selectedBitsIdx],
                () -> showMiuixPicker("输出位深", BITS_LABELS, selectedBitsIdx, idx -> {
                    selectedBitsIdx = idx;
                    bitsValueView.setText(BITS_SHORT[idx]);
                    syncConstraintAndPublish();
                }));
        bitsRow = bitsHolder.row;
        bitsValueView = bitsHolder.value;
        mixCard.addView(bitsHolder.row);

        content.addView(mixCard, cardLayoutParams());

        // 3. Exclusive USB DAC output card.
        content.addView(buildSectionTitle("USB 独占输出"));
        var exclusiveCard = buildCard();

        var exHolder = buildSwitchRow(
                "启用独占输出",
                "直通 USB DAC 绕过系统混音（重开 App 后默认关闭）",
                false,
                checked -> syncConstraintAndPublish());
        exclusiveSwitch = exHolder.toggle;
        exclusiveRow = exHolder.row;
        exclusiveCard.addView(exHolder.row);
        exclusiveCard.addView(buildDivider());

        var exInfoBox = new LinearLayout(this);
        exInfoBox.setOrientation(LinearLayout.VERTICAL);
        exInfoBox.setPadding(dp(18), dp(12), dp(18), dp(14));
        exclusiveStatusView = new TextView(this);
        exclusiveStatusView.setTextSize(12.5f);
        exclusiveStatusView.setLineSpacing(dp(2), 1.0f);
        exclusiveStatusView.setTextColor(palette.onSurfaceSecondary);
        exInfoBox.addView(exclusiveStatusView);
        exclusiveCard.addView(exInfoBox);

        content.addView(exclusiveCard, cardLayoutParams());

        // 4. Diagnostics card.
        content.addView(buildSectionTitle("诊断与日志"));
        var diagCard = buildCard();
        var exportHolder = buildPickerRow(
                "导出模块日志",
                "将运行日志保存到系统 Download 目录",
                "导出",
                this::startExportLog);
        exportRow = exportHolder.row;
        exportStatusView = exportHolder.summary;
        diagCard.addView(exportHolder.row);
        content.addView(diagCard, cardLayoutParams());

        // Footer notice (MIUIX EmbeddedSettingsNotice style).
        var notice = new TextView(this);
        notice.setText("重采样引擎即时生效；目标采样率、位深与 AutoMix 开关在切歌后生效。独占与 DAC 音量可在 Apple Music 内置设置页直接调节。");
        notice.setTextSize(12.5f);
        notice.setLineSpacing(dp(2), 1.0f);
        notice.setTextColor(palette.onSurfaceSecondary);
        notice.setPadding(dp(14), dp(4), dp(14), dp(8));
        content.addView(notice);

        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        refreshDacAndExclusiveUi(false);
        bindRemotePreferences(preferences);
        setupLiveMonitors();
    }

    private boolean resolveNightMode() {
        Intent intent = getIntent();
        if (intent != null && intent.hasExtra(HostSettingsEntry.EXTRA_HOST_NIGHT_MODE)) {
            return intent.getBooleanExtra(HostSettingsEntry.EXTRA_HOST_NIGHT_MODE, false);
        }
        int mask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    private void applySystemBars() {
        Window window = getWindow();
        if (window == null) return;
        window.setStatusBarColor(palette.background);
        window.setNavigationBarColor(palette.background);
        View decor = window.getDecorView();
        WindowInsetsController controller = decor != null ? decor.getWindowInsetsController() : null;
        if (controller != null) {
            int lightFlags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(palette.dark ? 0 : lightFlags, lightFlags);
        }
    }

    private View buildTopBar() {
        var bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(8), dp(12), dp(2));

        var backBtn = new TextView(this);
        backBtn.setText("←");
        backBtn.setTextSize(22);
        backBtn.setTextColor(palette.onSurface);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setBackground(createCircleRipple());
        backBtn.setOnClickListener(v -> finish());
        var backParams = new LinearLayout.LayoutParams(dp(44), dp(44));
        bar.addView(backBtn, backParams);

        var spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        return bar;
    }

    private View buildStatusCard() {
        var card = buildCard();
        var row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(16), dp(14), dp(16));

        var dot = new View(this);
        dot.setBackground(createCircleDrawable(palette.onSurfaceSecondary));
        var dotParams = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotParams.rightMargin = dp(12);
        row.addView(dot, dotParams);
        statusDotView = dot;

        var textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        var title = new TextView(this);
        title.setText("正在检测运行状态...");
        title.setTextSize(15.5f);
        title.setTextColor(palette.onSurface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        textCol.addView(title);
        runtimeStatusTitleView = title;

        var detail = new TextView(this);
        detail.setText("等待 Apple Music 核心响应");
        detail.setTextSize(12.5f);
        detail.setTextColor(palette.onSurfaceSecondary);
        detail.setPadding(0, dp(2), 0, 0);
        textCol.addView(detail);
        runtimeStatusDetailView = detail;

        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        var refreshPill = new TextView(this);
        refreshPill.setText("刷新");
        refreshPill.setTextSize(13);
        refreshPill.setTextColor(palette.primary);
        refreshPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        refreshPill.setPadding(dp(14), dp(7), dp(14), dp(7));
        refreshPill.setBackground(createPillRipple(palette.surfaceVariant));
        refreshPill.setOnClickListener(v -> queryCoreRuntimeStatus());
        var pillParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillParams.leftMargin = dp(8);
        row.addView(refreshPill, pillParams);

        card.addView(row);
        card.setLayoutParams(cardLayoutParams());
        return card;
    }

    private TextView buildSectionTitle(String text) {
        var tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(palette.sectionTitle);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(16), dp(14), dp(16), dp(8));
        return tv;
    }

    private LinearLayout buildCard() {
        var card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        var bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(palette.surface);
        bg.setCornerRadius(dp(18));
        card.setBackground(bg);
        card.setClipToOutline(true);
        return card;
    }

    private LinearLayout.LayoutParams cardLayoutParams() {
        var lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        return lp;
    }

    private View buildDivider() {
        var div = new View(this);
        div.setBackgroundColor(palette.divider);
        var lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density * 0.6f)));
        lp.leftMargin = dp(18);
        lp.rightMargin = dp(18);
        div.setLayoutParams(lp);
        return div;
    }

    private static final class SwitchRowHolder {
        final View row;
        final Switch toggle;
        final TextView summary;
        SwitchRowHolder(View row, Switch toggle, TextView summary) {
            this.row = row;
            this.toggle = toggle;
            this.summary = summary;
        }
    }

    private SwitchRowHolder buildSwitchRow(String titleText, String summaryText, boolean checked,
            java.util.function.Consumer<Boolean> onChange) {
        var row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(14), dp(16), dp(14));
        row.setBackground(createRowRipple());

        var textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        var title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(16);
        title.setTextColor(palette.onSurface);
        textCol.addView(title);

        var summary = new TextView(this);
        summary.setText(summaryText);
        summary.setTextSize(12.5f);
        summary.setTextColor(palette.onSurfaceSecondary);
        summary.setPadding(0, dp(2), 0, 0);
        textCol.addView(summary);

        var colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = dp(12);
        row.addView(textCol, colLp);

        var sw = createMiuixSwitch(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> onChange.accept(isChecked));
        row.addView(sw);

        row.setOnClickListener(v -> {
            if (sw.isEnabled()) sw.toggle();
        });
        return new SwitchRowHolder(row, sw, summary);
    }

    private Switch createMiuixSwitch(boolean checked) {
        var sw = new Switch(this);
        sw.setShowText(false);
        sw.setText("");
        sw.setSwitchMinWidth(dp(48));

        var thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(dp(22), dp(22));
        thumb.setColor(0xFFFFFFFF);
        var thumbInset = new LayerDrawable(new android.graphics.drawable.Drawable[]{thumb});
        thumbInset.setLayerInset(0, dp(3), dp(3), dp(3), dp(3));

        var trackOn = new GradientDrawable();
        trackOn.setShape(GradientDrawable.RECTANGLE);
        trackOn.setCornerRadius(dp(14));
        trackOn.setSize(dp(48), dp(28));
        trackOn.setColor(palette.primary);

        var trackOff = new GradientDrawable();
        trackOff.setShape(GradientDrawable.RECTANGLE);
        trackOff.setCornerRadius(dp(14));
        trackOff.setSize(dp(48), dp(28));
        trackOff.setColor(palette.trackOff);

        var track = new StateListDrawable();
        track.addState(new int[]{android.R.attr.state_checked}, trackOn);
        track.addState(new int[]{}, trackOff);

        sw.setThumbDrawable(thumbInset);
        sw.setTrackDrawable(track);
        sw.setChecked(checked);
        return sw;
    }

    private static final class PickerRowHolder {
        final View row;
        final TextView summary;
        final TextView value;
        PickerRowHolder(View row, TextView summary, TextView value) {
            this.row = row;
            this.summary = summary;
            this.value = value;
        }
    }

    private PickerRowHolder buildPickerRow(String titleText, String summaryText, String valueText, Runnable onClick) {
        var row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(14), dp(16), dp(14));
        row.setBackground(createRowRipple());

        var textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        var title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(16);
        title.setTextColor(palette.onSurface);
        textCol.addView(title);

        var summary = new TextView(this);
        summary.setText(summaryText);
        summary.setTextSize(12.5f);
        summary.setTextColor(palette.onSurfaceSecondary);
        summary.setPadding(0, dp(2), 0, 0);
        textCol.addView(summary);

        var colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = dp(10);
        row.addView(textCol, colLp);

        var value = new TextView(this);
        value.setText(valueText);
        value.setTextSize(14);
        value.setTextColor(palette.onSurfaceSecondary);
        value.setSingleLine(true);
        value.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(value);

        var arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(20);
        arrow.setTextColor(palette.disabledText);
        arrow.setPadding(dp(6), 0, 0, dp(2));
        row.addView(arrow);

        row.setOnClickListener(v -> {
            if (row.isEnabled()) onClick.run();
        });
        return new PickerRowHolder(row, summary, value);
    }

    private void showMiuixPicker(String titleText, String[] options, int currentIdx,
            java.util.function.IntConsumer onSelect) {
        var dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        var container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        var bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(24));
        bg.setColor(palette.surface);
        container.setBackground(bg);
        container.setPadding(0, dp(20), 0, dp(12));

        var title = new TextView(this);
        title.setText(titleText);
        title.setTextSize(18);
        title.setTextColor(palette.onSurface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        title.setPadding(dp(20), 0, dp(20), dp(14));
        container.addView(title);

        for (int i = 0; i < options.length; i++) {
            final int index = i;
            boolean selected = (i == currentIdx);
            var item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(22), dp(14), dp(22), dp(14));
            if (selected) {
                int tint = (palette.primary & 0x00FFFFFF) | 0x16000000;
                item.setBackgroundColor(tint);
            } else {
                item.setBackground(createRowRipple());
            }

            var label = new TextView(this);
            label.setText(options[i]);
            label.setTextSize(15);
            label.setTextColor(selected ? palette.primary : palette.onSurface);
            if (selected) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            item.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (selected) {
                var check = new TextView(this);
                check.setText("✓");
                check.setTextSize(16);
                check.setTextColor(palette.primary);
                check.setPadding(dp(8), 0, 0, 0);
                item.addView(check);
            }

            item.setOnClickListener(v -> {
                dialog.dismiss();
                onSelect.accept(index);
            });
            container.addView(item);
        }

        var cancel = new TextView(this);
        cancel.setText("取消");
        cancel.setTextSize(15);
        cancel.setTextColor(palette.onSurface);
        cancel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(dp(16), dp(13), dp(16), dp(13));
        cancel.setBackground(createPillRipple(palette.surfaceVariant));
        cancel.setOnClickListener(v -> dialog.dismiss());
        var cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.setMargins(dp(20), dp(10), dp(20), dp(4));
        container.addView(cancel, cancelLp);

        var wrapper = new FrameLayout(this);
        wrapper.setPadding(dp(16), dp(16), dp(16), dp(16));
        wrapper.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(wrapper);

        Window dw = dialog.getWindow();
        if (dw != null) {
            dw.setBackgroundDrawableResource(android.R.color.transparent);
            dw.setGravity(Gravity.BOTTOM);
            dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
    }

    private void syncConstraintAndPublish() {
        if (updatingUi) return;
        updatingUi = true;
        try {
            String amMode = AUTOMIX_MODE_VALUES[selectedAutoMixModeIdx];
            boolean amOn = !ModuleSettings.MODE_NATIVE.equals(amMode);
            boolean dacReady = detectedDacName != null;
            boolean canExclusive = coreRunning && dacReady;
            boolean exOn = canExclusive && exclusiveSwitch.isChecked();
            if (!canExclusive && exclusiveSwitch.isChecked()) {
                exclusiveSwitch.setChecked(false);
            }
            setRowEnabled(exclusiveRow, exclusiveSwitch, canExclusive);

            boolean locked = amOn && exOn;
            if (locked) hqResampleSwitch.setChecked(true);
            setRowEnabled(hqResampleRow, hqResampleSwitch, !locked);
            hqResampleSummaryView.setText(locked
                    ? "AutoMix 与独占同时开启时自动锁定，防止切歌时钟重握手卡顿"
                    : "用高精度重采样替代系统 SRC，减少混音与切歌采样率切换失真");

            boolean hqOn = locked || hqResampleSwitch.isChecked();
            setRowAlpha(engineRow, hqOn);
            setRowAlpha(rateRow, hqOn);

            var next = new ModuleSettings.Snapshot(
                    amOn,
                    hqOn,
                    exOn,
                    RATE_VALUES[selectedRateIdx],
                    FeatureSwitches.DEFAULT_EXCLUSIVE_RATE,
                    BITS_VALUES[selectedBitsIdx],
                    ENGINE_VALUES[selectedEngineIdx],
                    ModuleSettings.VOL_MODE_HARDWARE,
                    amMode,
                    System.currentTimeMillis());
            ModuleSettings.write(preferences, next.withExclusive(false));
            publishSnapshot(next);
            refreshExclusiveStatusText();
        } finally {
            updatingUi = false;
        }
    }

    private void startExportLog() {
        if (exportRow != null) setRowAlpha(exportRow, false);
        if (exportStatusView != null) exportStatusView.setText("正在导出日志...");
        new Thread(() -> {
            String message = exportModuleLog();
            runOnUiThread(() -> {
                if (exportStatusView != null) exportStatusView.setText(message);
                if (exportRow != null) setRowAlpha(exportRow, true);
            });
        }, "am-export-log").start();
    }

    private void setRowEnabled(View row, Switch sw, boolean enabled) {
        if (sw != null) sw.setEnabled(enabled);
        setRowAlpha(row, enabled);
    }

    private void setRowAlpha(View row, boolean enabled) {
        if (row == null) return;
        row.setEnabled(enabled);
        row.setAlpha(enabled ? 1.0f : 0.45f);
    }

    private RippleDrawable createRowRipple() {
        var mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), null, mask);
    }

    private RippleDrawable createCircleRipple() {
        var mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), null, mask);
    }

    private RippleDrawable createPillRipple(int fillColor) {
        var content = new GradientDrawable();
        content.setShape(GradientDrawable.RECTANGLE);
        content.setCornerRadius(dp(999));
        content.setColor(fillColor);
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), content, content);
    }

    private GradientDrawable createCircleDrawable(int color) {
        var d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    private void setupLiveMonitors() {
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        dacCallback = new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                runOnUiThread(() -> refreshDacAndExclusiveUi(coreExclusiveActive));
            }
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                runOnUiThread(() -> refreshDacAndExclusiveUi(coreExclusiveActive));
            }
        };
        statusReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                boolean exActive = intent.getBooleanExtra(ModuleSettings.EXTRA_EXCLUSIVE_ACTIVE, false);
                boolean bpActive = intent.getBooleanExtra(ModuleSettings.EXTRA_BITPERFECT_ACTIVE, false);
                String exMode = intent.getStringExtra(ModuleSettings.EXTRA_EXCLUSIVE_MODE);
                boolean usbOk = intent.getBooleanExtra(ModuleSettings.EXTRA_USB_GRANTED, false);
                String coreDac = intent.getStringExtra(ModuleSettings.EXTRA_DAC_NAME);
                String ver = intent.getStringExtra(ModuleSettings.EXTRA_CORE_VERSION);
                String note = intent.getStringExtra(ModuleSettings.EXTRA_EXCLUSIVE_NOTE);
                runOnUiThread(() -> {
                    uiHandler.removeCallbacks(probeTimeoutTask);
                    coreRunning = true;
                    coreProbeTimedOut = false;
                    coreBitPerfectActive = bpActive;
                    coreExclusiveMode = (exMode != null && !exMode.isEmpty()) ? exMode : "none";
                    coreUsbGranted = usbOk;
                    if (ver != null && !ver.isEmpty()) coreVersion = ver;
                    if (note != null && !note.isEmpty()) lastExclusiveNote = note;
                    if (coreDac != null && !coreDac.isEmpty()) {
                        detectedDacName = coreDac;
                    }
                    coreExclusiveActive = exActive;
                    refreshModuleStatusBanner();
                    refreshDacAndExclusiveUi(exActive);
                });
            }
        };
    }

    @Override protected void onStart() {
        super.onStart();
        if (audioManager != null && dacCallback != null) {
            try {
                audioManager.registerAudioDeviceCallback(dacCallback, new Handler(Looper.getMainLooper()));
            } catch (Throwable ignored) {}
        }
        if (statusReceiver != null) {
            try {
                registerReceiver(statusReceiver,
                        new IntentFilter(ModuleSettings.ACTION_STATUS_REPLY),
                        Context.RECEIVER_EXPORTED);
            } catch (Throwable ignored) {}
        }
    }

    @Override protected void onResume() {
        super.onResume();
        refreshDacAndExclusiveUi(coreExclusiveActive);
        queryCoreRuntimeStatus();
    }

    @Override protected void onStop() {
        super.onStop();
        uiHandler.removeCallbacks(probeTimeoutTask);
        if (audioManager != null && dacCallback != null) {
            try {
                audioManager.unregisterAudioDeviceCallback(dacCallback);
            } catch (Throwable ignored) {}
        }
        if (statusReceiver != null) {
            try {
                unregisterReceiver(statusReceiver);
            } catch (Throwable ignored) {}
        }
    }

    private void queryCoreRuntimeStatus() {
        coreRunning = false;
        coreProbeTimedOut = false;
        refreshModuleStatusBanner();
        refreshDacAndExclusiveUi(false);
        uiHandler.removeCallbacks(probeTimeoutTask);
        uiHandler.postDelayed(probeTimeoutTask, 1000L);
        try {
            var req = new Intent(ModuleSettings.ACTION_STATUS_REQUEST)
                    .setPackage("com.apple.android.music");
            sendBroadcast(req);
        } catch (Throwable ignored) {}
    }

    private void refreshModuleStatusBanner() {
        if (runtimeStatusTitleView == null || runtimeStatusDetailView == null || statusDotView == null) return;
        if (coreRunning) {
            String ver = (coreVersion != null && !coreVersion.isEmpty()) ? ("核心 " + coreVersion) : "核心已连接";
            String bp = "";
            if ("uac2".equals(coreExclusiveMode)) bp = " · UAC2 硬件独占";
            else if ("uac1".equals(coreExclusiveMode)) bp = " · UAC1 硬件独占";
            else if (coreBitPerfectActive) bp = " · BIT_PERFECT 直通";
            statusDotView.setBackground(createCircleDrawable(palette.okGreen));
            runtimeStatusTitleView.setText("运行中");
            runtimeStatusTitleView.setTextColor(palette.okGreen);
            runtimeStatusDetailView.setText("已注入 Apple Music · " + ver + bp);
        } else if (!coreProbeTimedOut) {
            statusDotView.setBackground(createCircleDrawable(palette.onSurfaceSecondary));
            runtimeStatusTitleView.setText("正在检测...");
            runtimeStatusTitleView.setTextColor(palette.onSurface);
            runtimeStatusDetailView.setText("等待 Apple Music 核心响应");
        } else if (xposedServiceBound) {
            statusDotView.setBackground(createCircleDrawable(palette.warnOrange));
            runtimeStatusTitleView.setText("已注入 · Apple Music 未运行");
            runtimeStatusTitleView.setTextColor(palette.warnOrange);
            runtimeStatusDetailView.setText("请先启动 Apple Music 后点击刷新");
        } else {
            statusDotView.setBackground(createCircleDrawable(palette.errRed));
            runtimeStatusTitleView.setText("未注入");
            runtimeStatusTitleView.setTextColor(palette.errRed);
            runtimeStatusDetailView.setText("请在 LSPosed 启用模块并勾选 Apple Music");
        }
    }

    private void refreshDacAndExclusiveUi(boolean coreExclusive) {
        detectedDacName = ModuleSettings.detectExternalDac(this);
        boolean dacReady = detectedDacName != null;
        boolean canExclusive = coreRunning && dacReady;
        boolean effectiveExclusive = canExclusive && coreExclusive;
        coreExclusiveActive = effectiveExclusive;
        updatingUi = true;
        try {
            if (exclusiveSwitch != null) {
                exclusiveSwitch.setChecked(effectiveExclusive);
                setRowEnabled(exclusiveRow, exclusiveSwitch, canExclusive);
            }
            if (hqResampleSwitch != null && hqResampleSummaryView != null) {
                boolean amOn = !ModuleSettings.MODE_NATIVE.equals(AUTOMIX_MODE_VALUES[selectedAutoMixModeIdx]);
                boolean locked = amOn && effectiveExclusive;
                if (locked) hqResampleSwitch.setChecked(true);
                setRowEnabled(hqResampleRow, hqResampleSwitch, !locked);
                hqResampleSummaryView.setText(locked
                        ? "AutoMix 与独占同时开启时自动锁定，防止切歌时钟重握手卡顿"
                        : "用高精度重采样替代系统 SRC，减少混音与切歌采样率切换失真");
                boolean hqOn = locked || hqResampleSwitch.isChecked();
                setRowAlpha(engineRow, hqOn);
                setRowAlpha(rateRow, hqOn);
            }
            refreshExclusiveStatusText();
        } finally {
            updatingUi = false;
        }
    }

    private static int autoMixModeIndex(String mode) {
        if (ModuleSettings.MODE_27.equalsIgnoreCase(mode)) return 1;
        if (ModuleSettings.MODE_NATIVE.equalsIgnoreCase(mode)) return 2;
        return 0;
    }

    private void refreshExclusiveStatusText() {
        if (exclusiveStatusView == null) return;
        if (!coreRunning) {
            exclusiveStatusView.setText("Apple Music 未运行或模块未注入，无法更改独占状态（请先启动 Apple Music）。");
        } else if (detectedDacName == null) {
            exclusiveStatusView.setText("未检测到外部 DAC / USB 音频设备，独占输出当前不可用。");
        } else if (exclusiveSwitch != null && exclusiveSwitch.isChecked()) {
            String extra;
            if ("uac2".equals(coreExclusiveMode)) {
                extra = "UAC2 硬件直通独占运行中（已接管 USB DAC）";
            } else if ("uac1".equals(coreExclusiveMode)) {
                extra = "UAC1 硬件直通独占运行中（已接管 USB DAC）";
            } else if (coreBitPerfectActive) {
                extra = "Android BIT_PERFECT 直通运行中";
            } else if (coreUsbGranted) {
                extra = "USB 已授权，等待播放建轨";
            } else {
                extra = "独占已开启";
            }
            exclusiveStatusView.setText("外部设备：" + detectedDacName + "\n"
                    + extra + "；安全对数音量保护已启用，100% 音量零修改直通（重启 AM 后默认关闭）。");
        } else {
            String note = (lastExclusiveNote != null && !lastExclusiveNote.isEmpty())
                    ? ("\n" + lastExclusiveNote) : "";
            exclusiveStatusView.setText("外部设备：" + detectedDacName
                    + "\n当前关闭，开启时将向系统申请 USB 设备访问权限。" + note);
        }
    }

    private void bindRemotePreferences(SharedPreferences localPrefs) {
        if (serviceListenerRegistered) return;
        serviceListenerRegistered = true;
        try {
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override public void onServiceBind(XposedService service) {
                    xposedServiceBound = true;
                    runOnUiThread(() -> refreshModuleStatusBanner());
                    try {
                        SharedPreferences remote = service.getRemotePreferences(ModuleSettings.PREFS);
                        remotePrefs = remote;
                        if (remote != null) {
                            ModuleSettings.write(remote, ModuleSettings.read(localPrefs));
                        }
                    } catch (Throwable ignored) {}
                }

                @Override public void onServiceDied(XposedService service) {
                    xposedServiceBound = false;
                    remotePrefs = null;
                    runOnUiThread(() -> refreshModuleStatusBanner());
                }
            });
        } catch (Throwable ignored) {
            serviceListenerRegistered = false;
        }
    }

    private String readVersionName() {
        try {
            var info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName != null ? info.versionName : "unknown";
        } catch (Exception ignored) {
            return "unknown";
        }
    }

    private String exportModuleLog() {
        try {
            byte[] data = readSourceLog();
            if (data == null || data.length == 0) {
                return "导出失败：未找到日志文件，请确认已授予 Root 权限且 Apple Music 已运行过。";
            }
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "And-Mix_" + stamp + ".txt";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return "导出失败：无法在 Download 目录创建文件。";
            }
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) return "导出失败：无法打开目标文件流。";
                out.write(data);
                out.flush();
            }
            String sizeText = data.length >= 1024 * 1024
                    ? String.format(Locale.US, "%.2f MB", data.length / (1024.0 * 1024.0))
                    : String.format(Locale.US, "%.1f KB", data.length / 1024.0);
            return "已导出：Download/" + fileName + "（" + sizeText + "）";
        } catch (Exception failure) {
            return "导出失败：" + failure.getClass().getSimpleName() + " " + failure.getMessage();
        }
    }

    private static byte[] readSourceLog() throws Exception {
        String cmd = "if [ -s '" + APP_DIAG_LOG + "' ]; then cat '" + APP_DIAG_LOG + "'; "
                + "else f=$(ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -n 1); "
                + "if [ -n \"$f\" ]; then cat \"$f\"; fi; fi";
        Process process = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 * 1024);
        try (InputStream in = process.getInputStream()) {
            byte[] chunk = new byte[16 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buffer.write(chunk, 0, n);
            }
        }
        process.waitFor();
        return buffer.toByteArray();
    }

    private void publish(SharedPreferences prefs) {
        publishSnapshot(ModuleSettings.read(prefs).withExclusive(false));
    }

    private void publishSnapshot(ModuleSettings.Snapshot snapshot) {
        ModuleSettings.Snapshot persisted = snapshot.withExclusive(false);
        SharedPreferences remote = remotePrefs;
        if (remote != null) {
            try {
                ModuleSettings.write(remote, snapshot);
            } catch (Throwable ignored) {}
        }
        ModuleSettings.broadcast(this, snapshot);
        ModuleSettings.publishGlobal(this, persisted);
        syncViaRootAsync(persisted);
    }

    private static void syncViaRootAsync(ModuleSettings.Snapshot snapshot) {
        String serialized = ModuleSettings.serialize(snapshot);
        if (!serialized.matches("[a-zA-Z0-9_=;]+")) return;
        Thread thread = new Thread(() -> {
            try {
                String cmd = "settings put global " + ModuleSettings.GLOBAL_KEY + " '" + serialized + "'; "
                        + "mkdir -p /sdcard/Android/data/com.apple.android.music/files 2>/dev/null; "
                        + "printf '%s' '" + serialized + "' > '" + APP_SETTINGS_MIRROR + "'";
                Process process = new ProcessBuilder("su", "-c", cmd)
                        .redirectErrorStream(true).start();
                process.waitFor();
            } catch (Exception ignored) {}
        }, "am-settings-root-sync");
        thread.setDaemon(true);
        thread.start();
    }
}
