package dev.amautomix.diagnostics;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentValues;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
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
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import java.io.File;
import java.io.OutputStream;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Full-screen MIUIX-styled AutoMix settings dialog rendered directly inside
 *  Apple Music's own process. Eliminates launcher cards and cross-process
 *  broadcast races so Exclusive USB DAC state stays 100% authoritative. */
final class EmbeddedSettingsDialog {
    interface Bridge {
        ModuleSettings.Snapshot currentSnapshot();
        void applySnapshot(ModuleSettings.Snapshot next);
        String moduleVersion();
        String detectedDacName();
        boolean isExclusiveActive();
        boolean isBitPerfectActive();
        String exclusiveModeLabel();
        boolean isUsbPermissionGranted();
        String lastExclusiveNote();
        int currentDacVolumePercent();
        int setDacVolumePercent(int percent);
        boolean isHardwareVolumeActive();
        double hardwareVolumeDb();
        String currentDacVolumeMode();
        String setDacVolumeMode(String mode);
        boolean isHardwareVolumeUnsupported();
        void setStatusListener(Runnable listener);
    }

    private static final String[] VOL_MODE_LABELS = {
            "硬件音量（DAC 芯片硬件衰减，无损动态 · 推荐）",
            "高精度数字音量（100 级浮点对数衰减）",
            "固定 0 dB（满电平直通 Line Out · 需确认）"
    };
    private static final String[] VOL_MODE_SHORT = {
            "硬件音量", "高精度数字", "固定 0 dB"
    };
    private static final String[] VOL_MODE_VALUES = {
            ModuleSettings.VOL_MODE_HARDWARE,
            ModuleSettings.VOL_MODE_DIGITAL,
            ModuleSettings.VOL_MODE_FIXED_0DB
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

    private static final String[] BITS_LABELS = {
            "自动（跟随源/设备）",
            "16-bit",
            "24-bit（系统通道 Float32）",
            "Float32 / 32-bit（免 int24 转换）"
    };
    private static final String[] BITS_SHORT = {"自动", "16-bit", "24-bit", "Float32"};
    private static final String[] BITS_VALUES = {"auto", "16", "24", "32"};

    private static Dialog activeDialog;

    private final Activity activity;
    private final Bridge bridge;
    private final Dialog dialog;
    private final Palette palette;
    private final float density;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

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
    private View volModeRow;
    private TextView volModeValueView;
    private View volSliderContainer;
    private TextView volPercentView;
    private TextView volModeHintView;
    private SeekBar volSeekBar;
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
    private int selectedVolModeIdx;
    private boolean updatingUi;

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
            }
        }
    }

    static void show(Activity activity, Bridge bridge) {
        if (activity == null || bridge == null || activity.isFinishing() || activity.isDestroyed()) return;
        dismissActive();
        new EmbeddedSettingsDialog(activity, bridge).present();
    }

    static void dismissActive() {
        Dialog current = activeDialog;
        activeDialog = null;
        if (current != null) {
            try {
                if (current.isShowing()) current.dismiss();
            } catch (Throwable ignored) {}
        }
    }

    private EmbeddedSettingsDialog(Activity activity, Bridge bridge) {
        this.activity = activity;
        this.bridge = bridge;
        this.density = activity.getResources().getDisplayMetrics().density;
        int nightMask = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        this.palette = new Palette(nightMask == Configuration.UI_MODE_NIGHT_YES);
        this.dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar);
    }

    private void present() {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ModuleSettings.Snapshot snap = bridge.currentSnapshot();
        selectedAutoMixModeIdx = autoMixModeIndex(snap.autoMixMode());
        selectedEngineIdx = ModuleSettings.ENGINE_KAISER.equalsIgnoreCase(snap.resampleEngine()) ? 1 : 0;
        selectedRateIdx = 0;
        for (int i = 0; i < RATE_VALUES.length; i++) {
            if (RATE_VALUES[i] == snap.presetRate()) { selectedRateIdx = i; break; }
        }
        selectedBitsIdx = 0;
        for (int i = 0; i < BITS_VALUES.length; i++) {
            if (BITS_VALUES[i].equalsIgnoreCase(snap.outputBits())) { selectedBitsIdx = i; break; }
        }
        selectedVolModeIdx = 0;
        String initVolMode = bridge.currentDacVolumeMode();
        for (int i = 0; i < VOL_MODE_VALUES.length; i++) {
            if (VOL_MODE_VALUES[i].equalsIgnoreCase(initVolMode)) { selectedVolModeIdx = i; break; }
        }

        var root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(palette.background);
        root.setFitsSystemWindows(true);

        root.addView(buildTopBar());

        var scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_ALWAYS);

        var content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(4), dp(12), dp(28));

        var titleBlock = new LinearLayout(activity);
        titleBlock.setOrientation(LinearLayout.VERTICAL);
        titleBlock.setPadding(dp(14), dp(2), dp(14), dp(14));

        var title = new TextView(activity);
        title.setText("And-Mix");
        title.setTextSize(30);
        title.setTextColor(palette.onSurface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleBlock.addView(title);

        var version = new TextView(activity);
        version.setText("版本 " + bridge.moduleVersion());
        version.setTextSize(13);
        version.setTextColor(palette.onSurfaceSecondary);
        version.setPadding(0, dp(3), 0, 0);
        titleBlock.addView(version);
        content.addView(titleBlock);

        content.addView(buildStatusCard());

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
                    applyUserChange();
                }));
        autoMixModeRow = autoMixHolder.row;
        autoMixModeValueView = autoMixHolder.value;
        autoMixModeSummaryView = autoMixHolder.summary;
        mixCard.addView(autoMixHolder.row);
        mixCard.addView(buildDivider());

        var hqHolder = buildSwitchRow(
                "高质量重采样（HQ Resample）",
                "用高精度重采样替代系统 SRC，减少混音与切歌采样率切换失真",
                snap.hqResample(),
                checked -> applyUserChange());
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
                    applyUserChange();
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
                    applyUserChange();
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
                    applyUserChange();
                }));
        bitsRow = bitsHolder.row;
        bitsValueView = bitsHolder.value;
        mixCard.addView(bitsHolder.row);

        content.addView(mixCard, cardLayoutParams());

        content.addView(buildSectionTitle("USB 独占输出"));
        var exclusiveCard = buildCard();

        var exHolder = buildSwitchRow(
                "启用独占输出",
                "直通 USB DAC 绕过系统混音（重开 App 后默认关闭）",
                bridge.isExclusiveActive(),
                checked -> applyUserChange());
        exclusiveSwitch = exHolder.toggle;
        exclusiveRow = exHolder.row;
        exclusiveCard.addView(exHolder.row);
        exclusiveCard.addView(buildDivider());

        var volModeHolder = buildPickerRow(
                "独占音量控制",
                "支持全局音量键；模式与音量按 DAC 独立记忆（新设备默认 60%）",
                VOL_MODE_SHORT[selectedVolModeIdx],
                () -> {
                    boolean hwUnsupported = bridge.isHardwareVolumeUnsupported();
                    String[] labels = VOL_MODE_LABELS.clone();
                    if (hwUnsupported) {
                        labels[0] = "硬件音量（当前 DAC 不支持）";
                    }
                    boolean[] enabledFlags = new boolean[]{!hwUnsupported, true, true};
                    showMiuixPicker("独占音量控制", labels, selectedVolModeIdx, enabledFlags, idx -> {
                        if (idx == 2 && selectedVolModeIdx != 2) {
                            showFixed0dBWarning(() -> {
                                String applied = bridge.setDacVolumeMode(VOL_MODE_VALUES[2]);
                                selectedVolModeIdx = volModeIndex(applied);
                                volModeValueView.setText(VOL_MODE_SHORT[selectedVolModeIdx]);
                                applyUserChange();
                            });
                        } else {
                            String applied = bridge.setDacVolumeMode(VOL_MODE_VALUES[idx]);
                            selectedVolModeIdx = volModeIndex(applied);
                            volModeValueView.setText(VOL_MODE_SHORT[selectedVolModeIdx]);
                            applyUserChange();
                        }
                    });
                });
        volModeRow = volModeHolder.row;
        volModeValueView = volModeHolder.value;
        exclusiveCard.addView(volModeHolder.row);
        exclusiveCard.addView(buildDivider());

        exclusiveCard.addView(buildVolumeSliderRow());
        exclusiveCard.addView(buildDivider());

        var exInfoBox = new LinearLayout(activity);
        exInfoBox.setOrientation(LinearLayout.VERTICAL);
        exInfoBox.setPadding(dp(18), dp(12), dp(18), dp(14));
        exclusiveStatusView = new TextView(activity);
        exclusiveStatusView.setTextSize(12.5f);
        exclusiveStatusView.setLineSpacing(dp(2), 1.0f);
        exclusiveStatusView.setTextColor(palette.onSurfaceSecondary);
        exInfoBox.addView(exclusiveStatusView);
        exclusiveCard.addView(exInfoBox);

        content.addView(exclusiveCard, cardLayoutParams());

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

        var notice = new TextView(activity);
        notice.setText("重采样引擎与独占音量即时生效；目标采样率、位深与 AutoMix 开关在切歌后生效。设置页运行在 Apple Music 内部，切后台不会中断独占。");
        notice.setTextSize(12.5f);
        notice.setLineSpacing(dp(2), 1.0f);
        notice.setTextColor(palette.onSurfaceSecondary);
        notice.setPadding(dp(14), dp(4), dp(14), dp(8));
        content.addView(notice);

        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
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

        Runnable liveRefresh = () -> mainHandler.post(this::refreshFromCore);
        bridge.setStatusListener(liveRefresh);
        dialog.setOnDismissListener(d -> {
            bridge.setStatusListener(null);
            if (activeDialog == dialog) activeDialog = null;
        });

        refreshFromCore();
        activeDialog = dialog;
        dialog.show();
    }

    private void refreshFromCore() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        updatingUi = true;
        try {
            ModuleSettings.Snapshot snap = bridge.currentSnapshot();
            String dac = bridge.detectedDacName();
            boolean dacReady = dac != null && !dac.isEmpty();
            boolean exActive = bridge.isExclusiveActive() && dacReady;

            selectedAutoMixModeIdx = autoMixModeIndex(snap.autoMixMode());
            if (autoMixModeValueView != null) {
                autoMixModeValueView.setText(AUTOMIX_MODE_SHORT[selectedAutoMixModeIdx]);
            }
            if (autoMixModeSummaryView != null) {
                autoMixModeSummaryView.setText(AUTOMIX_MODE_SUMMARY[selectedAutoMixModeIdx]);
            }
            exclusiveSwitch.setChecked(exActive);
            setRowEnabled(exclusiveRow, exclusiveSwitch, dacReady);

            boolean locked = snap.autoMix() && exActive;
            hqResampleSwitch.setChecked(locked || snap.hqResample());
            setRowEnabled(hqResampleRow, hqResampleSwitch, !locked);
            hqResampleSummaryView.setText(locked
                    ? "AutoMix 与独占同时开启时自动锁定，防止切歌时钟重握手卡顿"
                    : "用高精度重采样替代系统 SRC，减少混音与切歌采样率切换失真");

            boolean hqOn = locked || hqResampleSwitch.isChecked();
            setRowAlpha(engineRow, hqOn);
            setRowAlpha(rateRow, hqOn);

            String activeVolMode = bridge.currentDacVolumeMode();
            selectedVolModeIdx = volModeIndex(activeVolMode);
            if (volModeValueView != null) {
                volModeValueView.setText(VOL_MODE_SHORT[selectedVolModeIdx]);
            }
            boolean isFixed0dB = ModuleSettings.VOL_MODE_FIXED_0DB.equalsIgnoreCase(activeVolMode);
            boolean hwUnsupported = bridge.isHardwareVolumeUnsupported();
            int curPct = isFixed0dB ? 100 : bridge.currentDacVolumePercent();
            if (volSeekBar != null) {
                volSeekBar.setProgress(curPct);
                volSeekBar.setEnabled(dacReady && !isFixed0dB);
            }
            if (volSliderContainer != null) {
                volSliderContainer.setAlpha((dacReady && !isFixed0dB) ? 1.0f : 0.48f);
            }
            if (volPercentView != null) {
                volPercentView.setText(isFixed0dB ? "0 dB" : (curPct + "%"));
                volPercentView.setTextColor(isFixed0dB ? palette.primary : palette.onSurface);
            }
            if (volModeHintView != null) {
                if (isFixed0dB) {
                    volModeHintView.setText("固定 0 dB 满电平直通中（系统投屏音量条已锁定 · 仅用于外接独立耳放/功放）");
                } else if (exActive && bridge.isHardwareVolumeActive()) {
                    volModeHintView.setText(String.format(Locale.US,
                            "DAC 硬件音量生效中（%.1f dB · 独立远程音量条 0–100%% · 按设备记忆）",
                            bridge.hardwareVolumeDb()));
                } else if (hwUnsupported) {
                    volModeHintView.setText("当前 DAC 无硬件音量单元，已禁用硬件音量并自动使用高精度数字音量（按设备记忆）");
                } else {
                    volModeHintView.setText("高精度数字音量（独立远程音量条 0–100% · 按 DAC 设备永久记忆，新设备默认 60%）");
                }
            }

            String mode = bridge.exclusiveModeLabel();
            String bp = "";
            if ("uac2".equals(mode)) bp = " · UAC2 硬件独占";
            else if ("uac1".equals(mode)) bp = " · UAC1 硬件独占";
            else if (bridge.isBitPerfectActive()) bp = " · BIT_PERFECT 直通";
            statusDotView.setBackground(createCircleDrawable(palette.okGreen));
            runtimeStatusTitleView.setText("运行中");
            runtimeStatusTitleView.setTextColor(palette.okGreen);
            runtimeStatusDetailView.setText("已注入 Apple Music · 核心 " + bridge.moduleVersion() + bp);

            if (!dacReady) {
                exclusiveStatusView.setText("未检测到外部 DAC / USB 音频设备，独占输出当前不可用。");
            } else if (exActive) {
                String extra;
                if ("uac2".equals(mode)) {
                    extra = "UAC2 硬件直通独占运行中（已接管 USB DAC）";
                } else if ("uac1".equals(mode)) {
                    extra = "UAC1 硬件直通独占运行中（已接管 USB DAC）";
                } else if (bridge.isBitPerfectActive()) {
                    extra = "Android BIT_PERFECT 直通运行中";
                } else if (bridge.isUsbPermissionGranted()) {
                    extra = "USB 已授权，等待播放建轨";
                } else {
                    extra = "独占已开启";
                }
                exclusiveStatusView.setText("外部设备：" + dac + "\n"
                        + extra + "（重启 Apple Music 后独占默认关闭）。");
            } else {
                String note = bridge.lastExclusiveNote();
                String extraNote = (note != null && !note.isEmpty()) ? ("\n" + note) : "";
                exclusiveStatusView.setText("外部设备：" + dac
                        + "\n当前关闭，开启时将向系统申请 USB 设备访问权限。" + extraNote);
            }
        } finally {
            updatingUi = false;
        }
    }

    private void applyUserChange() {
        if (updatingUi) return;
        String amMode = AUTOMIX_MODE_VALUES[selectedAutoMixModeIdx];
        boolean amOn = !ModuleSettings.MODE_NATIVE.equals(amMode);
        String dac = bridge.detectedDacName();
        boolean dacReady = dac != null && !dac.isEmpty();
        boolean exOn = dacReady && exclusiveSwitch.isChecked();
        boolean locked = amOn && exOn;
        boolean hqOn = locked || hqResampleSwitch.isChecked();
        var next = new ModuleSettings.Snapshot(
                amOn,
                hqOn,
                exOn,
                RATE_VALUES[selectedRateIdx],
                FeatureSwitches.DEFAULT_EXCLUSIVE_RATE,
                BITS_VALUES[selectedBitsIdx],
                ENGINE_VALUES[selectedEngineIdx],
                VOL_MODE_VALUES[selectedVolModeIdx],
                amMode);
        bridge.applySnapshot(next);
        refreshFromCore();
    }

    private static int autoMixModeIndex(String mode) {
        if (ModuleSettings.MODE_27.equalsIgnoreCase(mode)) return 1;
        if (ModuleSettings.MODE_NATIVE.equalsIgnoreCase(mode)) return 2;
        return 0;
    }

    private View buildVolumeSliderRow() {
        var box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(14));
        volSliderContainer = box;

        var header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        var label = new TextView(activity);
        label.setText("设备独占音量");
        label.setTextSize(15);
        label.setTextColor(palette.onSurface);
        header.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        var pct = new TextView(activity);
        pct.setText("60%");
        pct.setTextSize(15);
        pct.setTextColor(palette.onSurface);
        pct.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(pct);
        volPercentView = pct;
        box.addView(header);

        var seek = new SeekBar(activity);
        seek.setMax(100);
        seek.setProgress(60);
        seek.setProgressTintList(ColorStateList.valueOf(palette.primary));
        seek.setThumbTintList(ColorStateList.valueOf(palette.primary));
        seek.setPadding(dp(4), dp(10), dp(4), dp(8));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (updatingUi || !fromUser) return;
                int applied = bridge.setDacVolumePercent(progress);
                if (volPercentView != null) volPercentView.setText(applied + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {
                refreshFromCore();
            }
        });
        box.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        volSeekBar = seek;

        var hint = new TextView(activity);
        hint.setTextSize(12);
        hint.setTextColor(palette.onSurfaceSecondary);
        hint.setLineSpacing(dp(2), 1.0f);
        box.addView(hint);
        volModeHintView = hint;
        return box;
    }

    private void showFixed0dBWarning(Runnable onConfirm) {
        var warn = new Dialog(activity);
        warn.requestWindowFeature(Window.FEATURE_NO_TITLE);

        var container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        var bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(24));
        bg.setColor(palette.surface);
        container.setBackground(bg);
        container.setPadding(dp(22), dp(22), dp(22), dp(18));

        var title = new TextView(activity);
        title.setText("高音量听力风险警告");
        title.setTextSize(18);
        title.setTextColor(palette.primary);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(title);

        var msg = new TextView(activity);
        msg.setText("固定 0 dB（Line Out）模式会将 USB DAC 硬件音量拉满至 0 dB 并关闭所有数字音量衰减，以 100% 满电平直通输出。\n\n"
                + "• 切勿在直推入耳式耳机或高灵敏度耳机时开启，瞬间满音量可能损伤听力或烧毁单元！\n"
                + "• 仅适用于后端接有独立前级、台式耳放、功放或带独立旋钮的有源音箱。");
        msg.setTextSize(14);
        msg.setLineSpacing(dp(3), 1.0f);
        msg.setTextColor(palette.onSurface);
        msg.setPadding(0, dp(14), 0, dp(20));
        container.addView(msg);

        var btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        var cancelBtn = new TextView(activity);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(15);
        cancelBtn.setTextColor(palette.onSurface);
        cancelBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setPadding(dp(12), dp(13), dp(12), dp(13));
        cancelBtn.setBackground(createPillRipple(palette.surfaceVariant));
        cancelBtn.setOnClickListener(v -> warn.dismiss());
        var leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftLp.rightMargin = dp(10);
        btnRow.addView(cancelBtn, leftLp);

        var confirmBtn = new TextView(activity);
        confirmBtn.setText("确认启用 0 dB");
        confirmBtn.setTextSize(15);
        confirmBtn.setTextColor(0xFFFFFFFF);
        confirmBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        confirmBtn.setGravity(Gravity.CENTER);
        confirmBtn.setPadding(dp(12), dp(13), dp(12), dp(13));
        confirmBtn.setBackground(createPillRipple(palette.primary));
        confirmBtn.setOnClickListener(v -> {
            warn.dismiss();
            onConfirm.run();
        });
        btnRow.addView(confirmBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        container.addView(btnRow);

        var wrapper = new FrameLayout(activity);
        wrapper.setPadding(dp(18), dp(18), dp(18), dp(18));
        wrapper.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        warn.setContentView(wrapper);

        Window dw = warn.getWindow();
        if (dw != null) {
            dw.setBackgroundDrawableResource(android.R.color.transparent);
            dw.setGravity(Gravity.BOTTOM);
            dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        warn.show();
    }

    private void startExportLog() {
        if (exportRow != null) setRowAlpha(exportRow, false);
        if (exportStatusView != null) exportStatusView.setText("正在导出日志...");
        new Thread(() -> {
            String message = exportModuleLog();
            mainHandler.post(() -> {
                if (exportStatusView != null) exportStatusView.setText(message);
                if (exportRow != null) setRowAlpha(exportRow, true);
            });
        }, "am-export-log").start();
    }

    private String exportModuleLog() {
        try {
            File dir = activity.getExternalFilesDir(null);
            File src = dir != null ? new File(dir, "amautomix.log") : null;
            if (src == null || !src.isFile() || src.length() == 0) {
                return "导出失败：未找到日志文件，请先播放歌曲生成日志。";
            }
            byte[] data = Files.readAllBytes(src.toPath());
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "And-Mix_" + stamp + ".txt";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = activity.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return "导出失败：无法在 Download 目录创建文件。";
            try (OutputStream out = activity.getContentResolver().openOutputStream(uri)) {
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

    private View buildTopBar() {
        var bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(8), dp(12), dp(2));

        var backBtn = new TextView(activity);
        backBtn.setText("←");
        backBtn.setTextSize(22);
        backBtn.setTextColor(palette.onSurface);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setBackground(createCircleRipple());
        backBtn.setOnClickListener(v -> dialog.dismiss());
        bar.addView(backBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));

        var spacer = new View(activity);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        return bar;
    }

    private View buildStatusCard() {
        var card = buildCard();
        var row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(16), dp(14), dp(16));

        var dot = new View(activity);
        dot.setBackground(createCircleDrawable(palette.okGreen));
        var dotParams = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotParams.rightMargin = dp(12);
        row.addView(dot, dotParams);
        statusDotView = dot;

        var textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);
        var title = new TextView(activity);
        title.setText("运行中");
        title.setTextSize(15.5f);
        title.setTextColor(palette.okGreen);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        textCol.addView(title);
        runtimeStatusTitleView = title;

        var detail = new TextView(activity);
        detail.setTextSize(12.5f);
        detail.setTextColor(palette.onSurfaceSecondary);
        detail.setPadding(0, dp(2), 0, 0);
        textCol.addView(detail);
        runtimeStatusDetailView = detail;

        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        var refreshPill = new TextView(activity);
        refreshPill.setText("刷新");
        refreshPill.setTextSize(13);
        refreshPill.setTextColor(palette.primary);
        refreshPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        refreshPill.setPadding(dp(14), dp(7), dp(14), dp(7));
        refreshPill.setBackground(createPillRipple(palette.surfaceVariant));
        refreshPill.setOnClickListener(v -> refreshFromCore());
        var pillParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillParams.leftMargin = dp(8);
        row.addView(refreshPill, pillParams);

        card.addView(row);
        card.setLayoutParams(cardLayoutParams());
        return card;
    }

    private TextView buildSectionTitle(String text) {
        var tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(palette.sectionTitle);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(16), dp(14), dp(16), dp(8));
        return tv;
    }

    private LinearLayout buildCard() {
        var card = new LinearLayout(activity);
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
        var div = new View(activity);
        div.setBackgroundColor(palette.divider);
        var lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density * 0.6f)));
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
        var row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(14), dp(16), dp(14));
        row.setBackground(createRowRipple());

        var textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);
        var title = new TextView(activity);
        title.setText(titleText);
        title.setTextSize(16);
        title.setTextColor(palette.onSurface);
        textCol.addView(title);

        var summary = new TextView(activity);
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
        var sw = new Switch(activity);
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
        var row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(14), dp(16), dp(14));
        row.setBackground(createRowRipple());

        var textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);
        var title = new TextView(activity);
        title.setText(titleText);
        title.setTextSize(16);
        title.setTextColor(palette.onSurface);
        textCol.addView(title);

        var summary = new TextView(activity);
        summary.setText(summaryText);
        summary.setTextSize(12.5f);
        summary.setTextColor(palette.onSurfaceSecondary);
        summary.setPadding(0, dp(2), 0, 0);
        textCol.addView(summary);

        var colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = dp(10);
        row.addView(textCol, colLp);

        var value = new TextView(activity);
        value.setText(valueText);
        value.setTextSize(14);
        value.setTextColor(palette.onSurfaceSecondary);
        value.setSingleLine(true);
        value.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(value);

        var arrow = new TextView(activity);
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

    private static int volModeIndex(String mode) {
        for (int i = 0; i < VOL_MODE_VALUES.length; i++) {
            if (VOL_MODE_VALUES[i].equalsIgnoreCase(mode)) return i;
        }
        return 0;
    }

    private void showMiuixPicker(String titleText, String[] options, int currentIdx,
            java.util.function.IntConsumer onSelect) {
        showMiuixPicker(titleText, options, currentIdx, null, onSelect);
    }

    private void showMiuixPicker(String titleText, String[] options, int currentIdx,
            boolean[] enabledFlags,
            java.util.function.IntConsumer onSelect) {
        var picker = new Dialog(activity);
        picker.requestWindowFeature(Window.FEATURE_NO_TITLE);

        var container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        var bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(24));
        bg.setColor(palette.surface);
        container.setBackground(bg);
        container.setPadding(0, dp(20), 0, dp(12));

        var title = new TextView(activity);
        title.setText(titleText);
        title.setTextSize(18);
        title.setTextColor(palette.onSurface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        title.setPadding(dp(20), 0, dp(20), dp(14));
        container.addView(title);

        for (int i = 0; i < options.length; i++) {
            final int index = i;
            boolean itemEnabled = (enabledFlags == null || i >= enabledFlags.length || enabledFlags[i]);
            boolean selected = (i == currentIdx) && itemEnabled;
            var item = new LinearLayout(activity);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(22), dp(14), dp(22), dp(14));
            if (selected) {
                int tint = (palette.primary & 0x00FFFFFF) | 0x16000000;
                item.setBackgroundColor(tint);
            } else if (itemEnabled) {
                item.setBackground(createRowRipple());
            }

            var label = new TextView(activity);
            label.setText(options[i]);
            label.setTextSize(15);
            label.setTextColor(!itemEnabled ? palette.disabledText
                    : (selected ? palette.primary : palette.onSurface));
            if (selected) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            item.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (selected) {
                var check = new TextView(activity);
                check.setText("✓");
                check.setTextSize(16);
                check.setTextColor(palette.primary);
                check.setPadding(dp(8), 0, 0, 0);
                item.addView(check);
            }

            item.setEnabled(itemEnabled);
            item.setAlpha(itemEnabled ? 1.0f : 0.55f);
            if (itemEnabled) {
                item.setOnClickListener(v -> {
                    picker.dismiss();
                    onSelect.accept(index);
                });
            }
            container.addView(item);
        }

        var cancel = new TextView(activity);
        cancel.setText("取消");
        cancel.setTextSize(15);
        cancel.setTextColor(palette.onSurface);
        cancel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(dp(16), dp(13), dp(16), dp(13));
        cancel.setBackground(createPillRipple(palette.surfaceVariant));
        cancel.setOnClickListener(v -> picker.dismiss());
        var cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.setMargins(dp(20), dp(10), dp(20), dp(4));
        container.addView(cancel, cancelLp);

        var wrapper = new FrameLayout(activity);
        wrapper.setPadding(dp(16), dp(16), dp(16), dp(16));
        wrapper.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        picker.setContentView(wrapper);

        Window dw = picker.getWindow();
        if (dw != null) {
            dw.setBackgroundDrawableResource(android.R.color.transparent);
            dw.setGravity(Gravity.BOTTOM);
            dw.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        picker.show();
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
}
