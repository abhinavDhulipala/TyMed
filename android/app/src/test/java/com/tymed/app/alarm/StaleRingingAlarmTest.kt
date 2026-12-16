package com.tymed.app.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.tymed.app.MainActivity
import com.tymed.app.TymedApplication
import com.tymed.app.data.dao.ScheduleWithMedication
import com.tymed.app.data.entity.RecurrenceType
import com.tymed.app.data.entity.Schedule
import com.tymed.app.data.repository.MedicationInput
import com.tymed.app.data.repository.RecurrenceInput
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * A ringing alarm must stop being "ringing" — everywhere — the moment it's resolved, however it's
 * resolved. Otherwise the alert screen shows it again later as a dose that's due.
 *
 * The incident this guards against, as recorded on-device: the evening dose's alarm was stopped by
 * marking the dose from inside the app, which silenced it but left it in [RingingAlarmTracker]. The
 * next morning, snoozing the morning alarm moved the alert screen on to that leftover evening
 * alarm (so it took two snoozes), which armed a real snooze for the evening dose; and when both
 * rang, tapping Taken marked *tonight's* dose taken at 9:25 AM — so the 9:10 PM alarm never rang.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TymedApplication::class) // AlarmActivity uses the app's container, as it does for real
class StaleRingingAlarmTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val scheduler = AndroidAlarmScheduler(context)
    private val services = mutableListOf<ServiceController<AlarmRingService>>()

    private val morning = 41
    private val evening = 42
    private val twelveHoursAgo get() = System.currentTimeMillis() - 12 * 60 * 60_000L

    @Before
    fun setUp() {
        // The tracker is process-wide, so start from nothing whatever an earlier test left behind.
        RingingAlarmTracker.current.value.forEach { RingingAlarmTracker.clear(it.requestCode) }
    }

    @After
    fun tearDown() {
        services.forEach { it.destroy() }
        RingingAlarmTracker.current.value.forEach { RingingAlarmTracker.clear(it.requestCode) }
    }

    @Test
    fun `marking a dose from the app while its alarm rings forgets that alarm, and only that one`() {
        val other = 43
        fireAlarm(evening, isPrimary = true)
        fireAlarm(evening + SNOOZE_REQUEST_CODE_OFFSET, scheduleId = evening, isPrimary = false)
        fireAlarm(other, isPrimary = true)

        // DoseActions.markDose's call when today's dose is marked from the Today screen.
        scheduler.skipTodaysDoseReminder(schedule(evening, "21:10"))

        assertEquals(listOf(other), tracked())
    }

    @Test
    fun `stopRinging forgets the alarm as well as silencing it`() {
        fireAlarm(evening, isPrimary = true)

        scheduler.stopRinging(evening)

        assertEquals(emptyList<Int>(), tracked())
    }

    /** The incident end to end, through the real receiver, scheduler and alert screen. */
    @Test
    fun `snoozing the morning alarm after the evening dose was marked in the app takes one tap, not two`() {
        // Last night: the evening alarm rings, and the dose is marked taken from inside the app.
        fireAlarm(evening, isPrimary = true)
        scheduler.skipTodaysDoseReminder(schedule(evening, "21:10"))

        // This morning: the morning alarm rings and is snoozed from the alert screen.
        fireAlarm(morning, isPrimary = true)
        val screen = alarmScreen(morning, "Morning med")
        tapSnooze(screen)

        assertSnoozeWasTheLastStep(screen)
        assertFalse("no snooze may be armed for the evening dose", pendingAlarmExists(evening + SNOOZE_REQUEST_CODE_OFFSET))
    }

    /** Safety net: should any path ever again leave an entry behind, the alert screen must not
     * offer it — even though it's still listed in the tracker. */
    @Test
    fun `a leftover tracker entry for an alarm that is no longer ringing is never shown`() {
        RingingAlarmTracker.start(info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo))

        fireAlarm(morning, isPrimary = true)
        val screen = alarmScreen(morning, "Morning med")
        tapSnooze(screen)

        assertSnoozeWasTheLastStep(screen)
        assertFalse(hasText(screen.window.decorView, "Evening med"))
        assertFalse(pendingAlarmExists(evening + SNOOZE_REQUEST_CODE_OFFSET))
        assertTrue("MainActivity must not re-show it either", stillRingingAlarms(context).none { it.requestCode == evening })
    }

    @Test
    fun `an alarm still ringing through the ring service is shown next, marked as another dose`() {
        startRingService(evening, "Evening med")
        // Well past the just-fired grace period: only the service can vouch for it now.
        RingingAlarmTracker.start(info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo))

        fireAlarm(morning, isPrimary = true)
        val screen = alarmScreen(morning, "Morning med")
        assertFalse("a screen showing just its own alarm has no banner", hasText(screen.window.decorView, AlarmActivity.ANOTHER_DOSE_LABEL))
        tapSnooze(screen)

        assertFalse(screen.isFinishing)
        assertEquals(evening, screen.intent.getIntExtra(AlarmReceiver.EXTRA_REQUEST_CODE, -1))
        assertTrue(hasText(screen.window.decorView, "Evening med"))
        assertTrue(hasText(screen.window.decorView, AlarmActivity.ANOTHER_DOSE_LABEL))
    }

    @Test
    fun `an alarm still up as a fallback notification is shown next`() {
        // The path with no ring service behind it, when the OS refuses to start that service.
        postFallbackAlarmNotification(context, evening, evening, 1, 1, "Evening med", null, twelveHoursAgo)
        RingingAlarmTracker.start(info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo))

        fireAlarm(morning, isPrimary = true)
        val screen = alarmScreen(morning, "Morning med")
        tapSnooze(screen)

        assertFalse(screen.isFinishing)
        assertTrue(hasText(screen.window.decorView, "Evening med"))
        assertTrue(hasText(screen.window.decorView, AlarmActivity.ANOTHER_DOSE_LABEL))
    }

    @Test
    fun `isStillRinging trusts a just-fired alarm before its service has started`() {
        val justFired = info(evening, "Evening med", ringingSinceMillis = System.currentTimeMillis())

        assertTrue(isStillRinging(context, justFired))
        assertFalse(isStillRinging(context, justFired, nowMillis = justFired.ringingSinceMillis + JUST_FIRED_GRACE_MILLIS))
    }

    @Test
    fun `isStillRinging follows the ring service`() {
        val service = startRingService(evening, "Evening med")
        ringAlso(service, morning)
        val old = info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo)
        assertTrue(isStillRinging(context, old))

        service.withIntent(stopIntent(evening)).startCommand(0, 3)

        assertFalse(isStillRinging(context, old))
        assertTrue("the other alarm it's sounding is unaffected", AlarmRingService.isRinging(morning))
    }

    @Test
    fun `isStillRinging follows the fallback notification`() {
        val old = info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo)
        postFallbackAlarmNotification(context, evening, evening, 1, 1, "Evening med", null, twelveHoursAgo)
        assertTrue(isStillRinging(context, old))

        stopRingingAlarm(context, evening)

        assertFalse(isStillRinging(context, old))
    }

    @Test
    fun `the ring service forgets an alarm in the tracker when told to stop it, whoever asks`() {
        val service = startRingService(evening, "Evening med")
        ringAlso(service, morning)
        RingingAlarmTracker.start(info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo))
        RingingAlarmTracker.start(info(morning, "Morning med", ringingSinceMillis = twelveHoursAgo))

        // Straight to the service, skipping stopRingingAlarm's own tracker clear.
        service.withIntent(stopIntent(evening)).startCommand(0, 3)

        assertEquals(listOf(morning), tracked())
    }

    @Test
    fun `the ring service forgets everything it was still sounding when it is destroyed`() {
        val service = startRingService(evening, "Evening med")
        RingingAlarmTracker.start(info(evening, "Evening med", ringingSinceMillis = twelveHoursAgo))

        service.destroy()
        services.remove(service)

        assertEquals(emptyList<Int>(), tracked())
        assertFalse(AlarmRingService.isRinging(evening))
    }

    @Test
    fun `the alert screen says which of the medication's doses it is`() {
        val container = (context as TymedApplication).container
        val scheduleId = runBlocking {
            val profileId = container.profileRepository.createProfile("Test", "#E07A5F")
            val medicationId = container.medicationRepository.createMedication(
                profileId,
                MedicationInput("Rimadyl", "75mg", null, null, null, null),
            )
            container.scheduleRepository.createSchedule(medicationId, "21:10", RecurrenceInput(RecurrenceType.DAILY, null, null, null))
        }.toInt()

        val screen = alarmScreen(scheduleId, "Rimadyl")

        assertNotNull("the dose's time never appeared", waitForText(screen, "9:10 PM dose"))
    }

    private fun tracked(): List<Int> = RingingAlarmTracker.current.value.map { it.requestCode }

    private fun schedule(id: Int, timeOfDay: String) = ScheduleWithMedication(
        schedule = Schedule(id = id.toLong(), medicationId = 1, timeOfDay = timeOfDay, recurrenceType = RecurrenceType.DAILY),
        profileId = 1,
        medicationName = "Med $id",
        dosage = null,
    )

    private fun info(requestCode: Int, medicationName: String, ringingSinceMillis: Long) = RingingAlarmInfo(
        requestCode = requestCode,
        scheduleId = requestCode,
        medicationId = 1,
        profileId = 1,
        medicationName = medicationName,
        dosage = null,
        ringingSinceMillis = ringingSinceMillis,
    )

    /** Delivers the alarm's broadcast exactly as AlarmManager would. */
    private fun fireAlarm(requestCode: Int, scheduleId: Int = requestCode, isPrimary: Boolean) {
        AlarmReceiver().onReceive(
            context,
            Intent(context, AlarmReceiver::class.java).apply {
                putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
                putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, scheduleId)
                putExtra(AlarmReceiver.EXTRA_MEDICATION_ID, 1)
                putExtra(AlarmReceiver.EXTRA_PROFILE_ID, 1)
                putExtra(AlarmReceiver.EXTRA_MEDICATION_NAME, "Med $scheduleId")
                putExtra(AlarmReceiver.EXTRA_IS_PRIMARY, isPrimary)
                putExtra(AlarmReceiver.EXTRA_HOUR, 8)
                putExtra(AlarmReceiver.EXTRA_MINUTE, 0)
                putExtra(AlarmReceiver.EXTRA_RECURRENCE_TYPE, RecurrenceType.DAILY)
                putExtra(AlarmReceiver.EXTRA_DAYS_OF_WEEK, "")
                putExtra(AlarmReceiver.EXTRA_START_DATE, "")
                putExtra(AlarmReceiver.EXTRA_END_DATE, "")
            },
        )
    }

    private fun startRingService(requestCode: Int, medicationName: String): ServiceController<AlarmRingService> {
        val ring = Intent(context, AlarmRingService::class.java).apply {
            action = AlarmRingService.ACTION_RING
            putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
            putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, requestCode)
            putExtra(AlarmReceiver.EXTRA_MEDICATION_NAME, medicationName)
        }
        val controller = Robolectric.buildService(AlarmRingService::class.java, ring).create().startCommand(0, 1)
        services += controller
        assertTrue(AlarmRingService.isRinging(requestCode))
        return controller
    }

    /** A second alarm ringing through the same service. Stopping one of two also keeps these
     * tests clear of stopForeground(int), which only exists from API 24 — above the API 23 this
     * suite runs on. */
    private fun ringAlso(service: ServiceController<AlarmRingService>, requestCode: Int) {
        service.withIntent(
            Intent(context, AlarmRingService::class.java).apply {
                action = AlarmRingService.ACTION_RING
                putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
                putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, requestCode)
            },
        ).startCommand(0, 2)
        assertTrue(AlarmRingService.isRinging(requestCode))
    }

    private fun stopIntent(requestCode: Int) = Intent(context, AlarmRingService::class.java).apply {
        action = AlarmRingService.ACTION_STOP
        putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
    }

    private fun alarmScreen(requestCode: Int, medicationName: String): AlarmActivity {
        val intent = Intent(context, AlarmActivity::class.java).apply {
            putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
            putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, requestCode)
            putExtra(AlarmReceiver.EXTRA_MEDICATION_ID, 1)
            putExtra(AlarmReceiver.EXTRA_PROFILE_ID, 1)
            putExtra(AlarmReceiver.EXTRA_MEDICATION_NAME, medicationName)
        }
        return Robolectric.buildActivity(AlarmActivity::class.java, intent).create().start().resume().get()
    }

    private fun tapSnooze(screen: AlarmActivity) {
        findButton(screen.window.decorView) { it.startsWith("Snooze") }!!.performClick()
    }

    private fun assertSnoozeWasTheLastStep(screen: AlarmActivity) {
        assertTrue("the alert screen should be done after one snooze", screen.isFinishing)
        assertEquals(
            "and hand over to the app, not to another alarm",
            MainActivity::class.java.name,
            shadowOf(screen).nextStartedActivity?.component?.className,
        )
    }

    private fun pendingAlarmExists(requestCode: Int): Boolean {
        val operation = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, AlarmReceiver::class.java),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return false
        return shadowOf(alarmManager).scheduledAlarms.any { it.operation == operation }
    }

    private fun findButton(root: View, predicate: (String) -> Boolean): Button? {
        if (root is Button && predicate(root.text.toString())) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findButton(root.getChildAt(i), predicate)?.let { return it }
        }
        return null
    }

    private fun hasText(root: View, text: String): Boolean = when (root) {
        is TextView -> root.visibility == View.VISIBLE && root.text.toString().contains(text)
        is ViewGroup -> (0 until root.childCount).any { hasText(root.getChildAt(it), text) }
        else -> false
    }

    /** The dose time is loaded off the main thread, so give it a moment to land. */
    private fun waitForText(screen: AlarmActivity, text: String): String? {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (hasText(screen.window.decorView, text)) return text
            Thread.sleep(20)
        }
        return null
    }
}
