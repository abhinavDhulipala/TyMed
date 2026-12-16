package com.tymed.app.alarm

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

const val ALARM_CHANNEL_ID = "tymed-alarm-ring"

/** The channel for [postFallbackAlarmNotification] alone. Unlike [ALARM_CHANNEL_ID] it sounds and
 * vibrates by itself: on that path no ring service is playing anything, so the notification is
 * the only thing that can make noise. A channel's sound can't be changed once it exists, hence a
 * channel of its own rather than reusing the silent one. */
const val ALARM_FALLBACK_CHANNEL_ID = "tymed-alarm-fallback"

/** Shared by the ring service and the fallback notification so both feel like the same alarm. */
val ALARM_VIBRATION_PATTERN = longArrayOf(0, 800, 400, 800, 400)

/** Follows whatever the user has picked as their alarm sound, rather than a copy of it. */
private val ALARM_SOUND_URI = Settings.System.DEFAULT_ALARM_ALERT_URI

/** On the alarm stream, so it plays at alarm volume and Do Not Disturb treats it as an alarm. */
private val ALARM_AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_ALARM)
    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
    .build()

/** The ring service's channel: silent, because the service plays the sound itself. The fallback
 * path, with no service, uses [ALARM_FALLBACK_CHANNEL_ID] instead — same full-screen-intent
 * notification, but one that rings.
 * Notification channels don't exist before API 26 (minSdk here is 24) — a notification posted
 * with a channel id that doesn't exist on those OS versions just posts without channel-level
 * controls, so this is a no-op rather than a gate on the rest of the alarm flow. */
fun ensureAlarmChannel(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(ALARM_CHANNEL_ID) == null) {
        val channel = NotificationChannel(ALARM_CHANNEL_ID, "Alarm", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Full-screen medication alarms"
            // The looping MediaPlayer handles sound when the ring service is running; a
            // channel sound too would double up.
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }
}

/** See [ALARM_FALLBACK_CHANNEL_ID]. */
fun ensureAlarmFallbackChannel(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(ALARM_FALLBACK_CHANNEL_ID) == null) {
        val channel = NotificationChannel(ALARM_FALLBACK_CHANNEL_ID, "Alarm (backup)", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Rings for a medication alarm when its normal alarm sound can't start"
            setSound(ALARM_SOUND_URI, ALARM_AUDIO_ATTRIBUTES)
            enableVibration(true)
            vibrationPattern = ALARM_VIBRATION_PATTERN
        }
        manager.createNotificationChannel(channel)
    }
}

/** [audible] is for the fallback path, which has no ring service playing a sound: the
 * notification then makes the alarm's sound and vibration itself, and keeps repeating them until
 * it's dealt with. */
fun buildAlarmNotification(
    context: Context,
    requestCode: Int,
    scheduleId: Int,
    medicationId: Int,
    profileId: Int,
    medicationName: String,
    dosage: String?,
    ringingSinceMillis: Long,
    audible: Boolean = false,
): Notification {
    val fullScreenIntent = Intent(context, AlarmActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
        putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, scheduleId)
        putExtra(AlarmReceiver.EXTRA_MEDICATION_ID, medicationId)
        putExtra(AlarmReceiver.EXTRA_PROFILE_ID, profileId)
        putExtra(AlarmReceiver.EXTRA_MEDICATION_NAME, medicationName)
        putExtra(AlarmReceiver.EXTRA_DOSAGE, dosage)
        putExtra(AlarmReceiver.EXTRA_RINGING_SINCE_MILLIS, ringingSinceMillis)
    }
    val fullScreenPendingIntent = PendingIntent.getActivity(
        context,
        requestCode,
        fullScreenIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val builder = NotificationCompat.Builder(context, if (audible) ALARM_FALLBACK_CHANNEL_ID else ALARM_CHANNEL_ID)
        .setContentTitle("Time for $medicationName")
        .setContentText(dosage?.let { "Dose: $it" } ?: "Time to take your dose")
        .setSmallIcon(context.applicationInfo.icon)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setCategory(NotificationCompat.CATEGORY_ALARM)
        .setFullScreenIntent(fullScreenPendingIntent, true)
        .setContentIntent(fullScreenPendingIntent)
        .setOngoing(true)
    if (audible) {
        // Only read before Android 8, which has no channels; from 8 on the channel decides.
        builder.setSound(ALARM_SOUND_URI, AudioManager.STREAM_ALARM)
        builder.setVibrate(ALARM_VIBRATION_PATTERN)
    }
    return builder.build().apply {
        // One chime is easy to miss: repeat until it's resolved (which cancels it), as a ringing
        // alarm would. Opening the notification shade also quiets it.
        if (audible) flags = flags or Notification.FLAG_INSISTENT
    }
}

/** Posts the alarm notification directly, without an active [AlarmRingService] behind it. Used
 * when the OS refuses to start that foreground service — e.g. background-start restrictions
 * rejecting it on a process that's never run since a reboot. With no service to play anything,
 * the notification rings by itself (see [ALARM_FALLBACK_CHANNEL_ID]) and repeats until resolved;
 * the full-screen takeover and its Taken/Snooze actions work as usual. It used to go out on the
 * ring service's own channel, which is deliberately silent — so this path made no sound at all.
 * Posted under [requestCode] (not a shared id) so it never replaces a different alarm's
 * still-active notification. */
// POST_NOTIFICATIONS is requested at app startup (see TymedApp.kt); if the user denied it,
// notify() simply doesn't show anything rather than throwing — there's no crash to guard
// against, just nothing lint can verify across files.
@SuppressLint("MissingPermission")
fun postFallbackAlarmNotification(
    context: Context,
    requestCode: Int,
    scheduleId: Int,
    medicationId: Int,
    profileId: Int,
    medicationName: String,
    dosage: String?,
    ringingSinceMillis: Long,
) {
    ensureAlarmFallbackChannel(context)
    val notification = buildAlarmNotification(
        context,
        requestCode,
        scheduleId,
        medicationId,
        profileId,
        medicationName,
        dosage,
        ringingSinceMillis,
        audible = true,
    )
    NotificationManagerCompat.from(context).notify(requestCode, notification)
}
