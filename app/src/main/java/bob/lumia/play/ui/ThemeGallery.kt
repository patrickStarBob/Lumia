package bob.lumia.play.ui

/**
 * 1.0-alpha5 theme gallery. Each theme is three colours (primary accent, secondary accent, background/surface)
 * plus a tag; [ThemePalette.build] turns them into every Material 3 colour role. Our own palette and code
 * (the names came from a screenshot John liked; nothing else was taken from that app).
 *
 * Pure Kotlin (ARGB ints, no Android or Compose types) so the colour maths is unit-tested on the JVM.
 */
data class GalleryTheme(
    val id: String,
    val name: String,
    val tag: String,
    val primary: Int,
    val secondary: Int,
    val background: Int,
    val dark: Boolean,
)

object ThemeGallery {
    /** Material You (wallpaper colours, Android 12+); light/dark from the Mode setting. */
    const val DYNAMIC = "dynamic"
    /** Lumia's own violet default; light/dark from the Mode setting. */
    const val SYSTEM = "system"

    val themes: List<GalleryTheme> = listOf(
        GalleryTheme("obsidian_amber", "Obsidian Amber", "Cinema", 0xFFFFB300.toInt(), 0xFFFF7043.toInt(), 0xFF0E0D0B.toInt(), true),
        GalleryTheme("minimal_slate", "Minimal Slate", "Minimal", 0xFFA9B6C4.toInt(), 0xFF7D8B9C.toInt(), 0xFF15181C.toInt(), true),
        GalleryTheme("paper_editorial", "Paper Editorial", "Light", 0xFF9E2A2B.toInt(), 0xFF3D405B.toInt(), 0xFFF6F1E7.toInt(), false),
        GalleryTheme("cyber_matrix", "Cyber Matrix", "Futuristic", 0xFF39FF88.toInt(), 0xFF00B3FF.toInt(), 0xFF050A07.toInt(), true),
        GalleryTheme("sakura_night", "Sakura Night", "Anime", 0xFFFF8FB8.toInt(), 0xFFB39DFF.toInt(), 0xFF17101A.toInt(), true),
        GalleryTheme("midnight_cyan", "Midnight Cyan", "Futuristic", 0xFF22D3EE.toInt(), 0xFF5B8DEF.toInt(), 0xFF0A1020.toInt(), true),
        GalleryTheme("emerald_studio", "Emerald Studio", "Studio", 0xFF34D399.toInt(), 0xFFF2C14E.toInt(), 0xFF0F1714.toInt(), true),
        GalleryTheme("solar_sunset", "Solar Sunset", "Anime", 0xFFFF8A3D.toInt(), 0xFFFF4D6D.toInt(), 0xFF1A0F12.toInt(), true),
        GalleryTheme("synth_violet", "Synth Violet", "Futuristic", 0xFFB388FF.toInt(), 0xFFFF4FD8.toInt(), 0xFF120D1F.toInt(), true),
        GalleryTheme("nordic_ice", "Nordic Ice", "Light", 0xFF2F6F9F.toInt(), 0xFF5E9AC0.toInt(), 0xFFEEF3F7.toInt(), false),
    )

    fun byId(id: String): GalleryTheme? = themes.firstOrNull { it.id == id }

    /**
     * The theme in effect. [stored] is the saved "themeId" ("" = never chosen: an alpha4 install). Before alpha5 the
     * choice was the "Dynamic colour" switch, so an unset id follows it. Dynamic needs Android 12 (SDK 31).
     */
    fun resolve(stored: String, legacyDynamic: Boolean, sdk: Int): String {
        val id = stored.ifEmpty { if (legacyDynamic) DYNAMIC else SYSTEM }
        return when {
            id == DYNAMIC && sdk < 31 -> SYSTEM
            id == DYNAMIC || id == SYSTEM -> id
            byId(id) != null -> id
            else -> SYSTEM
        }
    }
}

/** Every Material 3 colour role as ARGB, generated from a gallery theme's three colours. */
data class Palette(
    val dark: Boolean,
    val primary: Int, val onPrimary: Int, val primaryContainer: Int, val onPrimaryContainer: Int, val inversePrimary: Int,
    val secondary: Int, val onSecondary: Int, val secondaryContainer: Int, val onSecondaryContainer: Int,
    val tertiary: Int, val onTertiary: Int, val tertiaryContainer: Int, val onTertiaryContainer: Int,
    val background: Int, val onBackground: Int, val surface: Int, val onSurface: Int,
    val surfaceVariant: Int, val onSurfaceVariant: Int, val surfaceTint: Int,
    val inverseSurface: Int, val inverseOnSurface: Int,
    val error: Int, val onError: Int, val errorContainer: Int, val onErrorContainer: Int,
    val outline: Int, val outlineVariant: Int, val scrim: Int,
    val surfaceBright: Int, val surfaceDim: Int,
    val surfaceContainerLowest: Int, val surfaceContainerLow: Int, val surfaceContainer: Int,
    val surfaceContainerHigh: Int, val surfaceContainerHighest: Int,
)

object ThemePalette {
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF000000.toInt()

    fun r(c: Int) = (c shr 16) and 255
    fun g(c: Int) = (c shr 8) and 255
    fun b(c: Int) = c and 255
    fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    /** Linear mix: t = 0 gives [a], 1 gives [b]. */
    fun mix(a: Int, b: Int, t: Float): Int = rgb(
        Math.round(r(a) + (r(b) - r(a)) * t), Math.round(g(a) + (g(b) - g(a)) * t), Math.round(b(a) + (b(b) - b(a)) * t))

    private fun lin(c: Int): Double { val s = c / 255.0; return if (s <= 0.04045) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4) }
    /** WCAG relative luminance. */
    fun luminance(c: Int): Double = 0.2126 * lin(r(c)) + 0.7152 * lin(g(c)) + 0.0722 * lin(b(c))
    /** WCAG contrast ratio, 1..21. */
    fun contrast(a: Int, b: Int): Double { val la = luminance(a); val lb = luminance(b); return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05) }
    /** Black or white, whichever reads better on [bg] (always >= 4.5:1). */
    fun onColor(bg: Int): Int = if (contrast(WHITE, bg) >= contrast(BLACK, bg)) WHITE else BLACK

    /** Moves [fg] toward white (dark bg) or black (light bg) until it reaches [min] contrast with [bg]. */
    fun ensureContrast(fg: Int, bg: Int, min: Double): Int {
        if (contrast(fg, bg) >= min) return fg
        val target = if (luminance(bg) < 0.18) WHITE else BLACK
        var t = 0.05f
        while (t <= 1f) { val c = mix(fg, target, t); if (contrast(c, bg) >= min) return c; t += 0.05f }
        return target
    }

    /** Dark surface used when a light theme must draw on a dark screen (the player and the embed screen). */
    fun darkSurfaceFor(t: GalleryTheme): Int = mix(0xFF101114.toInt(), t.primary, 0.06f)

    fun build(t: GalleryTheme, forceDark: Boolean = false): Palette {
        val dark = t.dark || forceDark
        val bg = if (dark && !t.dark) darkSurfaceFor(t) else t.background
        val onBg = if (dark) mix(WHITE, t.primary, 0.06f) else mix(0xFF16130F.toInt(), t.secondary, 0.10f)
        val ink = if (dark) WHITE else BLACK
        val primary = ensureContrast(t.primary, bg, 3.0)
        val secondary = ensureContrast(t.secondary, bg, 3.0)
        val tertiary = ensureContrast(mix(t.primary, t.secondary, 0.5f), bg, 3.0)
        fun container(c: Int) = if (dark) mix(bg, c, 0.30f) else mix(bg, c, 0.18f)
        fun onContainer(c: Int, cont: Int) = ensureContrast(if (dark) mix(c, WHITE, 0.55f) else mix(c, BLACK, 0.45f), cont, 4.5)
        val pc = container(primary); val sc = container(secondary); val tc = container(tertiary)
        // tonal surface steps toward the ink colour, tinted slightly by the primary accent
        fun step(k: Float) = mix(mix(bg, ink, k), primary, if (dark) 0.025f else 0.02f)
        val sv = mix(bg, primary, if (dark) 0.14f else 0.10f).let { mix(it, ink, if (dark) 0.06f else 0.03f) }
        val onSv = ensureContrast(mix(onBg, bg, 0.28f), sv, 4.5)
        val outline = ensureContrast(mix(onBg, bg, 0.45f), bg, 3.0)
        val error = if (dark) 0xFFFFB4AB.toInt() else 0xFFBA1A1A.toInt()
        val errC = if (dark) 0xFF93000A.toInt() else 0xFFFFDAD6.toInt()
        val inv = if (dark) mix(WHITE, bg, 0.10f) else mix(0xFF1B1B1F.toInt(), bg, 0.08f)
        return Palette(
            dark = dark,
            primary = primary, onPrimary = onColor(primary), primaryContainer = pc, onPrimaryContainer = onContainer(primary, pc),
            inversePrimary = ensureContrast(t.primary, inv, 3.0),
            secondary = secondary, onSecondary = onColor(secondary), secondaryContainer = sc, onSecondaryContainer = onContainer(secondary, sc),
            tertiary = tertiary, onTertiary = onColor(tertiary), tertiaryContainer = tc, onTertiaryContainer = onContainer(tertiary, tc),
            background = bg, onBackground = onBg, surface = bg, onSurface = onBg,
            surfaceVariant = sv, onSurfaceVariant = onSv, surfaceTint = primary,
            inverseSurface = inv, inverseOnSurface = onColor(inv),
            error = error, onError = if (dark) 0xFF690005.toInt() else WHITE, errorContainer = errC,
            onErrorContainer = if (dark) 0xFFFFDAD6.toInt() else 0xFF410002.toInt(),
            outline = outline, outlineVariant = mix(bg, outline, 0.45f), scrim = BLACK,
            surfaceBright = step(if (dark) 0.14f else 0.0f), surfaceDim = step(if (dark) 0.0f else 0.08f),
            surfaceContainerLowest = if (dark) mix(bg, BLACK, 0.35f) else mix(bg, WHITE, 0.6f),
            surfaceContainerLow = step(if (dark) 0.035f else 0.02f),
            surfaceContainer = step(if (dark) 0.06f else 0.04f),
            surfaceContainerHigh = step(if (dark) 0.09f else 0.06f),
            surfaceContainerHighest = step(if (dark) 0.12f else 0.085f),
        )
    }
}
