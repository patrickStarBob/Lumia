package bob.lumia.play.player

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import bob.lumia.play.library.MediaRepo
import bob.lumia.play.subs.SubtitleLoader
import java.io.File

/** Next / previous video in the same folder (1.0-alpha3), in natural name order ("Ep 2" before "Ep 10"). */
object FolderQueue {
    data class Entry(val uri: Uri, val name: String)

    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "m2ts", "mts", "flv", "wmv", "3gp", "mpg", "mpeg", "ogv")

    /** Videos in the folder of [uri] (IO: call off the main thread). Empty for streams and unknown folders. */
    fun build(ctx: Context, uri: Uri): List<Entry> {
        val path = SubtitleLoader.pathOf(ctx, uri) ?: return emptyList()
        val dir = path.substringBeforeLast('/', "")
        if (dir.isEmpty()) return emptyList()
        val list = if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) {
            MediaRepo.query(ctx).filter { it.folderPath == dir }.map { Entry(it.uri, it.name) }
        } else runCatching {
            File(dir).listFiles { f -> f.isFile && f.extension.lowercase() in VIDEO_EXTS }?.map { Entry(Uri.fromFile(it), it.name) } ?: emptyList()
        }.getOrDefault(emptyList())
        return list.sortedWith { a, b -> naturalCompare(a.name, b.name) }
    }

    /** Index of the current item in [list]: same URI, else same file name. */
    fun indexOf(list: List<Entry>, uri: Uri, name: String): Int {
        val i = list.indexOfFirst { it.uri == uri }
        return if (i >= 0) i else list.indexOfFirst { it.name == name }
    }

    /** Natural order: digit runs compare as numbers, the rest case-insensitively. */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb); if (c != 0) return c
                i = ei; j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar()); if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}
