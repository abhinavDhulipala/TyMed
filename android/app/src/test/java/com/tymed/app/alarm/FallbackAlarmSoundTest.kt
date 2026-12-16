package com.tymed.app.alarm

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.tymed.app.data.entity.RecurrenceType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * When the OS won't start the ring service, the fallback notification is the only thing left to
 * alert anyone, so it has to make the alarm's noise itself. It used to go out on the ring
 * service's channel, which is silent on purpose (the service plays the sound), so an alarm on that
 * path made no sound and didn't vibrate.
 *
 * Runs on API 34 rather than this suite's default API 23: from Android 8 on, the notification
 * channel is what decides whether a notification makes any sound, and channels don't exist on 23.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class FallbackAlarmSoundTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test
    fun `the fallback notification rings and vibrates on the alarm stream, and keeps going until resolved`() {
        postFallbackAlarmNotification(context, 7, 7, 1, 1, "Rimadyl", "75mg", System.currentTimeMillis())

        val notification = postedNotification(7)
        assertEquals(ALARM_FALLBACK_CHANNEL_ID, notification.channelId)
        assertEquals(Notification.CATEGORY_ALARM, notification.category)
        assertTrue("it should repeat, not chime once", notification.flags and Notification.FLAG_INSISTENT != 0)

        val channel = notificationManager.getNotificationChannel(ALARM_FALLBACK_CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(Settings.System.DEFAULT_ALARM_ALERT_URI, channel.sound)
        assertEquals(AudioAttributes.USAGE_ALARM, channel.audioAttributes.usage)
        assertTrue(channel.shouldVibrate())
        assertArrayEquals(ALARM_VIBRATION_PATTERN, channel.vibrationPattern)
    }

    @Test
    fun `the ring service's own notification stays silent so the alarm doesn't sound twice`() {
        ensureAlarmChannel(context)

        val notification = buildAlarmNotification(context, 7, 7, 1, 1, "Rimadyl", "75mg", System.currentTimeMillis())

        assertEquals(ALARM_CHANNEL_ID, notification.channelId)
        assertEquals(0, notification.flags and Notification.FLAG_INSISTENT)
        val channel = notificationManager.getNotificationChannel(ALARM_CHANNEL_ID)
        assertNull(channel.sound)
        assertTrue(!channel.shouldVibrate())
    }

    @Test
    fun `when the OS refuses the ring service, the alarm still makes noise`() {
        val refusesForegroundServices = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("not allowed to start a foreground service from the background")
        }

        AlarmReceiver().onReceive(refusesForegroundServices, dueAlarm(requestCode = 9))

        val notification = postedNotification(9)
        assertEquals(ALARM_FALLBACK_CHANNEL_ID, notification.channelId)
        assertEquals(Settings.System.DEFAULT_ALARM_ALERT_URI, notificationManager.getNotificationChannel(notification.channelId).sound)
        RingingAlarmTracker.clear(9)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M]) // No channels: the notification has to carry the sound itself.
    fun `before Android 8 the fallback notification carries its own alarm sound and vibration`() {
        postFallbackAlarmNotification(context, 7, 7, 1, 1, "Rimadyl", "75mg", System.currentTimeMillis())

        val notification = postedNotification(7)
        @Suppress("DEPRECATION")
        assertEquals(Settings.System.DEFAULT_ALARM_ALERT_URI, notification.sound)
        assertEquals(AudioAttributes.USAGE_ALARM, notification.audioAttributes.usage)
        @Suppress("DEPRECATION")
        assertArrayEquals(ALARM_VIBRATION_PATTERN, notification.vibrate)
        assertTrue(notification.flags and Notification.FLAG_INSISTENT != 0)
    }

    private fun postedNotification(id: Int): Notification =
        shadowOf(notificationManager).getNotification(id) ?: error("no notification posted with id $id")

    private fun dueAlarm(requestCode: Int) = Intent(context, AlarmReceiver::class.java).apply {
        putExtra(AlarmReceiver.EXTRA_REQUEST_CODE, requestCode)
        putExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, requestCode)
        putExtra(AlarmReceiver.EXTRA_MEDICATION_ID, 1)
        putExtra(AlarmReceiver.EXTRA_PROFILE_ID, 1)
        putExtra(AlarmReceiver.EXTRA_MEDICATION_NAME, "Rimadyl")
        putExtra(AlarmReceiver.EXTRA_IS_PRIMARY, true)
        putExtra(AlarmReceiver.EXTRA_HOUR, 21)
        putExtra(AlarmReceiver.EXTRA_MINUTE, 10)
        putExtra(AlarmReceiver.EXTRA_RECURRENCE_TYPE, RecurrenceType.DAILY)
        putExtra(AlarmReceiver.EXTRA_DAYS_OF_WEEK, "")
        putExtra(AlarmReceiver.EXTRA_START_DATE, "")
        putExtra(AlarmReceiver.EXTRA_END_DATE, "")
    }
}
