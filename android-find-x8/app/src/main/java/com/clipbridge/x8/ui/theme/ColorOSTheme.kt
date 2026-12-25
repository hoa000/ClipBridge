package com.clipbridge.x8.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext

/**
 * 可选主题强调色预设（蓝色采用柔和雾海蓝，其余保持清晰鲜明色）。
 */
enum class AppAccentTheme(
    val key: String,
    val label: String,
    val swatch: Color
) {
    DYNAMIC("dynamic", "动态取色", Color(0xFF4F74A6)),
    OCEAN_BLUE("blue", "雾海蓝", Color(0xFF4F74A6)),
    CYAN_TEAL("teal", "青碧蓝", Color(0xFF0891B2)),
    EMERALD("green", "翡翠绿", Color(0xFF059669)),
    SAGE_OLIVE("olive", "森系绿", Color(0xFF4D7C0F)),
    INDIGO_NIGHT("indigo", "靛青蓝", Color(0xFF4338CA)),
    IRIS_PURPLE("purple", "鸢尾紫", Color(0xFF7C3AED)),
    SUNSET_AMBER("amber", "琥珀橙", Color(0xFFD97706)),
    CORAL_ROSE("rose", "珊瑚粉", Color(0xFFE11D48)),
    SLATE_GRAPHITE("slate", "石墨灰", Color(0xFF475569));

    companion object {
        fun fromKey(key: String?): AppAccentTheme =
            entries.firstOrNull { it.key == key } ?: DYNAMIC
    }
}

private fun buildPresetColorScheme(
    base: ColorScheme,
    accent: Color,
    isDark: Boolean
): ColorScheme {
    return if (isDark) {
        val brightAccent = lerp(accent, Color.White, 0.28f)
        val container = lerp(Color(0xFF171A22), accent, 0.30f)
        val onContainer = lerp(accent, Color.White, 0.65f)
        base.copy(
            primary = brightAccent,
            onPrimary = Color(0xFF0A0C10),
            primaryContainer = container,
            onPrimaryContainer = onContainer,
            secondary = brightAccent,
            secondaryContainer = container,
            onSecondaryContainer = onContainer
        )
    } else {
        val container = lerp(Color.White, accent, 0.14f)
        val onContainer = lerp(accent, Color.Black, 0.22f)
        base.copy(
            primary = accent,
            onPrimary = Color.White,
            primaryContainer = container,
            onPrimaryContainer = onContainer,
            secondary = accent,
            secondaryContainer = container,
            onSecondaryContainer = onContainer
        )
    }
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF4F74A6),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE4ECF7),
    onPrimaryContainer = Color(0xFF2F4B73),
    secondary = Color(0xFF4F46E5),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEEF0FF),
    onSecondaryContainer = Color(0xFF3730A3),
    tertiary = Color(0xFFD97706),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF92400E),
    background = Color(0xFFEBEEF5),
    onBackground = Color(0xFF14161A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF14161A),
    surfaceVariant = Color(0xFFECEFF4),
    onSurfaceVariant = Color(0xFF5F6673),
    outline = Color(0xFFC8CDD8),
    outlineVariant = Color(0xFFE3E7EE),
    error = Color(0xFFDC2626),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF991B1B)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AA8CF),
    onPrimary = Color(0xFF142133),
    primaryContainer = Color(0xFF223045),
    onPrimaryContainer = Color(0xFFC4D6ED),
    secondary = Color(0xFF818CF8),
    onSecondary = Color(0xFF1E1B4B),
    secondaryContainer = Color(0xFF232547),
    onSecondaryContainer = Color(0xFFC7D2FE),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF422006),
    tertiaryContainer = Color(0xFF332610),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF0A0C10),
    onBackground = Color(0xFFF1F3F7),
    surface = Color(0xFF171A22),
    onSurface = Color(0xFFF1F3F7),
    surfaceVariant = Color(0xFF212530),
    onSurfaceVariant = Color(0xFF98A0B0),
    outline = Color(0xFF3A3F4D),
    outlineVariant = Color(0xFF262A35),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF3B1518),
    onErrorContainer = Color(0xFFFECACA)
)

/**
 * 对齐 FlClash lib/views/dashboard/style.dart 的 DashboardColors 层级色系统。
 */
@Immutable
data class DashboardColors(
    val page: Color,
    val card: Color,
    val tone: Color,
    val tone2: Color,
    val track: Color,
    val thumb: Color,
    val ok: Color,
    val okFill: Color,
    val onOkFill: Color,
    val warn: Color,
    val warnFill: Color,
    val onWarnFill: Color,
    val errorFill: Color,
    val onErrorFill: Color,
    val cardBorder: Color,
    val isDark: Boolean
)

val LocalDashboardColors = staticCompositionLocalOf {
    buildDashboardColors(LightColors, isDark = false)
}

private fun buildDashboardColors(
    colorScheme: ColorScheme,
    isDark: Boolean
): DashboardColors {
    return if (isDark) {
        val page = Color(0xFF0A0C10)
        val card = Color(0xFF171A22)
        val tone = Color(0xFF212530)
        val tone2 = Color(0xFF2B303E)
        DashboardColors(
            page = page,
            card = card,
            tone = tone,
            tone2 = tone2,
            track = colorScheme.surfaceVariant,
            thumb = colorScheme.outline,
            ok = Color(0xFF4ADE80),
            okFill = Color(0xFF132B1E),
            onOkFill = Color(0xFF4ADE80),
            warn = Color(0xFFFBBF24),
            warnFill = Color(0xFF2E220F),
            onWarnFill = Color(0xFFFBBF24),
            errorFill = colorScheme.errorContainer,
            onErrorFill = colorScheme.onErrorContainer,
            cardBorder = Color.White.copy(alpha = 0.08f),
            isDark = true
        )
    } else {
        val page = Color(0xFFEBEEF5)
        val card = Color(0xFFFFFFFF)
        val tone = colorScheme.primary.copy(alpha = 0.045f).compositeOver(Color(0xFFF2F4F9))
        val tone2 = Color(0xFFE5E9F2)
        DashboardColors(
            page = page,
            card = card,
            tone = tone,
            tone2 = tone2,
            track = Color(0xFFDFE4EE),
            thumb = colorScheme.outline,
            ok = Color(0xFF15803D),
            okFill = Color(0xFFE6F6EC),
            onOkFill = Color(0xFF15803D),
            warn = Color(0xFFB45309),
            warnFill = Color(0xFFFEF3C7),
            onWarnFill = Color(0xFFB45309),
            errorFill = colorScheme.errorContainer,
            onErrorFill = colorScheme.onErrorContainer,
            cardBorder = Color.Black.copy(alpha = 0.06f),
            isDark = false
        )
    }
}

@Composable
fun ColorOSTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    accentTheme: AppAccentTheme = AppAccentTheme.DYNAMIC,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val baseScheme = if (darkTheme) DarkColors else LightColors
    val colorScheme = when {
        accentTheme == AppAccentTheme.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        accentTheme == AppAccentTheme.DYNAMIC -> baseScheme
        else -> buildPresetColorScheme(baseScheme, accentTheme.swatch, darkTheme)
    }
    val dashboardColors = buildDashboardColors(colorScheme, isDark = darkTheme)

    CompositionLocalProvider(LocalDashboardColors provides dashboardColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
