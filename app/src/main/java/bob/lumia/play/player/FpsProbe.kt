package bob.lumia.play.player

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import java.util.Locale

/** Android side of the source fps detection: container probes and manifest attributes (see SourceFps.kt). */
@UnstableApi
object FpsProbe {
    /** Container frame rates: MediaExtractor KEY_FRAME_RATE (nominal) and, for local files, MediaMetadataRetriever frame
     *  count / duration. Both are reported (each under its own tier) so the stats show which one is wrong; PTS checks
     *  them (SourceFps.kt). CAPTURE_FRAMERATE is no longer read (alpha4): it is a recording value, not the stream rate. */
    fun container(ctx: Context, uri: Uri): List<Pair<FpsSource, Float>> {
        val path = uri.toString().lowercase(Locale.US).substringBefore('?')
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return emptyList()   // manifests: the manifest tier covers them
        // Local files only. A network probe here would be an unshielded request: MediaExtractor
        // sends the platform (Dalvik) User-Agent, follows redirects wherever they lead (private
        // hosts included), and knows nothing of embed masking or the header vault. Network
        // streams get their fps from the manifest / PTS tiers instead.
        if (uri.scheme != "content" && uri.scheme != "file") return emptyList()
        val out = ArrayList<Pair<FpsSource, Float>>()
        extractorRate(ctx, uri)?.let { out += FpsSource.CONTAINER to it }
        retrieverRate(ctx, uri)?.let { out += FpsSource.FRAMECOUNT to it }
        return out
    }

    private fun extractorRate(ctx: Context, uri: Uri): Float? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true || !f.containsKey(MediaFormat.KEY_FRAME_RATE)) continue
                val v = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrElse { runCatching { f.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull() }
                SourceFpsResolver.sanitize(v)?.let { return SourceFpsResolver.snap(it) }
            }
        } catch (_: Throwable) {
        } finally { runCatching { ex.release() } }
        return null
    }

    private fun retrieverRate(ctx: Context, uri: Uri): Float? {
        if (Build.VERSION.SDK_INT < 28) return null
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            return SourceFpsResolver.fromFrameCount(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT),
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
        } catch (_: Throwable) {
            return null
        } finally { runCatching { r.release() } }
    }

    /** HLS FRAME-RATE / DASH @frameRate of the variant that matches the playing video (else the highest one). */
    fun manifest(m: Any, playing: Format?): Float? {
        val formats = ArrayList<Format>()
        try {
            if (m is androidx.media3.exoplayer.hls.HlsManifest) {
                m.multivariantPlaylist.variants.forEach { formats += it.format }
            }
        } catch (_: Throwable) {}
        try {
            if (m is androidx.media3.exoplayer.dash.manifest.DashManifest && m.periodCount > 0) {
                for (a in m.getPeriod(0).adaptationSets) if (a.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) a.representations.forEach { formats += it.format }
            }
        } catch (_: Throwable) {}
        val rated = formats.filter { SourceFpsResolver.sanitize(it.frameRate) != null }
        if (rated.isEmpty()) return null
        val match = playing?.let { p -> rated.firstOrNull { it.height == p.height && it.width == p.width } ?: rated.firstOrNull { it.height == p.height } }
        return SourceFpsResolver.snap((match ?: rated.maxBy { it.frameRate }).frameRate)
    }
}
