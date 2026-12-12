package dev.luma.cast.playback

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

enum class CastEvent {
    START, SCREEN, SUSPENDED, SESSION_END, RESUME_FAILED, STATUS_FAILED, LOAD_FAILED,
    ADDRESS_CHANGED, NETWORK_REPLACED, ROUTE_LOST, STATUS_TIMEOUT, STALLED,
    REJOIN, VERIFIED, RELOAD, SERVICE_LOST, END
}

/** Only fixed event names, enums and counters can reach the debug journal. */
internal data class CastDiagnostic(
    val event: CastEvent, val link: Link, val phase: Phase, val positionMs: Long,
    val screenOn: Boolean, val httpIdleSec: Long? = null, val code: Int? = null, val problem: Problem? = null,
) {
    fun line() = buildString {
        append("Cast event=$event link=$link phase=$phase positionMs=$positionMs screenOn=$screenOn")
        httpIdleSec?.let { append(" httpIdleSec=$it") }
        code?.let { append(" code=$it") }
        problem?.let { append(" problem=$it") }
    }
}

internal class CastDiagnostics(private val app: Context, private val scope: CoroutineScope) {
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val debug = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val power = app.getSystemService(PowerManager::class.java)

    fun record(
        event: CastEvent, state: PlayerState, positionMs: Long, httpIdleSec: Long? = null,
        code: Int? = null, problem: Problem? = null,
    ) {
        val entry = CastDiagnostic(event, state.link, state.phase, positionMs, power.isInteractive,
            httpIdleSec, code, problem)
        Log.i("MihuraCast", entry.line())
        if (!debug) return
        val now = Instant.now()
        scope.launch(writer) {
            try {
                val file = File(app.noBackupFilesDir, "cast-events.log")
                val previous = if (file.length() in 1..16_384L) file.readLines() else emptyList()
                val pending = File(app.noBackupFilesDir, "cast-events.tmp")
                pending.writeText(history(previous, now, entry))
                Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (error: Exception) {
                Log.w("MihuraCast", "Diagnostic write failed type=${error.javaClass.simpleName}")
            }
        }
    }

    companion object {
        fun history(previous: List<String>, now: Instant, entry: CastDiagnostic): String =
            (previous.takeLast(23) + "$now ${entry.line()}").joinToString("\n", postfix = "\n")
    }
}
