package dev.amautomix.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text as M3Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.amautomix.experimental.R
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import com.itos.coui.button.Button as CouiButton
import com.itos.coui.button.CouiButtonStyle
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.dialog.LoadingDialog
import kotlin.math.roundToInt
import com.itos.coui.slider.CouiSliderDefaults
import com.itos.coui.slider.Slider as CouiSlider
import com.itos.coui.effect.LocalCouiContourGlowEnabled
import com.itos.coui.effect.couiButtonFeedback
import com.itos.coui.icons.CouiIcons
import com.itos.coui.input.CouiHapticFeedback
import com.itos.coui.input.performCouiHapticFeedback
import com.itos.coui.layout.CouiPageColors
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Divider
import com.itos.coui.layout.Group
import com.itos.coui.layout.Item
import com.itos.coui.layout.Scaffold
import com.itos.coui.menu.CouiMenuItem
import com.itos.coui.menu.Menu
import com.itos.coui.menu.ProvideCouiMenuBackdrop
import com.itos.coui.menu.couiMenuAnchor
import com.itos.coui.menu.rememberCouiMenuAnchor
import com.itos.coui.menu.rememberCouiWindowBackdrop
import com.itos.coui.navigation3.CouiBackPreset
import com.itos.coui.navigation3.PredictiveBackNavDisplay
import com.itos.coui.scroll.couiVerticalScroll
import com.itos.coui.shape.CouiShape
import com.itos.coui.switch.Switch
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text
import com.itos.coui.theme.CouiTheme
import com.itos.coui.theme.LocalCouiDarkTheme
import com.itos.coui.topappbar.CouiTopAppBarDefaults
import com.itos.coui.topappbar.LargeTopAppBar
import com.itos.coui.topappbar.TopAppBarButton

private val DefaultLightScheme = lightColorScheme(
    primary = Color(0xFF0A59F7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE7FF),
    onPrimaryContainer = Color(0xFF001B4D),
    background = Color(0xFFF6F7F9),
    surface = Color(0xFFF6F7F9),
    surfaceBright = Color(0xFFFFFFFF),
    onSurface = Color(0xFF111418),
    onSurfaceVariant = Color(0xFF646C79),
)

private val DefaultDarkScheme = darkColorScheme(
    primary = Color(0xFF4E8BFF),
    onPrimary = Color(0xFF001B4D),
    primaryContainer = Color(0xFF003285),
    onPrimaryContainer = Color(0xFFDCE7FF),
    background = Color(0xFF000000),
    surface = Color(0xFF000000),
    surfaceBright = Color(0xFF1A1C1F),
    onSurface = Color(0xFFF3F5F8),
    onSurfaceVariant = Color(0xFF949CA9),
)

@Composable
fun AutoMixCouiRoot(
    controller: AutoMixUiController,
    onExit: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val useWallpaper = controller.dynamicWallpaperColor
    val colorScheme = if (useWallpaper) {
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else {
        if (dark) DefaultDarkScheme else DefaultLightScheme
    }

    MaterialTheme(colorScheme = colorScheme) {
        CompositionLocalProvider(
            LocalCouiDarkTheme provides dark,
            LocalCouiContourGlowEnabled provides true,
        ) {
            ProvideCouiMenuBackdrop(isolateContent = false) { windowSource ->
                Box(Modifier.fillMaxSize().then(windowSource)) {
                    AutoMixNavHost(
                        controller = controller,
                        dark = dark,
                        onExit = onExit,
                    )
                }
            }
        }
    }
}

@Composable
private fun AutoMixNavHost(
    controller: AutoMixUiController,
    dark: Boolean,
    onExit: () -> Unit,
) {
    var inAbout by rememberSaveable { mutableStateOf(false) }
    val backStack = remember(inAbout) {
        if (inAbout) listOf("main", "about") else listOf("main")
    }
    val mainPage by rememberUpdatedState<@Composable () -> Unit> {
        AutoMixMainPage(
            controller = controller,
            dark = dark,
            onOpenAbout = { inAbout = true },
            onExit = onExit,
        )
    }
    val aboutPage by rememberUpdatedState<@Composable () -> Unit> {
        AutoMixAboutPage(
            controller = controller,
            dark = dark,
            onBack = { inAbout = false },
        )
    }
    val entries = rememberDecoratedNavEntries(
        backStack = backStack,
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator<String>()),
    ) { route ->
        NavEntry(route) {
            if (route == "about") aboutPage() else mainPage()
        }
    }
    PredictiveBackNavDisplay(
        entries = entries,
        preset = CouiBackPreset.AOSP,
        onBack = {
            if (inAbout) inAbout = false else onExit()
        },
    )
}

@Composable
private fun BackNavButton(onClick: () -> Unit) {
    if (Build.VERSION.SDK_INT >= 34) {
        TopAppBarButton(onClick = onClick) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
        }
    } else {
        IconButton(onClick = onClick) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
        }
    }
}

@Composable
private fun AutoMixMainPage(
    controller: AutoMixUiController,
    dark: Boolean,
    onOpenAbout: () -> Unit,
    onExit: () -> Unit,
) {
    val scroll = rememberScrollState()
    val behavior = CouiTopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        canScroll = { scroll.maxValue > 0 },
    )
    val density = LocalDensity.current
    val pageColors = CouiPageDefaults.themeColors(dark)

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(behavior.nestedScrollConnection),
        containerColor = pageColors.background,
        topBar = {
            LargeTopAppBar(
                title = { M3Text("And-Mix", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { BackNavButton(onClick = onExit) },
                scrollBehavior = behavior,
                dark = dark,
                colors = CouiTopAppBarDefaults.colors(
                    titleColor = MaterialTheme.colorScheme.onSurface,
                    dark = dark,
                ),
            )
        },
    ) { innerPadding ->
        val contentPadding = remember(behavior.state, innerPadding, density) {
            behavior.state.contentPadding(innerPadding, density)
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding)
                .couiVerticalScroll(scroll)
                .padding(contentPadding)
                .padding(bottom = 28.dp),
        ) {
            // 1. 顶部状态区（大状态横条 + 一行 4 个等高小方块）
            StatusOverviewSection(
                controller = controller,
                dark = dark,
                colors = pageColors,
                onOpenAbout = onOpenAbout,
            )

            Spacer(Modifier.height(6.dp))

            // 2. 中间功能设置区
            SettingsSections(controller = controller, dark = dark, colors = pageColors)

            // 3. 个性化设置区（壁纸取色，默认关闭）
            Group(
                title = "个性化",
                footer = "开启后界面强调色与背景将跟随系统壁纸动态变化，\n关闭则保持 COUI 原生配色",
                colors = pageColors,
            ) {
                CouiSwitchItem(
                    title = "壁纸取色",
                    summary = "跟随系统壁纸生成动态主题色",
                    checked = controller.dynamicWallpaperColor,
                    enabled = true,
                    dark = dark,
                    colors = pageColors,
                    extraTopPadding = false,
                    onCheckedChange = { controller.updateDynamicWallpaperColor(it) },
                )
            }

            // 4. 关于入口区
            Group(
                title = "关于",
                colors = pageColors,
            ) {
                Item(
                    onClick = onOpenAbout,
                    title = { Text(text = "关于 And-Mix", kind = CouiTextKind.ItemTitle, color = pageColors.title) },
                    summary = {
                        Text(
                            text = "版本 ${controller.moduleVersionName} · 模块信息与诊断日志导出",
                            kind = CouiTextKind.ItemSummary,
                            color = pageColors.summary,
                        )
                    },
                    trailing = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = pageColors.summary,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun StatusOverviewSection(
    controller: AutoMixUiController,
    dark: Boolean,
    colors: CouiPageColors,
    onOpenAbout: () -> Unit,
) {
    val accent = CouiTheme.colorScheme.accent
    val okGreen = if (dark) Color(0xFF34D399) else Color(0xFF059669)
    val warnOrange = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
    val errRed = if (dark) Color(0xFFF87171) else Color(0xFFDC2626)

    val (dotColor, statusTitle, statusSubtitle) = when (controller.injectionStatus) {
        InjectionStatusKind.RUNNING -> {
            val ver = controller.coreVersion?.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""
            Triple(okGreen, "已注入运行中", "Apple Music 核心在线$ver")
        }
        InjectionStatusKind.PROBING -> Triple(colors.summary, "正在检测状态", "等待 Apple Music 核心响应")
        InjectionStatusKind.BOUND_IDLE -> Triple(warnOrange, "已激活 · 待运行", "请在 Apple Music 中播放后刷新")
        InjectionStatusKind.NOT_INJECTED -> Triple(errRed, "未注入", "请在 LSPosed 启用并勾选 Apple Music")
    }

    // 顶部大状态横条
    val bannerSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(CouiShape(22.dp, 3f))
            .background(colors.card)
            .couiButtonFeedback(dark, bannerSource, enabled = true, list = true)
            .clickable(bannerSource, indication = null, role = Role.Button) {
                controller.requestRuntimeStatus()
            }
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(text = statusTitle, kind = CouiTextKind.ItemTitle, color = dotColor)
                Spacer(Modifier.height(2.dp))
                Text(text = statusSubtitle, kind = CouiTextKind.ItemSummary, color = colors.summary)
            }
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = "刷新状态",
                tint = colors.summary,
                modifier = Modifier.size(20.dp),
            )
        }
    }

    Spacer(Modifier.height(8.dp))

    // 一行 4 个等高小方块
    val snap = controller.snapshot
    val autoMixValue = when {
        controller.autoMixLockedByHiRes -> "交叉淡入"
        snap.isCore27() -> "27 核心"
        snap.isCore26() -> "26 核心"
        else -> "交叉淡入"
    }
    val hqValue = when {
        controller.hqLocked -> "已锁定"
        controller.effectiveHqResample -> {
            if (ModuleSettings.ENGINE_KAISER.equals(snap.resampleEngine(), ignoreCase = true)) "Kaiser" else "SoXR"
        }
        else -> "已关闭"
    }
    val bpSuffix = if (controller.coreBpDirect) " (BP)" else ""
    val exValue = when {
        controller.effectiveExclusive && controller.coreExclusiveMode == "uac2" -> "UAC2$bpSuffix"
        controller.effectiveExclusive && controller.coreExclusiveMode == "uac1" -> "UAC1$bpSuffix"
        controller.effectiveExclusive && controller.coreBitPerfectActive -> "直通$bpSuffix"
        controller.effectiveExclusive -> "已开启$bpSuffix"
        controller.detectedDacName != null -> "未开启"
        else -> "无 DAC"
    }
    val shortVersion = controller.moduleVersionName.replace("-beta", "b")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CompactStatusTile(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            dark = dark,
            colors = colors,
            icon = Icons.Rounded.Star,
            iconTint = if (controller.effectiveAutoMix) accent else colors.summary,
            label = "混音核心",
            value = autoMixValue,
        )
        CompactStatusTile(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            dark = dark,
            colors = colors,
            icon = Icons.Rounded.PlayArrow,
            iconTint = if (controller.effectiveHqResample) accent else colors.summary,
            label = "重采样",
            value = hqValue,
        )
        CompactStatusTile(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            dark = dark,
            colors = colors,
            icon = Icons.Rounded.Build,
            iconTint = if (controller.effectiveExclusive) okGreen else colors.summary,
            label = "独占",
            value = exValue,
        )
        CompactStatusTile(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            dark = dark,
            colors = colors,
            icon = Icons.Rounded.Info,
            iconTint = accent,
            label = "版本",
            value = shortVersion,
            onClick = onOpenAbout,
        )
    }
}

@Composable
private fun CompactStatusTile(
    modifier: Modifier,
    dark: Boolean,
    colors: CouiPageColors,
    icon: ImageVector,
    iconTint: Color,
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
) {
    val shape = CouiShape(18.dp, 3f)
    val baseMod = modifier
        .clip(shape)
        .background(colors.card)
    val clickMod = if (onClick != null) {
        val source = remember { MutableInteractionSource() }
        baseMod
            .couiButtonFeedback(dark, source, enabled = true, list = true)
            .clickable(source, indication = null, role = Role.Button, onClick = onClick)
    } else {
        baseMod
    }
    Column(
        modifier = clickMod.padding(horizontal = 8.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.height(6.dp))
        M3Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(2.dp))
        M3Text(
            text = label,
            fontSize = 11.sp,
            color = colors.summary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SettingsSections(
    controller: AutoMixUiController,
    dark: Boolean,
    colors: CouiPageColors,
) {
    val snap = controller.snapshot
    val context = LocalContext.current

    var coreMenuOpen by remember { mutableStateOf(false) }
    var engineMenuOpen by remember { mutableStateOf(false) }
    var rateMenuOpen by remember { mutableStateOf(false) }
    var bitsMenuOpen by remember { mutableStateOf(false) }
    var volModeMenuOpen by remember { mutableStateOf(false) }
    var fixed0dBDialogOpen by rememberSaveable { mutableStateOf(false) }
    var bgBatteryDialogOpen by rememberSaveable { mutableStateOf(false) }
    var bgBatteryDontShowAgain by rememberSaveable { mutableStateOf(false) }
    var ultrasonicKeepAliveDialogOpen by rememberSaveable { mutableStateOf(false) }

    val coreAnchor = rememberCouiMenuAnchor()

    val selectedMode = AutoMixOptions.autoMixModes.firstOrNull {
        it.value.equals(controller.effectiveAutoMixMode, ignoreCase = true)
    } ?: AutoMixOptions.autoMixModes.first()

    val selectedEngine = AutoMixOptions.engines.firstOrNull {
        it.value.equals(snap.resampleEngine(), ignoreCase = true)
    } ?: AutoMixOptions.engines.first()

    val activeRateOptions = when {
        !controller.effectiveExclusive -> AutoMixOptions.ratesAutoSystem
        controller.effectiveAutoMix -> AutoMixOptions.ratesAutoMix48
        else -> AutoMixOptions.ratesManualOnly
    }
    val effectivePresetRate = if (controller.effectiveExclusive && !controller.effectiveAutoMix && snap.presetRate() == ModuleSettings.RATE_AUTO) {
        ModuleSettings.RATE_96000
    } else {
        snap.presetRate()
    }
    val selectedRate = activeRateOptions.firstOrNull {
        it.value == effectivePresetRate
    } ?: activeRateOptions.first()

    val selectedBits = AutoMixOptions.outputBits.firstOrNull {
        it.value.equals(snap.outputBits(), ignoreCase = true)
    } ?: AutoMixOptions.outputBits.first()

    val selectedVolMode = AutoMixOptions.volModes.firstOrNull {
        it.value.equals(controller.coreVolMode, ignoreCase = true)
    } ?: AutoMixOptions.volModes.first()

    // 板块 1：混音核心
    val coreInteractive = !controller.autoMixLockedByHiRes
    val coreFooter = if (controller.autoMixLockedByHiRes) {
        "无法在高解析度无损音质开启智能混音，已强制回退到交叉淡入淡出；\n请前往 Apple Music 音频质量设置将高解析度无损切换为无损或更低音质"
    } else {
        selectedMode.summary
    }
    Group(
        title = "混音核心",
        footer = coreFooter,
        colors = colors,
    ) {
        Box {
            val coreSource = remember { MutableInteractionSource() }
            Item(
                modifier = Modifier
                    .couiMenuAnchor(coreAnchor)
                    .couiButtonFeedback(dark, coreSource, coreInteractive, list = true, hoverLocked = coreMenuOpen)
                    .clickable(coreSource, indication = null, enabled = coreInteractive, role = Role.Button) {
                        coreAnchor.open { coreMenuOpen = true }
                    },
                enabled = coreInteractive,
                title = {
                    Text(
                        text = "过渡模式",
                        kind = CouiTextKind.ItemTitle,
                        color = if (coreInteractive) colors.title else colors.disabled,
                    )
                },
                summary = {
                    Text(
                        text = if (coreInteractive) {
                            "切换 26 / 27 核心或交叉淡入淡出，\n选择后重启自动记忆"
                        } else {
                            "无法在高解析度无损音质开启智能混音"
                        },
                        kind = CouiTextKind.ItemSummary,
                        color = if (coreInteractive) colors.summary else colors.disabled,
                    )
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = selectedMode.shortLabel,
                            kind = CouiTextKind.ItemSummary,
                            color = if (coreInteractive) colors.summary else colors.disabled,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            CouiIcons.Outlined.Popup,
                            contentDescription = null,
                            tint = if (coreInteractive) colors.summary else colors.disabled,
                        )
                    }
                },
            )
            Menu(
                anchor = coreAnchor,
                expanded = coreMenuOpen && coreInteractive,
                onDismissRequest = { coreMenuOpen = false },
                items = AutoMixOptions.autoMixModes.map {
                    CouiMenuItem(it.value, it.label, selected = it.value == selectedMode.value)
                },
                onItemClick = {
                    coreMenuOpen = false
                    controller.updateAutoMixMode(it.value)
                },
            )
        }
    }

    // 板块 2：音频重采样
    val hqEnabled = controller.effectiveHqResample
    val hqInteractive = !controller.hqLocked
    val engineAnchor = rememberCouiMenuAnchor()
    val rateAnchor = rememberCouiMenuAnchor()
    val bitsAnchor = rememberCouiMenuAnchor()
    val volModeAnchor = rememberCouiMenuAnchor()

    val hqFooter = when {
        controller.effectiveExclusive && controller.effectiveAutoMix ->
            "混音核心支持的无损音质上限仅为 48 kHz，\n独占 + 混音核心时默认使用 48 kHz 即可，无需过高重采样率"
        controller.hqLocked ->
            "交叉淡入淡出开启时，独占模式无法关闭重采样；\n如需完全关闭过渡，请前往 Apple Music 原生设置关闭交叉淡入淡出"
        else ->
            "用高精度重采样替代系统 SRC，\n减少混音与切歌采样率切换失真"
    }
    val rateSummaryText = when {
        controller.effectiveExclusive && controller.effectiveAutoMix ->
            "混音核心无损上限为 48 kHz，默认 48 kHz 即可"
        controller.effectiveExclusive ->
            "独占模式下请手动指定采样率（默认 96 kHz）"
        else ->
            "非独占模式下默认跟随系统采样率，切歌生效"
    }

    Group(
        title = "音频重采样",
        footer = hqFooter,
        colors = colors,
    ) {
        CouiSwitchItem(
            title = "高质量重采样",
            summary = if (controller.hqLocked) "过渡开启且独占运行中，已自动锁定" else "启用独立高精度重采样流水线",
            checked = hqEnabled,
            enabled = hqInteractive,
            dark = dark,
            colors = colors,
            extraTopPadding = true,
            onCheckedChange = { controller.updateHqResample(it) },
        )
        Divider()
        Box {
            val engineSource = remember { MutableInteractionSource() }
            Item(
                modifier = Modifier
                    .couiMenuAnchor(engineAnchor)
                    .couiButtonFeedback(dark, engineSource, hqEnabled, list = true, hoverLocked = engineMenuOpen)
                    .clickable(engineSource, indication = null, enabled = hqEnabled, role = Role.Button) {
                        engineAnchor.open { engineMenuOpen = true }
                    },
                enabled = hqEnabled,
                title = {
                    Text(
                        text = "重采样引擎",
                        kind = CouiTextKind.ItemTitle,
                        color = if (hqEnabled) colors.title else colors.disabled,
                    )
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = selectedEngine.shortLabel,
                            kind = CouiTextKind.ItemSummary,
                            color = if (hqEnabled) colors.summary else colors.disabled,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            CouiIcons.Outlined.Popup,
                            contentDescription = null,
                            tint = if (hqEnabled) colors.summary else colors.disabled,
                        )
                    }
                },
            )
            Menu(
                anchor = engineAnchor,
                expanded = engineMenuOpen && hqEnabled,
                onDismissRequest = { engineMenuOpen = false },
                items = AutoMixOptions.engines.map {
                    CouiMenuItem(it.value, it.label, selected = it.value == selectedEngine.value)
                },
                onItemClick = {
                    engineMenuOpen = false
                    controller.updateResampleEngine(it.value)
                },
            )
        }
        Divider()
        Box {
            val rateSource = remember { MutableInteractionSource() }
            Item(
                modifier = Modifier
                    .couiMenuAnchor(rateAnchor)
                    .couiButtonFeedback(dark, rateSource, hqEnabled, list = true, hoverLocked = rateMenuOpen)
                    .clickable(rateSource, indication = null, enabled = hqEnabled, role = Role.Button) {
                        rateAnchor.open { rateMenuOpen = true }
                    },
                enabled = hqEnabled,
                title = {
                    Text(
                        text = "目标采样率",
                        kind = CouiTextKind.ItemTitle,
                        color = if (hqEnabled) colors.title else colors.disabled,
                    )
                },
                summary = {
                    Text(
                        text = rateSummaryText,
                        kind = CouiTextKind.ItemSummary,
                        color = if (hqEnabled) colors.summary else colors.disabled,
                    )
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = selectedRate.shortLabel,
                            kind = CouiTextKind.ItemSummary,
                            color = if (hqEnabled) colors.summary else colors.disabled,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            CouiIcons.Outlined.Popup,
                            contentDescription = null,
                            tint = if (hqEnabled) colors.summary else colors.disabled,
                        )
                    }
                },
            )
            Menu(
                anchor = rateAnchor,
                expanded = rateMenuOpen && hqEnabled,
                onDismissRequest = { rateMenuOpen = false },
                items = activeRateOptions.map {
                    CouiMenuItem(it.value, it.label, selected = it.value == selectedRate.value)
                },
                onItemClick = {
                    rateMenuOpen = false
                    controller.updatePresetRate(it.value)
                },
            )
        }
        Divider()
        Box {
            val bitsSource = remember { MutableInteractionSource() }
            Item(
                modifier = Modifier
                    .defaultMinSize(minHeight = CouiPageDefaults.rowMinHeight + 2.dp)
                    .couiMenuAnchor(bitsAnchor)
                    .couiButtonFeedback(dark, bitsSource, true, list = true, hoverLocked = bitsMenuOpen)
                    .clickable(bitsSource, indication = null, role = Role.Button) {
                        bitsAnchor.open { bitsMenuOpen = true }
                    },
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
                title = { Text(text = "输出位深", kind = CouiTextKind.ItemTitle, color = colors.title) },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(text = selectedBits.shortLabel, kind = CouiTextKind.ItemSummary, color = colors.summary)
                        Spacer(Modifier.width(4.dp))
                        Icon(CouiIcons.Outlined.Popup, contentDescription = null, tint = colors.summary)
                    }
                },
            )
            Menu(
                anchor = bitsAnchor,
                expanded = bitsMenuOpen,
                onDismissRequest = { bitsMenuOpen = false },
                items = AutoMixOptions.outputBits.map {
                    CouiMenuItem(it.value, it.label, selected = it.value == selectedBits.value)
                },
                onItemClick = {
                    bitsMenuOpen = false
                    controller.updateOutputBits(it.value)
                },
            )
        }
    }

    // 板块 3：独占输出
    val bpTag = if (controller.coreBpDirect) " (BP)" else ""
    val exclusiveFooter = when {
        !controller.coreRunning -> "Apple Music 未运行或模块未注入，\n请先启动 Apple Music 后再调整独占"
        controller.exclusiveLockedByDolby -> "当前已在 Apple Music 中开启杜比全景声（多声道），\n便携小尾巴仅支持双声道，无法同时启用 USB 独占；\n如需独占请先在 Apple Music 设置中关闭杜比全景声"
        controller.detectedDacName == null -> "未检测到外部 USB DAC 设备，\n独占输出当前不可用"
        controller.effectiveExclusive -> {
            val modeDesc = when {
                controller.coreExclusiveMode == "uac2" -> "UAC2 硬件直通独占运行中$bpTag"
                controller.coreExclusiveMode == "uac1" -> "UAC1 硬件直通独占运行中$bpTag"
                controller.coreBitPerfectActive -> "Android BIT_PERFECT 直通运行中$bpTag"
                controller.coreUsbGranted -> "USB 已授权，等待播放建轨"
                else -> "独占已开启"
            }
            "设备：${controller.detectedDacName}\n$modeDesc（重启 Apple Music 后默认关闭）"
        }
        else -> {
            val note = controller.lastExclusiveNote?.takeIf { it.isNotEmpty() }?.let { "\n$it" } ?: ""
            "设备：${controller.detectedDacName}\n开启时将向系统申请 USB 设备访问权限$note"
        }
    }

    val volEnabled = controller.canToggleExclusive
    val ultrasonicEnabled = controller.effectiveExclusive
    val isFixed0dB = ModuleSettings.VOL_MODE_FIXED_0DB.equals(controller.coreVolMode, ignoreCase = true)
    val volHint = when {
        isFixed0dB -> "固定 0 dB 满电平直通（无数字衰减 · Bit-Perfect）"
        controller.effectiveExclusive && controller.coreHwVolActive ->
            String.format(java.util.Locale.US, "DAC 硬件音量生效中（%.1f dB · PCM 无修改直通）", controller.coreHwVolDb)
        controller.coreHwVolUnsupported ->
            "当前 DAC 无硬件音量单元，已自动使用软件音量（100% 时零修改直通）"
        else ->
            "软件音量直调 DAC 前级数据流，100% 时零修改直通（按设备记忆）"
    }

    Group(
        title = "独占输出",
        footer = exclusiveFooter,
        colors = colors,
    ) {
        CouiSwitchItem(
            title = "USB DAC 独占输出",
            summary = if (controller.exclusiveLockedByDolby) {
                "杜比全景声已开启，独占输出已自动锁定"
            } else {
                "绕过系统混音直通外接 DAC，\n支持硬件/软件音量控制与 Bit-Perfect 直通"
            },
            checked = controller.effectiveExclusive,
            enabled = controller.canToggleExclusive,
            dark = dark,
            colors = colors,
            extraTopPadding = true,
            onCheckedChange = { wantEnable ->
                if (wantEnable && controller.shouldPromptBackgroundBattery()) {
                    bgBatteryDontShowAgain = false
                    bgBatteryDialogOpen = true
                } else {
                    controller.updateExclusive(wantEnable)
                }
            },
        )
        Divider()
        Box {
            val volModeSource = remember { MutableInteractionSource() }
            Item(
                modifier = Modifier
                    .couiMenuAnchor(volModeAnchor)
                    .couiButtonFeedback(dark, volModeSource, volEnabled, list = true, hoverLocked = volModeMenuOpen)
                    .clickable(volModeSource, indication = null, enabled = volEnabled, role = Role.Button) {
                        volModeAnchor.open { volModeMenuOpen = true }
                    },
                enabled = volEnabled,
                title = {
                    Text(
                        text = "独占音量控制",
                        kind = CouiTextKind.ItemTitle,
                        color = if (volEnabled) colors.title else colors.disabled,
                    )
                },
                summary = {
                    Text(
                        text = if (controller.coreHwVolUnsupported) "当前 DAC 不支持硬件音量，已自动切至软件音量" else "硬件音量 / 软件音量 / 固定 0 dB（按设备记忆）",
                        kind = CouiTextKind.ItemSummary,
                        color = if (volEnabled) colors.summary else colors.disabled,
                    )
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = selectedVolMode.shortLabel,
                            kind = CouiTextKind.ItemSummary,
                            color = if (volEnabled) colors.summary else colors.disabled,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            CouiIcons.Outlined.Popup,
                            contentDescription = null,
                            tint = if (volEnabled) colors.summary else colors.disabled,
                        )
                    }
                },
            )
            Menu(
                anchor = volModeAnchor,
                expanded = volModeMenuOpen && volEnabled,
                onDismissRequest = { volModeMenuOpen = false },
                items = AutoMixOptions.volModes.map { opt ->
                    val label = if (opt.value == ModuleSettings.VOL_MODE_HARDWARE && controller.coreHwVolUnsupported) {
                        "硬件音量（当前 DAC 不支持）"
                    } else {
                        opt.label
                    }
                    CouiMenuItem(opt.value, label, selected = opt.value == selectedVolMode.value)
                },
                onItemClick = { picked ->
                    volModeMenuOpen = false
                    if (picked.value == ModuleSettings.VOL_MODE_FIXED_0DB && !isFixed0dB) {
                        fixed0dBDialogOpen = true
                    } else {
                        controller.updateExclusiveVolMode(picked.value)
                    }
                },
            )
        }
        Divider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            var sliderDragging by remember { mutableStateOf(false) }
            var sliderValue by remember { mutableStateOf(controller.coreVolPercent.toFloat()) }
            if (!sliderDragging && sliderValue != controller.coreVolPercent.toFloat()) {
                sliderValue = controller.coreVolPercent.toFloat()
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "设备独占音量",
                    kind = CouiTextKind.ItemTitle,
                    color = if (volEnabled && !isFixed0dB) colors.title else colors.disabled,
                )
                Text(
                    text = if (isFixed0dB) "0 dB" else "${if (sliderDragging) sliderValue.roundToInt() else controller.coreVolPercent}%",
                    kind = CouiTextKind.ItemSummary,
                    color = if (isFixed0dB) CouiTheme.colorScheme.accent else colors.title,
                )
            }
            Spacer(Modifier.height(6.dp))
            CouiSlider(
                modifier = Modifier.fillMaxWidth(),
                value = if (isFixed0dB) 100f else if (sliderDragging) sliderValue else controller.coreVolPercent.toFloat(),
                onValueChange = { v ->
                    if (volEnabled && !isFixed0dB) {
                        sliderDragging = true
                        sliderValue = v
                        controller.updateExclusiveVolPercent(v.roundToInt(), false)
                    }
                },
                colors = CouiSliderDefaults.colors(
                    primary = CouiTheme.colorScheme.accent,
                    dark = dark,
                    enabled = volEnabled && !isFixed0dB,
                ),
                dark = dark,
                valueRange = 0f..100f,
                enabled = volEnabled && !isFixed0dB,
                onValueChangeFinished = {
                    if (volEnabled && !isFixed0dB) {
                        sliderDragging = false
                        controller.updateExclusiveVolPercent(sliderValue.roundToInt(), true)
                    }
                },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = volHint,
                kind = CouiTextKind.ItemSummary,
                color = colors.summary,
            )
        }
        Divider()
        CouiSwitchItem(
            title = "后台防冻结兼容模式",
            summary = when {
                ultrasonicEnabled ->
                    "24 kHz 超声波保活，绕过系统后台静音冻结；若出现扬声器异响请关闭"
                snap.exclusiveUltrasonicKeepAlive() ->
                    "已记忆开启，下次开启独占输出时将自动启用"
                else ->
                    "需先开启 USB DAC 独占输出后才可配置"
            },
            checked = controller.effectiveUltrasonicKeepAlive,
            enabled = ultrasonicEnabled,
            dark = dark,
            colors = colors,
            extraTopPadding = false,
            onCheckedChange = { wantEnable ->
                if (!ultrasonicEnabled) return@CouiSwitchItem
                if (wantEnable) {
                    ultrasonicKeepAliveDialogOpen = true
                } else {
                    controller.updateExclusiveUltrasonicKeepAlive(false)
                }
            },
        )
    }

    if (fixed0dBDialogOpen) {
        Dialog(onDismissRequest = { fixed0dBDialogOpen = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CouiShape(24.dp, 3f))
                    .background(colors.card)
                    .padding(20.dp),
            ) {
                M3Text(
                    text = "高音量听力风险警告",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = CouiTheme.colorScheme.accent,
                )
                Spacer(Modifier.height(10.dp))
                M3Text(
                    text = "固定 0 dB（Line Out）模式会将 USB DAC 音量拉满至 0 dB 并关闭所有数字衰减，以 100% 满电平直通输出。\n\n• 切勿在直推入耳式耳机时开启，可能损伤听力或烧毁单元。\n• 仅适用于后端接有独立耳放、功放或有源音箱。",
                    fontSize = 13.5.sp,
                    color = colors.title,
                )
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CouiButton(
                        text = "取消",
                        onClick = { fixed0dBDialogOpen = false },
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Secondary,
                    )
                    CouiButton(
                        text = "启用 0 dB",
                        onClick = {
                            fixed0dBDialogOpen = false
                            controller.updateExclusiveVolMode(ModuleSettings.VOL_MODE_FIXED_0DB)
                        },
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Primary,
                    )
                }
            }
        }
    }

    if (bgBatteryDialogOpen) {
        Dialog(onDismissRequest = { bgBatteryDialogOpen = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CouiShape(24.dp, 3f))
                    .background(colors.card)
                    .padding(20.dp),
            ) {
                M3Text(
                    text = "建议允许完全后台运行",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.title,
                )
                Spacer(Modifier.height(10.dp))
                M3Text(
                    text = "检测到 Apple Music 尚未关闭电池优化。独占播放切至后台后可能被系统冻结导致无声，建议在系统设置中放行后台运行。",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = colors.summary,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { bgBatteryDontShowAgain = !bgBatteryDontShowAgain },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = bgBatteryDontShowAgain,
                        onCheckedChange = { bgBatteryDontShowAgain = it },
                    )
                    M3Text(
                        text = "不再提示",
                        fontSize = 13.5.sp,
                        color = colors.summary,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CouiButton(
                        text = "继续独占",
                        onClick = {
                            if (bgBatteryDontShowAgain) controller.dismissBackgroundBatteryPrompt()
                            bgBatteryDialogOpen = false
                            controller.updateExclusive(true)
                        },
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Secondary,
                    )
                    CouiButton(
                        text = "去设置",
                        onClick = {
                            if (bgBatteryDontShowAgain) controller.dismissBackgroundBatteryPrompt()
                            bgBatteryDialogOpen = false
                            controller.updateExclusive(true)
                            controller.openAppleMusicAppSettings(context)
                        },
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Primary,
                    )
                }
            }
        }
    }

    if (ultrasonicKeepAliveDialogOpen) {
        Dialog(onDismissRequest = { ultrasonicKeepAliveDialogOpen = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CouiShape(24.dp, 3f))
                    .background(colors.card)
                    .padding(20.dp),
            ) {
                M3Text(
                    text = "后台防冻结兼容模式",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.title,
                )
                Spacer(Modifier.height(8.dp))
                M3Text(
                    text = "仅建议在系统已允许 Apple Music 完全后台运行后，仍出现后台冻结无声时开启。",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = colors.summary,
                )
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CouiShape(14.dp, 3f))
                        .background(colors.background)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    M3Text(
                        text = "原理：独占期间向内置扬声器发送人耳不可闻的 24 kHz（-60 dBFS）微幅超声波，绕过系统后台静音冻结。",
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = colors.title,
                    )
                    M3Text(
                        text = "注意：如出现扬声器异响、电流声或发热，请立即关闭。",
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = CouiTheme.colorScheme.accent,
                    )
                }
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CouiButton(
                        text = "取消",
                        onClick = { ultrasonicKeepAliveDialogOpen = false },
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Secondary,
                    )
                    CouiButton(
                        text = "开启",
                        onClick = {
                            ultrasonicKeepAliveDialogOpen = false
                            controller.updateExclusiveUltrasonicKeepAlive(true)
                        },
                        modifier = Modifier.weight(1f),
                        style = CouiButtonStyle.Primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun AutoMixAboutPage(
    controller: AutoMixUiController,
    dark: Boolean,
    onBack: () -> Unit,
) {
    val scroll = rememberScrollState()
    val behavior = CouiTopAppBarDefaults.exitUntilCollapsedScrollBehavior(
        canScroll = { scroll.maxValue > 0 },
    )
    val density = LocalDensity.current
    val colors = CouiPageDefaults.themeColors(dark)
    val accent = CouiTheme.colorScheme.accent

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(behavior.nestedScrollConnection),
        containerColor = colors.background,
        topBar = {
            LargeTopAppBar(
                title = { M3Text("关于", maxLines = 1) },
                navigationIcon = { BackNavButton(onClick = onBack) },
                scrollBehavior = behavior,
                dark = dark,
                colors = CouiTopAppBarDefaults.colors(
                    titleColor = MaterialTheme.colorScheme.onSurface,
                    dark = dark,
                ),
            )
        },
    ) { innerPadding ->
        val contentPadding = remember(behavior.state, innerPadding, density) {
            behavior.state.contentPadding(innerPadding, density)
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding)
                .couiVerticalScroll(scroll)
                .padding(contentPadding)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(16.dp))

            val ctx = LocalContext.current
            var donateDialogOpen by rememberSaveable { mutableStateOf(false) }
            val appIconBitmap = remember(ctx) {
                runCatching {
                    val d = ctx.packageManager.getApplicationIcon(ctx.packageName)
                    val w = d.intrinsicWidth.coerceIn(96, 256)
                    val h = d.intrinsicHeight.coerceIn(96, 256)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    d.setBounds(0, 0, canvas.width, canvas.height)
                    d.draw(canvas)
                    bmp.asImageBitmap()
                }.getOrNull()
            }

            // 页面最上方居中显示 App 图标 + 下方居中显示软件名
            if (appIconBitmap != null) {
                Image(
                    bitmap = appIconBitmap,
                    contentDescription = "And-Mix",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CouiShape(22.dp, 3f)),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CouiShape(22.dp, 3f))
                        .background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Star,
                        contentDescription = "And-Mix",
                        tint = accent,
                        modifier = Modifier.size(38.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            M3Text(
                text = "And-Mix",
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.title,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${controller.moduleVersionName} (Build ${controller.moduleVersionCode})",
                kind = CouiTextKind.ItemSummary,
                color = colors.summary,
            )

            Spacer(Modifier.height(20.dp))

            // 关于信息分组
            Group(title = "模块信息", colors = colors) {
                Item(
                    modifier = Modifier.defaultMinSize(minHeight = CouiPageDefaults.rowMinHeight + 2.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                    title = { Text(text = "版本", kind = CouiTextKind.ItemTitle, color = colors.title) },
                    trailing = { Text(text = controller.moduleVersionName, kind = CouiTextKind.ItemSummary, color = colors.summary) },
                )
                Divider()
                Item(
                    title = { Text(text = "混音核心", kind = CouiTextKind.ItemTitle, color = colors.title) },
                    trailing = { Text(text = "26 (25G83) & 27 (26B131)", kind = CouiTextKind.ItemSummary, color = colors.summary) },
                )
                Divider()
                Item(
                    title = { Text(text = "作者", kind = CouiTextKind.ItemTitle, color = colors.title) },
                    trailing = { Text(text = "YuanXiao & GeminiNeon", kind = CouiTextKind.ItemSummary, color = colors.summary) },
                )
                Divider()
                Item(
                    onClick = {
                        val url = "https://github.com/yuanxiaona09/And-Mix"
                        val opened = runCatching {
                            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(viewIntent)
                            true
                        }.getOrDefault(false)
                        if (!opened) {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("GitHub", url))
                            Toast.makeText(ctx, "已复制开源地址：$url", Toast.LENGTH_SHORT).show()
                        }
                    },
                    title = { Text(text = "开源地址", kind = CouiTextKind.ItemTitle, color = colors.title) },
                    summary = { Text(text = "https://github.com/yuanxiaona09/And-Mix", kind = CouiTextKind.ItemSummary, color = colors.summary) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(text = "GitHub", kind = CouiTextKind.ItemSummary, color = colors.summary)
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = colors.summary,
                            )
                        }
                    },
                )
                Divider()
                Item(
                    onClick = { donateDialogOpen = true },
                    title = { Text(text = "捐赠支持", kind = CouiTextKind.ItemTitle, color = colors.title) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(text = "查看赞赏码", kind = CouiTextKind.ItemSummary, color = colors.summary)
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = colors.summary,
                            )
                        }
                    },
                )
                Divider()
                Item(
                    modifier = Modifier.defaultMinSize(minHeight = CouiPageDefaults.rowMinHeight + 2.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
                    onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("QQ Group", "799348690"))
                        Toast.makeText(ctx, "已复制 QQ 群号：799348690", Toast.LENGTH_SHORT).show()
                    },
                    title = { Text(text = "交流群组", kind = CouiTextKind.ItemTitle, color = colors.title) },
                    trailing = { Text(text = "QQ 群：799348690", kind = CouiTextKind.ItemSummary, color = colors.summary) },
                )
            }

            if (donateDialogOpen) {
                Dialog(onDismissRequest = { donateDialogOpen = false }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CouiShape(24.dp, 3f))
                            .background(colors.card)
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        M3Text(
                            text = "捐赠支持",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.title,
                        )
                        Spacer(Modifier.height(14.dp))
                        Image(
                            painter = painterResource(id = R.drawable.donate_qrcode),
                            contentDescription = "赞赏码",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(280.dp)
                                .clip(CouiShape(16.dp, 3f)),
                        )
                        Spacer(Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CouiButton(
                                text = "关闭",
                                onClick = { donateDialogOpen = false },
                                modifier = Modifier.weight(1f),
                                style = CouiButtonStyle.Secondary,
                            )
                            CouiButton(
                                text = "保存图片",
                                onClick = {
                                    val savedMsg = saveDonateQrToGallery(ctx)
                                    Toast.makeText(ctx, savedMsg, Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f),
                                style = CouiButtonStyle.Primary,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))

            // 单独的「日志导出」按钮
            CouiButton(
                text = if (controller.exportingLog) "正在导出诊断日志..." else "日志导出",
                onClick = { controller.exportLogAsync() },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                enabled = !controller.exportingLog,
                style = CouiButtonStyle.Primary,
            )

            val exportNote = controller.exportStatusMessage
            if (!exportNote.isNullOrEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    text = exportNote,
                    kind = CouiTextKind.ItemSummary,
                    color = colors.summary,
                )
            }
        }
    }

    val backdrop = rememberCouiWindowBackdrop()
    val material = if (CouiDialogDefaults.isMaterialSupported() && backdrop != null) {
        CouiDialogDefaults.material(dark)
    } else {
        null
    }
    LoadingDialog(
        visible = controller.exportingLog,
        message = "正在导出诊断日志...",
        material = material,
        backdrop = backdrop,
    )
}

@Composable
private fun CouiSwitchItem(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    dark: Boolean,
    colors: CouiPageColors,
    extraTopPadding: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val view = LocalView.current
    val source = remember { MutableInteractionSource() }
    val minHeight = if (extraTopPadding) CouiPageDefaults.rowMinHeight + 2.dp else CouiPageDefaults.rowMinHeight
    val pad = if (extraTopPadding) {
        PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)
    } else {
        PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    }
    Item(
        modifier = Modifier
            .defaultMinSize(minHeight = minHeight)
            .couiButtonFeedback(dark, source, enabled, list = true)
            .toggleable(checked, source, null, enabled, Role.Switch) { target ->
                view.performCouiHapticFeedback(CouiHapticFeedback.Switch)
                onCheckedChange(target)
            },
        enabled = enabled,
        contentPadding = pad,
        title = {
            Text(
                text = title,
                kind = CouiTextKind.ItemTitle,
                color = if (enabled) colors.title else colors.disabled,
            )
        },
        summary = {
            Text(
                text = summary,
                kind = CouiTextKind.ItemSummary,
                color = if (enabled) colors.summary else colors.disabled,
            )
        },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = null,
                onDragCheckedChange = onCheckedChange,
                interactionSource = source,
                enabled = enabled,
            )
        },
    )
}

private fun saveDonateQrToGallery(context: Context): String = try {
    val fileName = "And-Mix_Donate_${System.currentTimeMillis()}.png"
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/And-Mix")
    }
    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: return "保存失败：无法创建图片文件"
    context.resources.openRawResource(R.drawable.donate_qrcode).use { input ->
        context.contentResolver.openOutputStream(uri)?.use { out ->
            input.copyTo(out)
            out.flush()
        } ?: return "保存失败：无法打开输出流"
    }
    "已保存到相册 Pictures/And-Mix"
} catch (e: Exception) {
    "保存失败：${e.message ?: e.javaClass.simpleName}"
}
