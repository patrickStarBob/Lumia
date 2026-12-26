package bob.lumia.play.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import bob.lumia.play.MpvHookShader
import bob.lumia.play.Settings
import bob.lumia.play.ShaderChainEffect

/** The Lumia shader modes from v0.9 (same files, same Auto-by-source-fps rule), now a feature of the player. */
@UnstableApi
object LumiaModes {
    const val MHQ = "Anime4K_Restore_Mali_HQ.glsl"
    const val MUP = "Anime4K_Upscale_Mali_x2.glsl"
    const val LITE3 = "Anime4K_Restore_Lite_3x3.glsl"
    const val M60V2 = "Anime4K_Restore_Mali_60_v2.glsl"
    const val LITE = "Anime4K_Restore_Lite.glsl"
    const val ULTRA = "Anime4K_Restore_UltraLite.glsl"

    class Mode(val name: String, val light: Boolean, vararg f: String) { val files: List<String> = f.toList() }

    const val MODE_AUTO = 0
    const val MODE_OFF = 1
    val list: List<Mode> = listOf(
        Mode("Auto by source fps (full quality)", false),
        Mode("Off (original)", true),
        Mode("Mali 60 v2 (Restore, 60 fps)", true, M60V2),
        Mode("Restore Lite 3x3 (60 fps)", true, LITE3),
        Mode("Mali HQ (Restore, up to 30 fps)", false, MHQ),
        Mode("Mali Upscale x2 (for 480p)", false, MUP),
        Mode("Mali HQ + Upscale", false, MHQ, MUP),
        Mode("Mali 60 v2 + Upscale", false, M60V2, MUP),
        Mode("Restore Lite 3x3 + Mali Upscale", false, LITE3, MUP),
        Mode("Restore Lite (Lumia Lite, 2 passes)", true, LITE),
        Mode("Restore Ultra Lite (1 pass)", true, ULTRA),
        Mode("Restore Lite + Upscale S", false, LITE, "Anime4K_Upscale_CNN_x2_S.glsl"),
        Mode("Restore Lite + Sharpen", true, LITE, "Sharpen_CAS.glsl"),
        Mode("Anime4K Restore S", false, "Anime4K_Restore_CNN_S.glsl"),
        Mode("Anime4K Upscale x2 S", false, "Anime4K_Upscale_CNN_x2_S.glsl"),
        Mode("Anime4K Restore S + Upscale S (fast)", false, "Anime4K_Restore_CNN_S.glsl", "Anime4K_Upscale_CNN_x2_S.glsl"),
        Mode("Anime4K Restore M + Upscale M (HQ)", false, "Anime4K_Restore_CNN_M.glsl", "Anime4K_Upscale_CNN_x2_M.glsl"),
        Mode("Sharpen (CAS)", true, "Sharpen_CAS.glsl"),
        Mode("Upscale S + Sharpen", false, "Anime4K_Upscale_CNN_x2_S.glsl", "Sharpen_CAS.glsl"),
    )

    val PROC_NAMES = listOf("AI at display size (default)", "AI at native res (full quality)", "AI at 720p", "AI at 540p (fast)", "AI at 432p (weakest GPUs)")
    val PROC_CAPS = intArrayOf(ShaderChainEffect.PROC_OUTPUT, 0, 720, 540, 432)
    val FETCH_LABELS = listOf("texture()", "textureOffset", "texelFetch")

    /**
     * Auto: Mali 60 v2 while the source fps is unknown or >= 32 fps; Mali HQ when the source is <= 31 fps (decided once
     * per item by [AutoChainLatch]); + Mali Upscale x2 when the source is smaller than the display.
     * [fps] / [src] come from the source only (see SourceFps.kt), never from output timing.
     */
    fun autoFiles(hq: Boolean, fps: Float, src: String?, srcShort: Int, boxShort: Int): Pair<List<String>, String> {
        val f = mutableListOf(if (hq) MHQ else M60V2)
        if (srcShort in 1 until boxShort) f += MUP
        val label = "Auto: " + (if (hq) "Mali HQ" else "Mali 60 v2") + (if (f.size > 1) " + Upscale" else "") +
            if (fps > 0) " (" + SourceFpsResolver.fmt(fps) + " fps src, " + src + ")" else " (src fps unknown yet)"
        return f to label
    }

    fun socName(): String {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val m = android.os.Build.SOC_MODEL; val v = android.os.Build.SOC_MANUFACTURER
            if (!m.isNullOrEmpty() && m != android.os.Build.UNKNOWN) return (if (v != null && v != android.os.Build.UNKNOWN) "$v " else "") + m
        }
        return android.os.Build.HARDWARE
    }

    fun displayBox(ctx: Context): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val real = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(real)
        val w = if (real.widthPixels > 0) real.widthPixels else dm.widthPixels
        val h = if (real.heightPixels > 0) real.heightPixels else dm.heightPixels
        return maxOf(w, h) to minOf(w, h)
    }

    fun makeEffect(files: List<String>, cap: Int, outLong: Int, outShort: Int, l: ShaderChainEffect.StatsListener) =
        ShaderChainEffect(files, outLong, outShort, cap, true, Settings.fetchMode.value, Settings.invalidate.value, Settings.nearest.value, l)

    fun fetchLabel(m: Int) = when (m) { MpvHookShader.FETCH_LEGACY -> "texture()"; MpvHookShader.FETCH_OFFSET -> "textureOffset"; else -> "texelFetch" }
}
