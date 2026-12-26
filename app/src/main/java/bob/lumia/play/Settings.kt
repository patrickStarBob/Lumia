package bob.lumia.play

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** All user settings, backed by SharedPreferences and exposed as StateFlows for Compose. */
/** Skip OP length rules (1.0-alpha5). */
object SkipOp {
    const val MIN = 30
    const val MAX = 150
    const val DEFAULT = 85
    const val STEP = 5
    fun clamp(v: Int): Int = v.coerceIn(MIN, MAX)
    /** Slider position (float) to a stored value: nearest [STEP], inside the range. */
    fun fromSlider(f: Float): Int = if (f.isFinite()) clamp(Math.round(f / STEP) * STEP) else DEFAULT
}

object Settings {
    private lateinit var sp: SharedPreferences

    /**
     * One stored setting. [validate] clamps/repairs every value on the way in (load, set, setDefault), so a
     * corrupt or out-of-range stored value (older build, hand-edited prefs, type mismatch) can never reach
     * an index-into-list or a NaN slider downstream. Non-finite floats always fall back to the default.
     */
    class Pref<T>(val key: String, val def: T, private val validate: (T) -> T = { it }) {
        internal val flow = MutableStateFlow(def)
        val state: StateFlow<T> get() = flow
        val value: T get() = flow.value

        private fun checked(v: T): T {
            val base = if (v is Float && !v.isFinite()) def else v
            return runCatching { validate(base) }.getOrDefault(def)
        }

        @Suppress("UNCHECKED_CAST")
        internal fun load(sp: SharedPreferences) {
            // a stored value of the wrong type throws ClassCastException: drop the key and use the default
            val raw = runCatching {
                when (def) {
                    is Boolean -> sp.getBoolean(key, def) as T
                    is Int -> sp.getInt(key, def) as T
                    is Float -> sp.getFloat(key, def) as T
                    is String -> (sp.getString(key, def) ?: def) as T
                    else -> def
                }
            }.getOrElse {
                runCatching { sp.edit().remove(key).apply() }
                def
            }
            flow.value = checked(raw)
        }
        /** True once the user (or an earlier build) stored a value for this key. */
        fun isUserSet(): Boolean = spReady() && runCatching { sp.contains(key) }.getOrDefault(false)
        /** Changes the value for this session only (a device-dependent default), without storing it. */
        fun setDefault(v: T) { if (!isUserSet()) flow.value = checked(v) }
        fun set(v: T) {
            val clean = checked(v)
            flow.value = clean
            if (!spReady()) return
            runCatching {
                val e = sp.edit()
                when (clean) {
                    is Boolean -> e.putBoolean(key, clean)
                    is Int -> e.putInt(key, clean)
                    is Float -> e.putFloat(key, clean)
                    is String -> e.putString(key, clean)
                }
                e.apply()
            }
        }
    }

    private fun spReady() = ::sp.isInitialized
    private val all = mutableListOf<Pref<*>>()
    private fun <T> p(key: String, def: T, validate: (T) -> T = { it }) = Pref(key, def, validate).also { all += it }
    private fun intIn(range: IntRange): (Int) -> Int = { it.coerceIn(range) }
    private fun floatIn(range: ClosedFloatingPointRange<Float>): (Float) -> Float = { it.coerceIn(range) }
    private fun strMax(max: Int): (String) -> String = { it.take(max) }

    // Appearance
    val theme = p("theme", 0, intIn(0..2))                 // 0 system, 1 light, 2 dark
    val dynamicColor = p("dynamicColor", true)
    /** 1.0-alpha5 theme gallery: "dynamic", "system" or a ThemeGallery id; "" = not chosen yet (follows dynamicColor). */
    val themeId = p("themeId", "", strMax(64))
    // Player
    val ambient = p("ambient", true)
    val stableVolume = p("stableVolume", true)
    val backgroundAudio = p("backgroundAudio", true)
    val autoPip = p("autoPip", true)
    val resume = p("resume", true)
    val doubleTapSeconds = p("doubleTapSeconds", 10, intIn(1..120))
    val gestureSeek = p("gSeek", true)
    val gestureBrightness = p("gBright", true)
    val gestureVolume = p("gVolume", true)
    val gestureDoubleTap = p("gDouble", true)
    val gestureLongPress = p("gLong", true)
    val gesturePinch = p("gPinch", true)
    val seekPreview = p("seekPreview", true)
    val showStats = p("showStats", false)
    /** 0 = hardware first, software fallback; 1 = hardware only; 2 = software preferred. */
    val decoderMode = p("decoderMode", 0, intIn(0..2))
    // Lumia
    val lumiaEngine = p("lumiaEngine", true)      // install the shader effect at all (off = plain MediaCodec output)
    val lumiaMode = p("lumiaMode", 0, intIn(0..18))             // index into LumiaModes.list; 0 = Auto by source fps
    val lumiaProc = p("lumiaProc", 0, intIn(0..4))             // AI size, index into LumiaModes.PROC_*
    val fetchMode = p("fetchMode", MpvHookShader.FETCH_OFFSET, intIn(0..2))
    /** "Per-pass fixes": FBO invalidate + VBO/VAO quad + fixed-function state off. New key in 1.0-alpha4 so the old
     *  stored "invalidate" value does not carry over: off by default on Mali (no gain measured on John's G57, v0.9 Tune),
     *  turned on for this session on other GPUs until the user sets it (PlayerHolder.onConfigured). */
    val invalidate = p("passFixes", false)
    val nearest = p("nearest", true)
    // Subtitles
    val subSize = p("subSize", 1.0f, floatIn(0.5f..2.5f))          // x default size
    val subColor = p("subColor", 0xFFFFFFFF.toInt())
    val subEdge = p("subEdge", 1, intIn(0..2))             // 0 none, 1 outline, 2 drop shadow
    val subBgOpacity = p("subBg", 0f, floatIn(0f..1f))         // 0..1 black box behind text
    val subBottom = p("subBottom", 0.08f, floatIn(0f..0.3f))     // bottom margin, fraction of view height
    val subOverrideAss = p("subOverrideAss", false)
    val subAutoLoad = p("subAutoLoad", true)
    val subDefaultOn = p("subDefaultOn", true)
    val subCharset = p("subCharset", "auto", strMax(32))
    /** 0 = libass (full ASS/SSA, default), 1 = basic (Media3's SSA decoder). */
    val assRenderer = p("assRenderer", 0, intIn(0..1))
    // 1.0-alpha3
    /** Preferred track languages, ISO 639 ("ja", "en"); "" = the device language. */
    val prefAudioLang = p("prefAudioLang", "", strMax(16))
    val prefSubLang = p("prefSubLang", "", strMax(16))
    val audioAutoLoad = p("audioAutoLoad", true)        // movie.m4a / movie.ja.mka next to the video
    val autoplayNext = p("autoplayNext", false)         // next video in the folder at the end ("Up next")
    val skipButton = p("skipButton", true)
    /** "Skip OP" jump (1.0-alpha5: slider 30..150 s in Settings, see SkipOp). */
    val skipSeconds = p("skipSeconds", SkipOp.DEFAULT) { SkipOp.clamp(it) }
    val frameStep = p("frameStep", true)
    // 1.0-alpha5
    /** Default subtitle font: see SubFont (0 system default, 1 sans, 2 serif, 3 monospace, 4 picked file). */
    val subFont = p("subFont", 0, intIn(0..4))
    /** Picked font file, copied into app storage, and its family name (read from the font's name table). */
    val subFontFile = p("subFontFile", "", strMax(1024))
    val subFontFamily = p("subFontFamily", "", strMax(128))
    // Embed mode: nocturne's Direct Embed Bridge (resolve/sniff -> native player), swapped in alpha6
    val embedClearOnExit = p("embedClearOnExit", true)
    val embedReduceFp = p("embedReduceFp", true)
    val embedBlockWebRtc = p("embedBlockWebRtc", true)
    // Privacy shields (nocturne): fingerprint masking for native stream requests
    val embedMasking = p("embedMasking", true)
    val embedProfile = p("embedProfile", "firefox_desktop", strMax(64))   // FingerprintProfile id
    val embedBlockTrackers = p("embedBlockTrackers", true)
    val embedAutoHandoff = p("embedAutoHandoff", true)

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("lumia10", Context.MODE_PRIVATE)
        all.forEach { it.load(sp) }
    }
}
