package com.tymed.app.data

import com.tymed.app.data.dao.ScheduleWithMedication

data class DoseReminderParams(
    val scheduleId: Long,
    val medicationId: Long,
    val profileId: Long,
    val medicationName: String,
    val dosage: String?,
    val timeOfDay: String, // "HH:MM"
    val recurrenceType: String,
    val daysOfWeek: List<Int>?, // 0=Sun..6=Sat; only meaningful when recurrenceType == WEEKLY
    val startDate: String?,
    val endDate: String?,
    /** No default on purpose: an arming path that forgets it would silently undo a mute. */
    val mutedUntil: String?,
)

/** Boundary between the data layer (which decides *when* a dose should remind) and the alarm
 * subsystem (which owns AlarmManager/notifications) — implemented by
 * [com.tymed.app.alarm.AndroidAlarmScheduler]. Kept as an interface so repositories don't need
 * to know about AlarmManager, matching the old split between src/db (schedule decisions) and
 * src/notifications/scheduler.ts + the native module (actually arming the OS alarm). */
interface AlarmScheduler {
    /** Arms (or idempotently re-arms) the daily reminder for one schedule. While muted, that's
     * the first occurrence after the mute ends (or nothing at all, if it's indefinite), and any
     * pending snooze follow-up is dropped. */
    fun scheduleDoseReminders(params: DoseReminderParams)

    /** Cancels both the daily chain and any pending snooze follow-up for one schedule. */
    fun cancelDoseReminders(scheduleId: Long)

    /** Silences one specific alarm that's already ringing right now (e.g. dose marked taken from
     * the UI while it was sounding), identified by its request code — cancelling the pending
     * entry alone has no effect on one in progress. Scoped to a single request code so resolving
     * one ringing dose never silences a different one still ringing (a different profile's, or
     * the same schedule's own snooze follow-up). Also forgets it was ringing at all, so the alert
     * screen can never bring it back as a dose that's due. */
    fun stopRinging(requestCode: Int)

    /** Stops today's already-armed alarm from ringing without breaking the recurring chain: the
     * daily alarm re-arms itself on every fire, so a bare cancel would silently kill future days
     * too. Re-arms for tomorrow's occurrence instead (a no-op past the schedule's end date). */
    fun skipTodaysDoseReminder(schedule: ScheduleWithMedication)

    /** Re-arms every given (already-enabled) schedule's next occurrence — a backstop called once
     * on app start in case a reboot wasn't caught for any reason (BootReceiver missed it, or a
     * fresh debug install never received BOOT_COMPLETED at all). */
    fun rearmAllScheduleAlarms(schedules: List<ScheduleWithMedication>)

    /** Mirrors the follow-up (snooze) interval into fast local storage the alarm can read
     * synchronously at ring time, without an async Room query on the activity's hot path. The
     * Room `app_settings` row (via SettingsRepository) stays the source of truth for display. */
    fun setFollowUpMinutes(profileId: Long, minutes: Int)

    /** Drops a deleted profile's mirrored follow-up interval from that same local storage. */
    fun clearFollowUpMinutes(profileId: Long)
}
