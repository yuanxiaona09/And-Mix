package dev.amautomix.diagnostics

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class AutoMixChoice<T>(val value: T, val label: String, val shortLabel: String, val summary: String = "")

object AutoMixOptions {
    val autoMixModes = listOf(
        AutoMixChoice(
            ModuleSettings.MODE_26,
            "macOS 26 核心（默认）",
            "26 核心",
            "经典 macOS 26 智能过渡策略，\n过渡平滑自然，适合大多数流行与电子曲目",
        ),
        AutoMixChoice(
            ModuleSettings.MODE_27,
            "macOS 27 核心",
            "27 核心",
            "新增 Dance / Hip-Hop / Pop 策略与 RemixFX，\n支持风格化节拍过渡与空间音频对齐",
        ),
        AutoMixChoice(
            ModuleSettings.MODE_NATIVE,
            "交叉淡入淡出",
            "交叉淡入淡出",
            "使用 Apple Music 原生交叉淡入淡出，\n如需完全关闭过渡，请前往 Apple Music 原生设置关闭",
        ),
    )

    val engines = listOf(
        AutoMixChoice(ModuleSettings.ENGINE_SOXR, "SoXR VHQ（极高精度）", "SoXR VHQ"),
        AutoMixChoice(ModuleSettings.ENGINE_KAISER, "Kaiser Sinc（零延迟）", "Kaiser Sinc"),
    )

    val ratesAutoSystem = listOf(
        AutoMixChoice(ModuleSettings.RATE_AUTO, "自动（跟随系统）", "自动"),
        AutoMixChoice(ModuleSettings.RATE_44100, "44.1 kHz", "44.1 kHz"),
        AutoMixChoice(ModuleSettings.RATE_48000, "48 kHz", "48 kHz"),
        AutoMixChoice(ModuleSettings.RATE_88200, "88.2 kHz", "88.2 kHz"),
        AutoMixChoice(ModuleSettings.RATE_96000, "96 kHz", "96 kHz"),
        AutoMixChoice(ModuleSettings.RATE_176400, "176.4 kHz", "176.4 kHz"),
        AutoMixChoice(ModuleSettings.RATE_192000, "192 kHz", "192 kHz"),
    )

    val ratesAutoMix48 = listOf(
        AutoMixChoice(ModuleSettings.RATE_AUTO, "自动（默认 48 kHz）", "自动"),
        AutoMixChoice(ModuleSettings.RATE_44100, "44.1 kHz", "44.1 kHz"),
        AutoMixChoice(ModuleSettings.RATE_48000, "48 kHz", "48 kHz"),
        AutoMixChoice(ModuleSettings.RATE_88200, "88.2 kHz", "88.2 kHz"),
        AutoMixChoice(ModuleSettings.RATE_96000, "96 kHz", "96 kHz"),
        AutoMixChoice(ModuleSettings.RATE_176400, "176.4 kHz", "176.4 kHz"),
        AutoMixChoice(ModuleSettings.RATE_192000, "192 kHz", "192 kHz"),
    )

    val ratesManualOnly = listOf(
        AutoMixChoice(ModuleSettings.RATE_44100, "44.1 kHz", "44.1 kHz"),
        AutoMixChoice(ModuleSettings.RATE_48000, "48 kHz", "48 kHz"),
        AutoMixChoice(ModuleSettings.RATE_88200, "88.2 kHz", "88.2 kHz"),
        AutoMixChoice(ModuleSettings.RATE_96000, "96 kHz（默认）", "96 kHz"),
        AutoMixChoice(ModuleSettings.RATE_176400, "176.4 kHz", "176.4 kHz"),
        AutoMixChoice(ModuleSettings.RATE_192000, "192 kHz", "192 kHz"),
    )

    val volModes = listOf(
        AutoMixChoice(ModuleSettings.VOL_MODE_HARDWARE, "硬件音量（DAC 芯片衰减）", "硬件音量"),
        AutoMixChoice(ModuleSettings.VOL_MODE_DIGITAL, "软件音量（100 级浮点衰减）", "软件音量"),
        AutoMixChoice(ModuleSettings.VOL_MODE_FIXED_0DB, "固定 0 dB（满电平直通）", "固定 0 dB"),
    )

    val outputBits = listOf(
        AutoMixChoice("auto", "自动", "自动"),
        AutoMixChoice("16", "16-bit PCM", "16-bit"),
        AutoMixChoice("24", "24-bit PCM", "24-bit"),
        AutoMixChoice("32", "32-bit Float", "Float32"),
    )
}

enum class InjectionStatusKind { RUNNING, PROBING, BOUND_IDLE, NOT_INJECTED }

class AutoMixUiController(private val appContext: Context) {
    companion object {
        private const val KEY_WALLPAPER_COLOR = "ui_wallpaper_color"

        @Volatile private var remotePrefs: SharedPreferences? = null
        @Volatile private var xposedServiceBound: Boolean = false
        @Volatile private var serviceListenerRegistered: Boolean = false
    }

    private val preferences: SharedPreferences =
        appContext.getSharedPreferences(ModuleSettings.PREFS, Context.MODE_PRIVATE)
    private val uiHandler = Handler(Looper.getMainLooper())
    private var audioManager: AudioManager? = null
    private var dacCallback: AudioDeviceCallback? = null
    private var statusReceiver: BroadcastReceiver? = null
    private var started = false

    var snapshot by mutableStateOf(ModuleSettings.read(preferences).withExclusive(false))
        private set
    var coreRunning by mutableStateOf(false)
        private set
    var coreProbeTimedOut by mutableStateOf(false)
        private set
    var coreExclusiveActive by mutableStateOf(false)
        private set
    var coreUltrasonicKeepAlive by mutableStateOf(false)
        private set
    var coreBitPerfectActive by mutableStateOf(false)
        private set
    var coreBpDirect by mutableStateOf(false)
        private set
    var coreExclusiveMode by mutableStateOf("none")
        private set
    var coreUsbGranted by mutableStateOf(false)
        private set
    var coreNativeCrossFadeOn by mutableStateOf(true)
        private set
    var coreHiResLosslessOn by mutableStateOf(false)
        private set
    var coreDolbyAtmosOn by mutableStateOf(false)
        private set
    var coreVolMode by mutableStateOf(ModuleSettings.VOL_MODE_HARDWARE)
        private set
    var coreVolPercent by mutableStateOf(DacVolumeStore.DEFAULT_NEW_DAC_PERCENT)
        private set
    var coreHwVolActive by mutableStateOf(false)
        private set
    var coreHwVolUnsupported by mutableStateOf(false)
        private set
    var coreHwVolDb by mutableStateOf(0.0)
        private set
    var coreVersion by mutableStateOf<String?>(null)
        private set
    var lastExclusiveNote by mutableStateOf<String?>(null)
        private set
    var detectedDacName by mutableStateOf<String?>(null)
        private set
    var xposedBound by mutableStateOf(xposedServiceBound)
        private set
    var exportingLog by mutableStateOf(false)
        private set
    var exportStatusMessage by mutableStateOf<String?>(null)
        private set
    var dynamicWallpaperColor by mutableStateOf(preferences.getBoolean(KEY_WALLPAPER_COLOR, false))
        private set

    fun updateDynamicWallpaperColor(enabled: Boolean) {
        dynamicWallpaperColor = enabled
        preferences.edit().putBoolean(KEY_WALLPAPER_COLOR, enabled).apply()
    }

    val moduleVersionName: String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")

    val moduleVersionCode: Long = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).longVersionCode
    }.getOrDefault(0L)

    val injectionStatus: InjectionStatusKind
        get() = when {
            coreRunning -> InjectionStatusKind.RUNNING
            !coreProbeTimedOut -> InjectionStatusKind.PROBING
            xposedBound -> InjectionStatusKind.BOUND_IDLE
            else -> InjectionStatusKind.NOT_INJECTED
        }

    val exclusiveLockedByDolby: Boolean
        get() = coreRunning && coreDolbyAtmosOn

    val canToggleExclusive: Boolean
        get() = coreRunning && detectedDacName != null && !exclusiveLockedByDolby

    val effectiveExclusive: Boolean
        get() = canToggleExclusive && coreExclusiveActive

    val effectiveUltrasonicKeepAlive: Boolean
        get() = effectiveExclusive && coreUltrasonicKeepAlive

    val autoMixLockedByHiRes: Boolean
        get() = coreRunning && coreHiResLosslessOn

    val effectiveAutoMix: Boolean
        get() = !autoMixLockedByHiRes && snapshot.autoMix()

    val effectiveAutoMixMode: String
        get() = if (autoMixLockedByHiRes) ModuleSettings.MODE_NATIVE else snapshot.autoMixMode()

    val hqLocked: Boolean
        get() = effectiveExclusive && (effectiveAutoMix || coreNativeCrossFadeOn)

    val effectiveHqResample: Boolean
        get() = hqLocked || snapshot.hqResample()

    private val probeTimeoutTask = Runnable {
        if (!coreRunning) {
            coreProbeTimedOut = true
            refreshDacState(false)
        }
    }

    fun start() {
        if (started) return
        started = true
        bindRemotePreferences()
        reloadSavedSnapshot()
        registerStatusReceiver()
        registerDacCallback()
        requestRuntimeStatus()
    }

    fun stop() {
        if (!started) return
        started = false
        uiHandler.removeCallbacks(sendPendingVolume)
        if (volumeDragActive) {
            volumeDragActive = false
            pendingVolumePercent = null
            sendVolume(coreVolPercent, true)
        }
        uiHandler.removeCallbacks(probeTimeoutTask)
        statusReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        statusReceiver = null
        val am = audioManager
        val cb = dacCallback
        if (am != null && cb != null) {
            runCatching { am.unregisterAudioDeviceCallback(cb) }
        }
        dacCallback = null
    }

    fun reloadSavedSnapshot() {
        val local = ModuleSettings.read(preferences)
        val global = ModuleSettings.readGlobal(appContext)
        val best = ModuleSettings.pickNewest(local, global) ?: local
        snapshot = best.withExclusive(false)
        ModuleSettings.write(preferences, snapshot)
    }

    fun requestRuntimeStatus() {
        coreRunning = false
        coreProbeTimedOut = false
        xposedBound = xposedServiceBound
        refreshDacState(false)
        uiHandler.removeCallbacks(probeTimeoutTask)
        uiHandler.postDelayed(probeTimeoutTask, 1000L)
        runCatching {
            val req = Intent(ModuleSettings.ACTION_STATUS_REQUEST).setPackage("com.apple.android.music")
            appContext.sendBroadcast(req)
        }
    }

    fun updateAutoMixMode(mode: String) {
        if (autoMixLockedByHiRes) return
        val amOn = !ModuleSettings.MODE_NATIVE.equals(mode, ignoreCase = true)
        val next = ModuleSettings.Snapshot(
            amOn,
            snapshot.hqResample(),
            effectiveExclusive,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            snapshot.resampleEngine(),
            coreVolMode,
            mode,
            System.currentTimeMillis(),
            snapshot.exclusiveUltrasonicKeepAlive(),
        )
        commitSnapshot(next)
    }

    fun updateHqResample(enabled: Boolean) {
        if (hqLocked) return
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            enabled,
            effectiveExclusive,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            snapshot.resampleEngine(),
            coreVolMode,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            snapshot.exclusiveUltrasonicKeepAlive(),
        )
        commitSnapshot(next)
    }

    fun updateExclusive(enabled: Boolean) {
        if (!canToggleExclusive) return
        val rememberedUltrasonic = snapshot.exclusiveUltrasonicKeepAlive()
        coreExclusiveActive = enabled
        coreUltrasonicKeepAlive = enabled && rememberedUltrasonic
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            snapshot.hqResample() || (enabled && (effectiveAutoMix || coreNativeCrossFadeOn)),
            enabled,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            snapshot.resampleEngine(),
            coreVolMode,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            rememberedUltrasonic,
        )
        commitSnapshot(next)
    }

    fun updateExclusiveUltrasonicKeepAlive(enabled: Boolean) {
        if (!effectiveExclusive) return
        coreUltrasonicKeepAlive = enabled
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            snapshot.hqResample(),
            effectiveExclusive,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            snapshot.resampleEngine(),
            coreVolMode,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            enabled,
        )
        commitSnapshot(next)
    }

    fun isAppleMusicIgnoringBatteryOptimizations(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations("com.apple.android.music") }.getOrDefault(true)
    }

    fun shouldPromptBackgroundBattery(): Boolean {
        if (preferences.getBoolean("dismiss_exclusive_bg_prompt", false)) return false
        return !isAppleMusicIgnoringBatteryOptimizations()
    }

    fun dismissBackgroundBatteryPrompt() {
        preferences.edit().putBoolean("dismiss_exclusive_bg_prompt", true).apply()
    }

    fun openAppleMusicAppSettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", "com.apple.android.music", null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun updateExclusiveVolMode(mode: String) {
        val effective = if (ModuleSettings.VOL_MODE_HARDWARE.equals(mode, ignoreCase = true) && coreHwVolUnsupported) {
            ModuleSettings.VOL_MODE_DIGITAL
        } else {
            mode
        }
        coreVolMode = effective
        runCatching {
            val intent = Intent(ModuleSettings.ACTION_SET_DAC_VOLUME)
                .setPackage("com.apple.android.music")
                .putExtra(ModuleSettings.EXTRA_VOL_MODE, effective)
            appContext.sendBroadcast(intent)
        }
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            snapshot.hqResample(),
            effectiveExclusive,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            snapshot.resampleEngine(),
            effective,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            snapshot.exclusiveUltrasonicKeepAlive(),
        )
        commitSnapshot(next)
    }

    private var lastVolBroadcastMs = -35L
    private var volumeDragActive = false
    private var volumeAckHoldUntilMs = 0L
    private var pendingVolumePercent: Int? = null
    private val sendPendingVolume = Runnable { flushVolumePreview() }

    fun updateExclusiveVolPercent(percent: Int, finalCommit: Boolean = false) {
        val clamped = DacVolumeStore.clampPercent(percent)
        val changed = coreVolPercent != clamped
        coreVolPercent = clamped
        volumeDragActive = !finalCommit
        if (finalCommit) {
            uiHandler.removeCallbacks(sendPendingVolume)
            pendingVolumePercent = null
            volumeAckHoldUntilMs = SystemClock.uptimeMillis() + 450L
            sendVolume(clamped, true)
            return
        }
        if (!changed) return
        pendingVolumePercent = clamped
        val remainingMs = 35L - (SystemClock.uptimeMillis() - lastVolBroadcastMs)
        uiHandler.removeCallbacks(sendPendingVolume)
        if (remainingMs <= 0) flushVolumePreview()
        else uiHandler.postDelayed(sendPendingVolume, remainingMs)
    }

    private fun flushVolumePreview() {
        val percent = pendingVolumePercent ?: return
        pendingVolumePercent = null
        sendVolume(percent, false)
    }

    private fun sendVolume(percent: Int, finalCommit: Boolean) {
        lastVolBroadcastMs = SystemClock.uptimeMillis()
        runCatching {
            val intent = Intent(ModuleSettings.ACTION_SET_DAC_VOLUME)
                .setPackage("com.apple.android.music")
                .putExtra(ModuleSettings.EXTRA_VOL_PERCENT, percent)
                .putExtra("reply", finalCommit)
            appContext.sendBroadcast(intent)
        }
    }

    fun updateResampleEngine(engine: String) {
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            snapshot.hqResample(),
            effectiveExclusive,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            engine,
            coreVolMode,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            snapshot.exclusiveUltrasonicKeepAlive(),
        )
        commitSnapshot(next)
    }

    fun updatePresetRate(rate: Int) {
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            snapshot.hqResample(),
            effectiveExclusive,
            rate,
            snapshot.exclusiveRate(),
            snapshot.outputBits(),
            snapshot.resampleEngine(),
            coreVolMode,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            snapshot.exclusiveUltrasonicKeepAlive(),
        )
        commitSnapshot(next)
    }

    fun updateOutputBits(bits: String) {
        val next = ModuleSettings.Snapshot(
            snapshot.autoMix(),
            snapshot.hqResample(),
            effectiveExclusive,
            snapshot.presetRate(),
            snapshot.exclusiveRate(),
            bits,
            snapshot.resampleEngine(),
            coreVolMode,
            snapshot.autoMixMode(),
            System.currentTimeMillis(),
            snapshot.exclusiveUltrasonicKeepAlive(),
        )
        commitSnapshot(next)
    }

    private fun commitSnapshot(next: ModuleSettings.Snapshot) {
        val persisted = next.withExclusive(false)
        snapshot = persisted
        ModuleSettings.write(preferences, persisted)
        remotePrefs?.let { remote ->
            runCatching { ModuleSettings.write(remote, next) }
        }
        ModuleSettings.broadcast(appContext, next)
        ModuleSettings.publishGlobal(appContext, persisted)
    }

    fun exportLogAsync() {
        if (exportingLog) return
        exportingLog = true
        exportStatusMessage = "正在从 Apple Music 读取并导出诊断日志..."
        Thread {
            val result = exportModuleLog()
            uiHandler.post {
                exportingLog = false
                exportStatusMessage = result
            }
        }.apply {
            name = "am-log-export"
            isDaemon = true
            start()
        }
    }

    private fun refreshDacState(coreExclusive: Boolean) {
        detectedDacName = ModuleSettings.detectExternalDac(appContext)
        coreExclusiveActive = coreRunning && detectedDacName != null && coreExclusive
    }

    private fun registerStatusReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (ModuleSettings.ACTION_STATUS_REPLY != intent.action) return
                coreRunning = true
                coreProbeTimedOut = false
                uiHandler.removeCallbacks(probeTimeoutTask)
                val coreEx = intent.getBooleanExtra(ModuleSettings.EXTRA_EXCLUSIVE_ACTIVE, false)
                coreUltrasonicKeepAlive = coreEx && intent.getBooleanExtra(
                    ModuleSettings.EXTRA_ULTRASONIC_KEEPALIVE_ACTIVE,
                    false,
                )
                coreBitPerfectActive = intent.getBooleanExtra(ModuleSettings.EXTRA_BITPERFECT_ACTIVE, false)
                coreBpDirect = intent.getBooleanExtra(ModuleSettings.EXTRA_BP_DIRECT, false)
                coreExclusiveMode = intent.getStringExtra(ModuleSettings.EXTRA_EXCLUSIVE_MODE) ?: "none"
                coreUsbGranted = intent.getBooleanExtra(ModuleSettings.EXTRA_USB_GRANTED, false)
                coreNativeCrossFadeOn = intent.getBooleanExtra(ModuleSettings.EXTRA_NATIVE_CROSSFADE_ON, true)
                coreHiResLosslessOn = intent.getBooleanExtra(ModuleSettings.EXTRA_HIRES_LOSSLESS_ON, false)
                coreDolbyAtmosOn = intent.getBooleanExtra(ModuleSettings.EXTRA_DOLBY_ATMOS_ON, false)
                intent.getStringExtra(ModuleSettings.EXTRA_VOL_MODE)?.takeIf { it.isNotEmpty() }?.let {
                    coreVolMode = it
                }
                val pct = intent.getIntExtra(ModuleSettings.EXTRA_VOL_PERCENT, -1)
                if (pct in 0..100 && !volumeDragActive
                    && (SystemClock.uptimeMillis() >= volumeAckHoldUntilMs || pct == coreVolPercent)
                ) {
                    coreVolPercent = pct
                }
                coreHwVolActive = intent.getBooleanExtra(ModuleSettings.EXTRA_HW_VOL_ACTIVE, false)
                coreHwVolUnsupported = intent.getBooleanExtra(ModuleSettings.EXTRA_HW_VOL_UNSUPPORTED, false)
                coreHwVolDb = intent.getDoubleExtra(ModuleSettings.EXTRA_HW_VOL_DB, 0.0)
                coreVersion = intent.getStringExtra(ModuleSettings.EXTRA_CORE_VERSION)
                val note = intent.getStringExtra(ModuleSettings.EXTRA_EXCLUSIVE_NOTE)
                if (!note.isNullOrEmpty()) lastExclusiveNote = note
                refreshDacState(coreEx)
            }
        }
        statusReceiver = receiver
        val filter = IntentFilter(ModuleSettings.ACTION_STATUS_REPLY)
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(receiver, filter)
        }
    }

    private fun registerDacCallback() {
        audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val am = audioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                uiHandler.post { refreshDacState(coreExclusiveActive) }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                uiHandler.post { refreshDacState(coreExclusiveActive) }
            }
        }
        dacCallback = cb
        am.registerAudioDeviceCallback(cb, uiHandler)
    }

    private fun bindRemotePreferences() {
        if (serviceListenerRegistered) {
            xposedBound = xposedServiceBound
            return
        }
        serviceListenerRegistered = true
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    xposedServiceBound = true
                    uiHandler.post { xposedBound = true }
                    runCatching {
                        val remote = service.getRemotePreferences(ModuleSettings.PREFS)
                        remotePrefs = remote
                        if (remote != null) {
                            ModuleSettings.write(remote, ModuleSettings.read(preferences))
                        }
                    }
                }

                override fun onServiceDied(service: XposedService) {
                    xposedServiceBound = false
                    remotePrefs = null
                    uiHandler.post { xposedBound = false }
                }
            })
        }.onFailure {
            serviceListenerRegistered = false
        }
    }

    private fun exportModuleLog(): String {
        val token = "${System.currentTimeMillis()}_${System.nanoTime() and 0xFFFF}"
        val tempFile = SettingsProvider.prepareLogExport(appContext, token)
            ?: return "导出失败：无法创建临时导出文件。"
        val exportUri = Uri.parse("content://${SettingsProvider.AUTHORITY}/log_export/$token")
        val latch = CountDownLatch(1)
        val replyOk = AtomicBoolean(false)
        val replyErr = AtomicReference<String?>(null)
        val replyFile = AtomicReference<String?>(null)
        val replyBytes = java.util.concurrent.atomic.AtomicLong(0L)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (ModuleSettings.ACTION_EXPORT_LOG_REPLY != intent.action) return
                if (token != intent.getStringExtra(ModuleSettings.EXTRA_LOG_TOKEN)) return
                replyOk.set(intent.getBooleanExtra(ModuleSettings.EXTRA_LOG_OK, false))
                replyErr.set(intent.getStringExtra(ModuleSettings.EXTRA_LOG_ERROR))
                replyFile.set(intent.getStringExtra(ModuleSettings.EXTRA_LOG_FILE))
                replyBytes.set(intent.getLongExtra(ModuleSettings.EXTRA_LOG_BYTES, 0L))
                latch.countDown()
            }
        }
        try {
            val filter = IntentFilter(ModuleSettings.ACTION_EXPORT_LOG_REPLY)
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(receiver, filter)
            }
            runCatching {
                appContext.grantUriPermission(
                    "com.apple.android.music",
                    exportUri,
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val req = Intent(ModuleSettings.ACTION_EXPORT_LOG)
                .setPackage("com.apple.android.music")
                .putExtra(ModuleSettings.EXTRA_LOG_TOKEN, token)
            appContext.sendBroadcast(req)

            val received = latch.await(6L, TimeUnit.SECONDS)
            if (!received) {
                return "导出失败：未收到宿主应用响应，请确认其正在运行且模块已激活。"
            }
            if (!replyOk.get()) {
                val err = replyErr.get()
                return if (!err.isNullOrEmpty()) "导出失败：$err" else "导出失败：未生成诊断日志。"
            }
            val directFile = replyFile.get()
            if (!directFile.isNullOrEmpty()) {
                val bytes = replyBytes.get()
                val sizeText = if (bytes >= 1024L * 1024L) {
                    String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
                } else {
                    String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                }
                return "已导出：Download/$directFile（$sizeText）"
            }
            val fileLen = tempFile.length()
            if (!tempFile.isFile || fileLen <= 0L) {
                return "导出失败：日志文件为空。"
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "And-Mix_$stamp.txt"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "导出失败：无法在 Download 目录创建文件。"
            FileInputStream(tempFile).use { input ->
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    input.copyTo(out)
                    out.flush()
                } ?: return "导出失败：无法打开目标文件流。"
            }
            val sizeText = if (fileLen >= 1024L * 1024L) {
                String.format(Locale.US, "%.2f MB", fileLen / (1024.0 * 1024.0))
            } else {
                String.format(Locale.US, "%.1f KB", fileLen / 1024.0)
            }
            return "已导出：Download/$fileName（$sizeText）"
        } catch (failure: Exception) {
            return "导出失败：${failure.javaClass.simpleName} ${failure.message ?: ""}"
        } finally {
            runCatching { appContext.unregisterReceiver(receiver) }
            runCatching {
                appContext.revokeUriPermission(
                    exportUri,
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            SettingsProvider.clearLogExport(token)
            runCatching { tempFile.delete() }
        }
    }
}
