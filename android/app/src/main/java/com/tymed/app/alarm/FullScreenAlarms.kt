package com.tymed.app.alarm

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/** Whether a ringing alarm can take over the screen — [AlarmActivity] over the lock screen, through
 * the alarm notification's full-screen intent. Without it Android shows the alarm only as a
 * notification: it still sounds, but nothing fills the screen, so it's easy to miss. From Android
 * 14 this is a per-app switch the user (or Play policy) can turn off; before that, declaring
 * USE_FULL_SCREEN_INTENT in the manifest is enough. */
fun canShowFullScreenAlarms(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
    val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    return notificationManager.canUseFullScreenIntent()
}

/** Opens TyMed's own "full-screen notifications" switch in system settings, or the app's settings
 * page where that switch doesn't exist (before Android 14, or a device whose settings app lacks
 * that page). Expects an Activity [context], so no new task is needed. */
fun openFullScreenAlarmSettings(context: Context) {
    val thisApp = Uri.fromParts("package", context.packageName, null)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, thisApp))
            return
        } catch (error: ActivityNotFoundException) {
            // Fall through to the app's settings page.
        }
    }
    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, thisApp))
}
