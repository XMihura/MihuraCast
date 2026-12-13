package dev.luma.cast.media

import java.io.File
import java.util.UUID
import kotlinx.coroutines.*

/**
 * Keep the last completed remux for a quick reconnect. Only an idle directory
 * can expire. Each active session owns its files until every HTTP reader exits.
 * The controller clears orphaned directories after process death.
 */
internal class PreparedCache(
    private val root: File,
    private val scope: CoroutineScope,
    private val ttlMs: Long = 30 * 60_000L,
) {
    private data class Entry(val video: Video, val mode: Mode, val rotation: Int, val dir: File)
    private var saved: Entry? = null
    private var expiry: Job? = null

    @Synchronized
    fun acquire(video: Video, mode: Mode, rotation: Int = 0): File {
        val entry = saved
        if (entry != null && entry.video == video && entry.mode == mode &&
            entry.rotation == rotation && entry.dir.isDirectory
        ) {
            saved = null
            expiry?.cancel()
            return entry.dir
        }
        // Make room for a different large file before checking free space for conversion.
        clear()
        return File(root, UUID.randomUUID().toString()).apply { check(mkdirs()) }
    }

    @Suppress("UsableSpace") // Keeping an optional cache must never cause Android to reclaim other files.
    @Synchronized
    fun release(dir: File, video: Video, mode: Mode, completed: Boolean, rotation: Int = 0) {
        if (!completed || mode !in CACHED_MODES || dir.usableSpace < MIN_FREE_BYTES) {
            dir.deleteRecursively()
            return
        }
        dir.resolve("dash/pending").deleteRecursively()
        dir.resolve("pending.mp4").delete()
        clear()
        val entry = Entry(video, mode, rotation, dir)
        saved = entry
        expiry = scope.launch(Dispatchers.IO) {
            delay(ttlMs)
            synchronized(this@PreparedCache) {
                if (saved === entry) clear()
            }
        }
    }

    @Synchronized
    fun clear() {
        expiry?.cancel()
        saved?.dir?.deleteRecursively()
        saved = null
    }

    private companion object {
        val CACHED_MODES = setOf(Mode.AUDIO, Mode.REMUX, Mode.COMPATIBLE, Mode.SMOOTH)
        const val MIN_FREE_BYTES = 128L * 1024 * 1024
    }
}
