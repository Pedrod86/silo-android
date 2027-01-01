package org.siloserver.silo.common.plus

import android.content.Context
import android.text.format.Formatter
import android.webkit.WebView
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import coil3.imageLoader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * OmniPlay Media "Clear cache": deletes what the app can fetch again (pictures, web
 * page files, opened books, update files). Sign-ins, settings and downloads
 * live elsewhere and are not touched.
 */
object SiloPlusCache {

    private fun folders(context: Context): List<File> =
        listOfNotNull(context.cacheDir, context.codeCacheDir) + context.externalCacheDirs.filterNotNull()

    suspend fun size(context: Context): Long = withContext(Dispatchers.IO) { folders(context.applicationContext).sumOf(::sizeOf) }

    /** Clears the cache and returns how many bytes that freed. */
    suspend fun clear(context: Context): Long {
        val app = context.applicationContext
        val before = size(app)
        withContext(Dispatchers.Main) {
            app.imageLoader.memoryCache?.clear()
            // A device without a WebView has no web cache either.
            runCatching { WebView(app).apply { clearCache(true) }.destroy() }
        }
        withContext(Dispatchers.IO) {
            // The picture cache keeps an open index, so it empties itself.
            val pictures = app.imageLoader.diskCache
            pictures?.clear()
            empty(folders(app), keep = setOfNotNull(pictures?.directory?.toFile(), File(app.cacheDir, "WebView")))
        }
        return (before - size(app)).coerceAtLeast(0)
    }

    fun format(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    internal fun empty(folders: List<File>, keep: Set<File>) {
        folders.forEach { folder ->
            folder.listFiles()?.forEach { if (it !in keep) it.deleteRecursively() }
        }
    }

    private fun sizeOf(folder: File): Long = folder.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
}

/** The "Clean cache" row's value and action, shared by phone and TV settings. */
class ClearCacheRow internal constructor(val label: String, val clear: () -> Unit)

@Composable
fun rememberClearCache(context: Context): ClearCacheRow {
    val scope = rememberCoroutineScope()
    var bytes by remember { mutableStateOf<Long?>(null) }
    var clearing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { bytes = SiloPlusCache.size(context) }
    val label = when {
        clearing -> "Cleaning…"
        else -> bytes?.let { SiloPlusCache.format(context, it) }.orEmpty()
    }
    return ClearCacheRow(label) {
        if (clearing) return@ClearCacheRow
        clearing = true
        scope.launch {
            val result = runCatching { SiloPlusCache.clear(context) }
            bytes = SiloPlusCache.size(context)
            clearing = false
            val message = result.fold({ "Cache cleaned: ${SiloPlusCache.format(context, it)} freed" }, { "The cache couldn't be cleaned" })
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
}
