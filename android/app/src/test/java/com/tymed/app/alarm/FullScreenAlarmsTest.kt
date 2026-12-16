package com.tymed.app.alarm

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/** Robolectric has no switch for the Android 14+ full-screen notification permission. */
@Implements(NotificationManager::class)
class ShadowFullScreenIntentNotificationManager : ShadowNotificationManager() {
    @Implementation(minSdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    protected fun canUseFullScreenIntent(): Boolean = allowed

    companion object {
        var allowed = true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE], shadows = [ShadowFullScreenIntentNotificationManager::class])
class FullScreenAlarmsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val thisApp get() = Uri.fromParts("package", context.packageName, null)

    @After
    fun tearDown() {
        ShadowFullScreenIntentNotificationManager.allowed = true
    }

    @Test
    fun `on Android 14 and later it follows the user's full-screen notification switch`() {
        ShadowFullScreenIntentNotificationManager.allowed = false
        assertFalse(canShowFullScreenAlarms(context))

        ShadowFullScreenIntentNotificationManager.allowed = true
        assertTrue(canShowFullScreenAlarms(context))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun `before Android 14 there is no switch, so alarms can always take over the screen`() {
        // Must not touch canUseFullScreenIntent() at all here — it doesn't exist before API 34.
        assertTrue(canShowFullScreenAlarms(context))
    }

    @Test
    fun `turning it on opens TyMed's own full-screen notifications switch`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        openFullScreenAlarmSettings(activity)

        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, opened.action)
        assertEquals(thisApp, opened.data)
    }

    @Test
    fun `falls back to the app's settings page on a device without that switch`() {
        // Only the app details page resolves; the full-screen page doesn't exist on this device.
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, thisApp),
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = "com.android.settings"
                    name = "AppDetails"
                }
            },
        )
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        // Make starting an activity nothing resolves throw, as on a real device.
        shadowOf(context as Application).checkActivities(true)

        openFullScreenAlarmSettings(activity)

        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals(thisApp, opened.data)
    }
}
