package bob.lumia.play.ui

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import bob.lumia.play.Settings

private val Brand = Color(0xFF7C5CFF)
private val DarkFallback = darkColorScheme(primary = Color(0xFFB9A6FF), secondary = Color(0xFF8FD3FF), tertiary = Color(0xFFFFB4D0))
private val LightFallback = lightColorScheme(primary = Brand, secondary = Color(0xFF00639B), tertiary = Color(0xFF9C2F63))

/** Full Material 3 colour scheme from a gallery theme (1.0-alpha5). */
fun GalleryTheme.colorScheme(forceDark: Boolean = false): ColorScheme {
    val p = ThemePalette.build(this, forceDark)
    fun c(v: Int) = Color(v)
    return if (p.dark) darkColorScheme(
        primary = c(p.primary), onPrimary = c(p.onPrimary), primaryContainer = c(p.primaryContainer), onPrimaryContainer = c(p.onPrimaryContainer),
        inversePrimary = c(p.inversePrimary), secondary = c(p.secondary), onSecondary = c(p.onSecondary),
        secondaryContainer = c(p.secondaryContainer), onSecondaryContainer = c(p.onSecondaryContainer),
        tertiary = c(p.tertiary), onTertiary = c(p.onTertiary), tertiaryContainer = c(p.tertiaryContainer), onTertiaryContainer = c(p.onTertiaryContainer),
        background = c(p.background), onBackground = c(p.onBackground), surface = c(p.surface), onSurface = c(p.onSurface),
        surfaceVariant = c(p.surfaceVariant), onSurfaceVariant = c(p.onSurfaceVariant), surfaceTint = c(p.surfaceTint),
        inverseSurface = c(p.inverseSurface), inverseOnSurface = c(p.inverseOnSurface),
        error = c(p.error), onError = c(p.onError), errorContainer = c(p.errorContainer), onErrorContainer = c(p.onErrorContainer),
        outline = c(p.outline), outlineVariant = c(p.outlineVariant), scrim = c(p.scrim),
        surfaceBright = c(p.surfaceBright), surfaceDim = c(p.surfaceDim),
        surfaceContainerLowest = c(p.surfaceContainerLowest), surfaceContainerLow = c(p.surfaceContainerLow), surfaceContainer = c(p.surfaceContainer),
        surfaceContainerHigh = c(p.surfaceContainerHigh), surfaceContainerHighest = c(p.surfaceContainerHighest),
    ) else lightColorScheme(
        primary = c(p.primary), onPrimary = c(p.onPrimary), primaryContainer = c(p.primaryContainer), onPrimaryContainer = c(p.onPrimaryContainer),
        inversePrimary = c(p.inversePrimary), secondary = c(p.secondary), onSecondary = c(p.onSecondary),
        secondaryContainer = c(p.secondaryContainer), onSecondaryContainer = c(p.onSecondaryContainer),
        tertiary = c(p.tertiary), onTertiary = c(p.onTertiary), tertiaryContainer = c(p.tertiaryContainer), onTertiaryContainer = c(p.onTertiaryContainer),
        background = c(p.background), onBackground = c(p.onBackground), surface = c(p.surface), onSurface = c(p.onSurface),
        surfaceVariant = c(p.surfaceVariant), onSurfaceVariant = c(p.onSurfaceVariant), surfaceTint = c(p.surfaceTint),
        inverseSurface = c(p.inverseSurface), inverseOnSurface = c(p.inverseOnSurface),
        error = c(p.error), onError = c(p.onError), errorContainer = c(p.errorContainer), onErrorContainer = c(p.onErrorContainer),
        outline = c(p.outline), outlineVariant = c(p.outlineVariant), scrim = c(p.scrim),
        surfaceBright = c(p.surfaceBright), surfaceDim = c(p.surfaceDim),
        surfaceContainerLowest = c(p.surfaceContainerLowest), surfaceContainerLow = c(p.surfaceContainerLow), surfaceContainer = c(p.surfaceContainer),
        surfaceContainerHigh = c(p.surfaceContainerHigh), surfaceContainerHighest = c(p.surfaceContainerHighest),
    )
}

/**
 * App-wide theme. 1.0-alpha5: the gallery choice (Settings.themeId) decides the colours; "Material You" and
 * "System default" follow the Mode setting (system / light / dark), gallery themes carry their own light or dark.
 * [forceDark] (player, embed screen) keeps the theme's accents on a dark surface.
 */
@Composable
fun LumiaTheme(forceDark: Boolean = false, content: @Composable () -> Unit) {
    val mode by Settings.theme.state.collectAsState()
    val dynamicPref by Settings.dynamicColor.state.collectAsState()
    val stored by Settings.themeId.state.collectAsState()
    val ctx = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val id = ThemeGallery.resolve(stored, dynamicPref, Build.VERSION.SDK_INT)
    val modeDark = forceDark || when (mode) { 1 -> false; 2 -> true; else -> systemDark }
    val gallery = ThemeGallery.byId(id)
    val scheme = remember(id, modeDark, forceDark) {
        when {
            gallery != null -> gallery.colorScheme(forceDark)
            id == ThemeGallery.DYNAMIC && Build.VERSION.SDK_INT >= 31 -> if (modeDark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            modeDark -> DarkFallback
            else -> LightFallback
        }
    }
    val dark = gallery?.let { it.dark || forceDark } ?: modeDark
    // status / navigation bar icons follow the theme, not the system mode (Paper Editorial on a dark phone)
    val view = LocalView.current
    if (!forceDark && !view.isInEditMode) SideEffect {
        (view.context as? Activity)?.window?.let { w ->
            WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark }
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
