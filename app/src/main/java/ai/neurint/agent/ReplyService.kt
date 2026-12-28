package ai.neurint.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/** Keeps the app running while it writes a reply, also when another app is open or the screen is off. */
class ReplyService : Service() {
  private var wakeLock: PowerManager.WakeLock? = null
  private var shown = ""

  // What the model is doing, not what it writes: notifications can show on the lock screen.
  private val refresh = object : Runnable {
    override fun run() {
      val message = (application as App).session.ongoing.value?.live?.message?.value
      val now = listOfNotNull(message?.now?.ifEmpty { null }, message?.stats?.toString()).joinToString(" · ")
      if (now != shown) {
        shown = now
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
      }
      main.postDelayed(this, 3000)
    }
  }

  override fun onBind(intent: Intent?) = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    running = this
    if (!wanted) { stopSelf(); return START_NOT_STICKY } // already finished
    main.removeCallbacks(refresh)
    main.postDelayed(refresh, 1000)
    if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nobodyasked:reply").apply { acquire(MAX_MILLIS) }
    return START_NOT_STICKY
  }

  override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

  override fun onDestroy() {
    main.removeCallbacks(refresh)
    wakeLock?.takeIf { it.isHeld }?.release()
    wakeLock = null
    if (running === this) running = null
  }

  private fun notification(): Notification {
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Replies in progress", NotificationManager.IMPORTANCE_LOW))
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
    return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mark).setContentTitle("Working on your answer").setContentText(shown)
      .setOnlyAlertOnce(true).setContentIntent(open).setOngoing(true).build()
  }

  companion object {
    private const val CHANNEL = "replies"
    private const val NOTIFICATION = 1
    private const val MAX_MILLIS = 60 * 60 * 1000L
    private const val QUESTION = 2
    private val main = Handler(Looper.getMainLooper())
    private var wanted = false
    private var running: ReplyService? = null

    fun start(context: Context) {
      wanted = true
      try {
        context.startForegroundService(Intent(context, ReplyService::class.java))
      } catch (e: IllegalStateException) { Log.w("ReplyService", "Not started") } // not allowed from the background; the reply runs without it
    }

    /** The user is needed. Does not say what for, as others may see the screen. */
    fun question(context: Context) {
      val manager = context.getSystemService(NotificationManager::class.java)
      manager.createNotificationChannel(NotificationChannel("questions", "Questions for you", NotificationManager.IMPORTANCE_DEFAULT))
      val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
      manager.notify(QUESTION, Notification.Builder(context, "questions").setSmallIcon(R.drawable.ic_mark).setContentTitle("Your OK is needed").setContentText("The model wants to do something. Tap to see what.").setContentIntent(open).setAutoCancel(true).build())
    }

    fun answered(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(QUESTION)

    fun stop() {
      wanted = false
      running?.stopSelf()
    }
  }
}
