package dev.luma.cast.playback

import android.app.*
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.luma.cast.MainActivity
import dev.luma.cast.R

/** Keeps the local endpoint available when the sender screen is turned off. */
class StreamService : Service() {
    private val controller get() = (application as MihuraCastApp).controller
    private var power: StreamPower? = null
    private var session = -1

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getIntExtra(ID, -1) ?: -1
        if (!controller.isCurrent(id)) {
            if (!controller.states.value.active) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) {
            Log.i("MihuraCast", "Stop requested from notification")
            controller.stop()
            return START_NOT_STICKY
        }
        session = id
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.streaming), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, id, Intent(this, StreamService::class.java).setAction(STOP).putExtra(ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.streaming))
            .setContentText(controller.states.value.video?.name)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, getString(R.string.stop), stop)
            .build()
        startForeground(42, notification)
        if (power == null) {
            power = StreamPower(this) { controller.diagnostic(CastEvent.SCREEN) }
                .also { it.start(controller.states) }
        }
        controller.serve(id)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        power?.close()
        if (controller.isCurrent(session)) {
            controller.diagnostic(CastEvent.SERVICE_LOST)
            controller.stop(Problem.CONNECTION, stopReceiver = false)
        }
        super.onDestroy()
    }

    companion object {
        const val ID = "session"
        private const val CHANNEL = "stream"
        private const val STOP = "dev.luma.cast.STOP"
    }
}
