package com.tymed.app.alarm

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class RingingAlarmInfo(
    val requestCode: Int,
    val scheduleId: Int,
    val medicationId: Int,
    val profileId: Int,
    val medicationName: String,
    val dosage: String?,
    val ringingSinceMillis: Long,
)

/**
 * In-memory record of every alarm currently ringing, keyed by request code — set by
 * [AlarmReceiver] when it starts the ring service / fallback notification for one, and cleared
 * by [stopRingingAlarm] whenever that specific one is resolved, wherever from. A list, not a single
 * slot: two different profiles' doses can legitimately be due at the same moment on a shared
 * device, and resolving one must never make the app forget another is still ringing. Lets
 * [com.tymed.app.MainActivity] re-show [AlarmActivity] when the app is opened some other way than
 * tapping a notification — e.g. the launcher icon — while a dose alert is still firing.
 * Deliberately process-local (no Room/DataStore persistence): it mirrors the live
 * `AlarmManager`/service state, which is itself gone the moment the process dies.
 */
object RingingAlarmTracker {
    private val _current = MutableStateFlow<List<RingingAlarmInfo>>(emptyList())
    val current: StateFlow<List<RingingAlarmInfo>> = _current

    fun start(info: RingingAlarmInfo) {
        _current.update { list -> list.filterNot { it.requestCode == info.requestCode } + info }
    }

    fun clear(requestCode: Int) {
        _current.update { list -> list.filterNot { it.requestCode == requestCode } }
    }
}

/** Builds the launch intent for [AlarmActivity] to show a given ringing alarm — shared by
 * [com.tymed.app.MainActivity] (re-showing one when the app opens some other way than tapping its
 * notification) and [AlarmActivity] itself (chaining to the next still-ringing alarm once the one
 * on screen is resolved). */
fun ringingAlarmIntent(context: Context, info: RingingAlarmInfo): Intent =
    Intent(context, AlarmActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, info.requestCode)
        putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, info.scheduleId)
        putExtra(AlarmReceiver.EXTRA_MEDICATION_ID, info.medicationId)
        putExtra(AlarmReceiver.EXTRA_PROFILE_ID, info.profileId)
        putExtra(AlarmReceiver.EXTRA_MEDICATION_NAME, info.medicationName)
        putExtra(AlarmReceiver.EXTRA_DOSAGE, info.dosage)
        putExtra(AlarmReceiver.EXTRA_RINGING_SINCE_MILLIS, info.ringingSinceMillis)
    }

/** The one way to stop a ringing alarm, whoever resolves it: the alert screen's Taken/Snooze, or
 * the dose being marked from inside the app. Clears every place a ringing alarm lives, for
 * [requestCode] alone: its [RingingAlarmTracker] entry, its notification (the fallback path has
 * no service to take that down), and the ring service's sound. Marking a dose in the app used to
 * stop only the sound, so the entry outlived the alarm and the alert screen showed it again hours
 * later as if it were due — snoozed a second time, or marked taken on the wrong dose. */
fun stopRingingAlarm(context: Context, requestCode: Int) {
    RingingAlarmTracker.clear(requestCode)
    NotificationManagerCompat.from(context).cancel(requestCode)
    context.startService(
        Intent(context, AlarmRingService::class.java).apply {
            action = AlarmRingService.ACTION_STOP
            putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
        },
    )
}

/** How long after firing an alarm counts as ringing on the tracker's word alone: [AlarmReceiver]
 * records it before the ring service it starts is running (or has posted the fallback
 * notification), so for a moment nothing else can vouch for it. */
const val JUST_FIRED_GRACE_MILLIS = 30_000L

/** Whether [info]'s alarm is genuinely still going — sounding through [AlarmRingService], or up as
 * a fallback notification (the path with no service behind it) — rather than just still listed in
 * the tracker. Every resolve path clears the tracker through [stopRingingAlarm], so a mismatch
 * means some path got missed, and an alarm that isn't ringing must never be shown as due. */
fun isStillRinging(context: Context, info: RingingAlarmInfo, nowMillis: Long = System.currentTimeMillis()): Boolean {
    if (nowMillis - info.ringingSinceMillis < JUST_FIRED_GRACE_MILLIS) return true
    if (AlarmRingService.isRinging(info.requestCode)) return true
    val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    return notificationManager.activeNotifications.any {
        it.id == info.requestCode &&
            it.notification.category == Notification.CATEGORY_ALARM &&
            // The ring service's own notification can outlive its sound (the system keeps a
            // foreground notification up until the service lets go of it); whether that alarm is
            // ringing is the service's to say, above.
            it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE == 0
    }
}

/** The tracked alarms that are still genuinely ringing (see [isStillRinging]), oldest first.
 * Anything else in the tracker is left out rather than shown. */
fun stillRingingAlarms(context: Context): List<RingingAlarmInfo> =
    RingingAlarmTracker.current.value.filter { isStillRinging(context, it) }
