package com.connor.podcasts.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationCompat
import com.connor.podcasts.App
import com.connor.podcasts.MainActivity
import org.json.JSONObject

/**
 * The remote front door (the Music Player pattern): the assistant launcher fires
 * this translucent trampoline with the launcher's `intent` command — component
 * `com.connor.podcasts.remote.RemoteCommandActivity`, action
 * [ACTION_COMMAND], extras [EXTRA_CMD] (string, JSON command object) and
 * [EXTRA_COMMAND_ID] (string, the assistant's command id, logged verbatim).
 *
 * Being an activity puts the app in the foreground, where Android grants
 * audio focus (the music player's spike finding — background processes are
 * denied, and playback then never begins). Opens MainActivity (the command
 * IS "play the app") and resumes the last-played episode with playback via
 * [App.player remotePlay][com.connor.podcasts.player.PlayerConnection.remotePlay];
 * nothing ever played, it just opens the app. Logs a result line the assistant's
 * e2e and debugging can check; a failed command posts a notification with
 * the raw reason (Connor's rule: no sanitized errors).
 */
class RemoteCommandActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val commandId = intent?.getStringExtra(EXTRA_COMMAND_ID) ?: ""
        val cmdJson = intent?.getStringExtra(EXTRA_CMD) ?: ""
        val action = runCatching { JSONObject(cmdJson).optString("action", "") }.getOrDefault("")

        if (action == ACTION_PLAY) {
            // singleTask: brings the existing task forward or starts fresh.
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            App.get().player.remotePlay()
            Log.i(TAG, "remote command id=$commandId status=started")
        } else {
            val reason = when {
                action.isBlank() -> "unreadable or blank cmd: $cmdJson"
                else -> "unknown action: $action"
            }
            Log.i(TAG, "remote command id=$commandId status=failed reason=$reason")
            notifyFailure(this, reason)
        }
        finish()
    }

    private fun notifyFailure(ctx: Context, reason: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        // Channels are 26+; NotificationCompat below ignores the id.
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Remote commands", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val notification: Notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Podcasts command failed")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }

    companion object {
        private const val TAG = "RemoteCommand"
        private const val CHANNEL_ID = "remote_commands"
        private const val NOTIFICATION_ID = 4712
        private const val ACTION_PLAY = "play"

        /** The action the assistant launcher's `intent` command fires. */
        const val ACTION_COMMAND = "com.connor.podcasts2.remote.COMMAND"
        const val EXTRA_CMD = "cmd"
        const val EXTRA_COMMAND_ID = "command_id"
    }
}
