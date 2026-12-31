package app.tubehaus.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import app.tubehaus.ui.L
import app.tubehaus.ui.tr

/**
 * Lightweight state for resuming TubeHaus after an Android restart (Settings → Resume after device restart).
 * Stored in SharedPreferences so [BootReceiver] can decide without initializing [TubeApp.state] when off or idle.
 */
object BootResume {
    private const val PREFS = "boot_resume"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_RUNNING = "running"
    private const val KEY_PLAYING = "playing"
    private const val KEY_VIDEO_ID = "video_id"
    private const val KEY_TITLE = "title"
    private const val KEY_LANG = "lang"
    private const val CHANNEL = "boot_resume"
    private const val NOTIFY_ID = 4713

    const val EXTRA_BOOT_RESUME = "th_boot_resume"
    const val EXTRA_VIDEO_ID = "th_boot_video_id"

    /** set on ACTION_SHUTDOWN so the subsequent MainActivity.onStop() doesn't clear the running flag */
    @Volatile
    var shuttingDown = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun setEnabled(ctx: Context, on: Boolean, lang: String = "") {
        prefs(ctx).edit().apply {
            putBoolean(KEY_ENABLED, on)
            if (lang.isNotEmpty()) putString(KEY_LANG, lang)
            if (!on) {
                putBoolean(KEY_RUNNING, false)
                putBoolean(KEY_PLAYING, false)
                remove(KEY_VIDEO_ID)
                remove(KEY_TITLE)
            }
        }.apply()
    }

    fun markRunning(
        ctx: Context,
        running: Boolean,
        playing: Boolean = false,
        videoId: String = "",
        title: String = "",
        lang: String = "",
        sync: Boolean = false,
    ) {
        val ed = prefs(ctx).edit()
            .putBoolean(KEY_RUNNING, running)
            .putBoolean(KEY_PLAYING, playing)
            .putString(KEY_VIDEO_ID, if (running) videoId else "")
            .putString(KEY_TITLE, if (running) title else "")
        if (lang.isNotEmpty()) ed.putString(KEY_LANG, lang)
        if (sync) ed.commit() else ed.apply()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit()
            .putBoolean(KEY_RUNNING, false)
            .putBoolean(KEY_PLAYING, false)
            .remove(KEY_VIDEO_ID)
            .remove(KEY_TITLE)
            .apply()
    }

    /** Android 10+ requires SYSTEM_ALERT_WINDOW to launch an Activity directly from a background BroadcastReceiver. */
    fun canOpenAutomatically(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(ctx)

    fun onShutdown(ctx: Context) {
        shuttingDown = true
        val p = prefs(ctx)
        if (!p.getBoolean(KEY_ENABLED, false)) return
        val tubeApp = ctx.applicationContext as? TubeApp ?: return
        val state = tubeApp.state
        val onScreen = tubeApp.platform.appOnScreen
        val pb = state.playback
        val playing = state.player.state.value.playing
        val active = onScreen || playing
        val v = pb.video?.takeIf { !pb.music }
        val lang = state.store.settings.value.lang.ifEmpty { "en" }
        markRunning(
            ctx,
            running = active,
            playing = playing && v != null,
            videoId = v?.id.orEmpty(),
            title = v?.title.orEmpty(),
            lang = lang,
            sync = true,
        )
        if (active) runCatching { state.store.flush() }
    }

    fun onBoot(ctx: Context) {
        val p = prefs(ctx)
        if (!p.getBoolean(KEY_ENABLED, false) || !p.getBoolean(KEY_RUNNING, false)) return
        val wasPlaying = p.getBoolean(KEY_PLAYING, false)
        val videoId = p.getString(KEY_VIDEO_ID, "").orEmpty()
        val title = p.getString(KEY_TITLE, "").orEmpty()
        val lang = p.getString(KEY_LANG, "").orEmpty()
        clear(ctx)
        val open = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_BOOT_RESUME, true)
            if (wasPlaying && videoId.isNotEmpty()) putExtra(EXTRA_VIDEO_ID, videoId)
        }
        if (canOpenAutomatically(ctx)) {
            if (runCatching { ctx.startActivity(open) }.isSuccess) return
        }
        postNotification(ctx, open, title, lang)
    }

    private fun postNotification(ctx: Context, open: Intent, title: String, lang: String) {
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (lang.isNotEmpty()) L.lang = lang
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Resume playback"), NotificationManager.IMPORTANCE_DEFAULT))
        }
        val tap = PendingIntent.getActivity(ctx, NOTIFY_ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(tr("Resume playback"))
            .setContentText(title.ifEmpty { tr("Tap to continue where you left off") })
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFY_ID, n)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> BootResume.onBoot(context)
            Intent.ACTION_SHUTDOWN, "android.intent.action.QUICKBOOT_POWEROFF" -> BootResume.onShutdown(context)
        }
    }
}
