package bob.lumia.play.audio

import java.nio.FloatBuffer

/** JNI bridge to liblumiadsp.so (native/zig/stablevol.zig). Falls back to Kotlin when the library can't load. */
object ZigDsp {
    val available: Boolean = runCatching { System.loadLibrary("lumiadsp"); nVersion() >= 1 }.getOrDefault(false)

    @JvmStatic external fun nProcess(state: FloatBuffer, data: FloatBuffer, frames: Int, channels: Int)
    @JvmStatic external fun nVersion(): Int
}
