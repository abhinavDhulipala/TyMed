package com.tymed.app.alarm

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.lifecycle.lifecycleScope
import com.tymed.app.MainActivity
import com.tymed.app.TymedApplication
import com.tymed.app.data.entity.DoseStatus
import com.tymed.app.observability.captureException
import com.tymed.app.util.formatTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Native full-screen takeover shown while an alarm rings — launched via the ring service's
 * full-screen-intent notification, so it reliably appears even over a locked screen. Only
 * Taken/Snooze can dismiss it (back button is disabled), matching a real alarm clock rather than
 * a normal dismissible notification.
 *
 * The Thyme mascot counts the ring down from a full 5:00 to 0:00, swaying gently the whole time
 * while its smile eases into a frown as the countdown progresses. Ringing past 5 minutes just
 * holds at the full-frown state rather than going idle.
 */
class AlarmActivity : ComponentActivity() {
    private var requestCode = -1
    private var scheduleId = -1
    private var medicationId = -1
    private var profileId = -1

    private val tickHandler = Handler(Looper.getMainLooper())
    private var ringingSinceMillis = 0L
    private var remainingLabel: TextView? = null
    private var mascotView: MascotView? = null

    /** The settings-configured follow-up minutes is folded into the offered options (and
     * pre-selected) so the alert screen's choice defaults to Settings, but can be overridden
     * per-alert without changing that stored default. */
    private var snoozeOptions: List<Int> = DEFAULT_SNOOZE_OPTIONS_MINUTES
    private var selectedSnoozeMinutes = DEFAULT_SNOOZE_OPTIONS_MINUTES.first()
    private var snoozeButton: Button? = null
    private val snoozeChipButtons = mutableListOf<Pair<Int, Button>>()

    private val tickRunnable = object : Runnable {
        override fun run() {
            val elapsed = System.currentTimeMillis() - ringingSinceMillis
            val remaining = (COUNTDOWN_MILLIS - elapsed).coerceAtLeast(0)
            remainingLabel?.text = formatRemaining(remaining)
            mascotView?.progress = elapsed.toFloat() / COUNTDOWN_MILLIS
            tickHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Consumes back presses/gestures without finishing the activity — only Taken/Snooze can
        // dismiss it, matching a real alarm clock. onBackPressedDispatcher (not overriding the
        // deprecated onBackPressed()) is what actually intercepts predictive back gestures too.
        onBackPressedDispatcher.addCallback(this) {}

        showOverLockScreen()
        loadFromIntent(intent)
        tickHandler.post(tickRunnable)
    }

    /** This activity is `launchMode="singleTop"`: if a second alarm's full-screen intent fires
     * while this one is already on screen (e.g. a different profile's dose due the same minute),
     * Android reuses this instance and delivers the new intent here instead of creating another.
     * Without this override the screen would keep showing the *first* alarm — re-parsing the
     * extras makes it show whichever alarm most recently interrupted. The one it was showing
     * isn't lost: [AlarmRingService] keeps it ringing under its own notification independently. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        loadFromIntent(intent)
    }

    /** [chained] is true when this screen moves straight on to another ringing alarm after the
     * user resolved the one it was showing — see [proceedAfterResolving]. */
    private fun loadFromIntent(intent: Intent, chained: Boolean = false) {
        requestCode = intent.getIntExtra(AlarmReceiver.EXTRA_REQUEST_CODE, -1)
        scheduleId = intent.getIntExtra(AlarmReceiver.EXTRA_SCHEDULE_ID, -1)
        medicationId = intent.getIntExtra(AlarmReceiver.EXTRA_MEDICATION_ID, -1)
        profileId = intent.getIntExtra(AlarmReceiver.EXTRA_PROFILE_ID, -1)
        val medicationName = intent.getStringExtra(AlarmReceiver.EXTRA_MEDICATION_NAME) ?: "your medication"
        val dosage = intent.getStringExtra(AlarmReceiver.EXTRA_DOSAGE)
        ringingSinceMillis = intent.getLongExtra(AlarmReceiver.EXTRA_RINGING_SINCE_MILLIS, -1L)
            .takeIf { it > 0 } ?: System.currentTimeMillis()

        val configuredMinutes = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(prefKeyFollowUpMinutes(profileId), DEFAULT_SNOOZE_OPTIONS_MINUTES.first())
        snoozeOptions = (listOf(configuredMinutes) + DEFAULT_SNOOZE_OPTIONS_MINUTES).distinct().sorted()
        selectedSnoozeMinutes = configuredMinutes

        setContentView(buildLayout(medicationName, dosage, chained))
    }

    override fun onDestroy() {
        tickHandler.removeCallbacks(tickRunnable)
        super.onDestroy()
    }

    private fun formatRemaining(millis: Long): String {
        val totalSeconds = (millis / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            keyguardManager.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun buildLayout(medicationName: String, dosage: String?, chained: Boolean): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(BACKGROUND_GREEN))
            setPadding(64, 64, 64, 64)
        }

        if (chained) root.addView(anotherDoseBanner())

        root.addView(
            MascotView(this).apply {
                val size = (200 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    gravity = Gravity.CENTER
                }
            }.also { mascotView = it },
        )

        root.addView(
            TextView(this).apply {
                text = "Time for $medicationName"
                setTextColor(Color.WHITE)
                textSize = 28f
                gravity = Gravity.CENTER
                setPadding(0, 32, 0, 0)
            },
        )

        if (!dosage.isNullOrBlank()) {
            root.addView(
                TextView(this).apply {
                    text = dosage
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    gravity = Gravity.CENTER
                    setPadding(0, 24, 0, 0)
                },
            )
        }

        root.addView(
            TextView(this).apply {
                setTextColor(Color.WHITE)
                alpha = 0.85f
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(0, 16, 0, 0)
                visibility = View.GONE
            }.also(::showDoseTime),
        )

        remainingLabel = TextView(this).apply {
            text = formatRemaining(COUNTDOWN_MILLIS)
            setTextColor(Color.WHITE)
            alpha = 0.85f
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 0)
        }
        root.addView(remainingLabel)

        root.addView(
            TextView(this).apply {
                text = "Snooze for"
                setTextColor(Color.WHITE)
                alpha = 0.85f
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(0, 40, 0, 0)
            },
        )
        root.addView(buildSnoozeChipRow())

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 96, 0, 0)
        }

        buttonRow.addView(pillButton("Taken", primary = true).apply { setOnClickListener { onTaken() } })
        buttonRow.addView(
            pillButton(snoozeButtonLabel(), primary = false).apply {
                layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                    marginStart = (20 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener { onSnooze() }
            }.also { snoozeButton = it },
        )

        root.addView(buttonRow)
        return root
    }

    private fun snoozeButtonLabel() = "Snooze ${selectedSnoozeMinutes}m"

    /** Shown when this screen moves straight on to a second ringing alarm, so it can't be mistaken
     * for the one just resolved coming back. */
    private fun anotherDoseBanner(): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = ANOTHER_DOSE_LABEL
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            setTextColor(Color.parseColor(BACKGROUND_GREEN))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                setColor(Color.parseColor("#FFF9EF"))
            }
            val hPad = (16 * density).toInt()
            val vPad = (8 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER
                bottomMargin = (24 * density).toInt()
            }
        }
    }

    /** Which of the medication's doses this is ("9:10 PM dose"): with more than one a day, the
     * name alone doesn't say whether it's the morning's or the evening's. Looked up from the
     * schedule rather than carried on the alarm, so snooze follow-ups and alarms armed by older
     * versions get it too. Best-effort — [label] just stays hidden if it can't be loaded. */
    private fun showDoseTime(label: TextView) {
        val scheduleId = scheduleId.toLong()
        val profileId = profileId.toLong()
        if (scheduleId < 0) return
        val container = (application as TymedApplication).container
        lifecycleScope.launch {
            try {
                val schedule = container.scheduleRepository.getScheduleWithMedication(scheduleId) ?: return@launch
                val use24Hour = container.settingsRepository.getUse24HourFormat(profileId)
                label.text = "${formatTime(schedule.schedule.timeOfDay, use24Hour)} dose"
                label.visibility = View.VISIBLE
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                captureException(error)
            }
        }
    }

    /** A row of tappable duration chips so the snooze length can be chosen per-alert, right on
     * the alert screen, instead of only ever using the fixed value from Settings. */
    private fun buildSnoozeChipRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 0)
        }
        snoozeChipButtons.clear()
        snoozeOptions.forEachIndexed { index, minutes ->
            val chip = snoozeChip(minutes).apply {
                if (index > 0) {
                    layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                        marginStart = (12 * resources.displayMetrics.density).toInt()
                    }
                }
                setOnClickListener {
                    selectedSnoozeMinutes = minutes
                    updateSnoozeChipStyles()
                    snoozeButton?.text = snoozeButtonLabel()
                }
            }
            snoozeChipButtons.add(minutes to chip)
            row.addView(chip)
        }
        updateSnoozeChipStyles()
        return row
    }

    private fun snoozeChip(minutes: Int): Button {
        val density = resources.displayMetrics.density
        return Button(this).apply {
            text = "${minutes}m"
            typeface = Typeface.DEFAULT_BOLD
            textSize = 13f
            stateListAnimator = null
            val hPad = (18 * density).toInt()
            val vPad = (10 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private fun updateSnoozeChipStyles() {
        val density = resources.displayMetrics.density
        val corner = 18f * density
        snoozeChipButtons.forEach { (minutes, button) ->
            val selected = minutes == selectedSnoozeMinutes
            val fill = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = corner
                if (selected) {
                    setColor(Color.parseColor("#FFF9EF"))
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke((1.5f * density).toInt(), Color.parseColor("#88FFFFFF"))
                }
            }
            val rippleColor = if (selected) Color.parseColor("#332E4A32") else Color.parseColor("#33FFFFFF")
            button.background = RippleDrawable(ColorStateList.valueOf(rippleColor), fill, null)
            button.setTextColor(if (selected) Color.parseColor(BACKGROUND_GREEN) else Color.WHITE)
        }
    }

    /**
     * A rounded pill button in place of the stock gray Material button, which read as a
     * placeholder rather than a finished screen. Taken is a solid cream fill (the confident,
     * "done" action); Snooze is a ghost outline (present but visually secondary).
     */
    private fun pillButton(label: String, primary: Boolean): Button {
        val density = resources.displayMetrics.density
        val corner = 28f * density
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = corner
            if (primary) {
                setColor(Color.parseColor("#FFF9EF"))
            } else {
                setColor(Color.TRANSPARENT)
                setStroke((1.5f * density).toInt(), Color.WHITE)
            }
        }
        val rippleColor = if (primary) Color.parseColor("#332E4A32") else Color.parseColor("#33FFFFFF")
        return Button(this).apply {
            text = label
            typeface = Typeface.DEFAULT_BOLD
            textSize = 16f
            setTextColor(if (primary) Color.parseColor(BACKGROUND_GREEN) else Color.WHITE)
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), fill, null)
            stateListAnimator = null
            val hPad = (30 * density).toInt()
            val vPad = (16 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private fun onTaken() {
        dismissRingingState()
        cancelSnoozeChain()
        markTakenThenOpenApp()
    }

    private fun onSnooze() {
        dismissRingingState()
        armSnooze()
        proceedAfterResolving()
    }

    /** Stops this screen's own alarm — sound, notification and tracker entry, synchronously —
     * through the same [stopRingingAlarm] every other resolve path uses. Scoped to [requestCode]
     * only: a different alarm (e.g. another profile's dose) may still be legitimately ringing and
     * must be left alone. */
    private fun dismissRingingState() {
        stopRingingAlarm(this, requestCode)
    }

    /** After resolving the alarm on screen: if another alarm is still ringing (e.g. a different
     * profile's dose that fired around the same time and reused this singleTop instance via
     * [onNewIntent] for the newer one), show it next instead of leaving it only reachable by
     * digging into the notification shade. Otherwise open the app as usual.
     *
     * The next alarm is shown in place, not via startActivity(): this activity is singleTop, so
     * that intent would be delivered straight back to this same instance through [onNewIntent]
     * — and then the finish() meant for the resolved alarm would close the next one too.
     *
     * Only an alarm that's genuinely still ringing counts ([stillRingingAlarms]): moving on to one
     * that was already dealt with is how one snooze turned into two, and how "Taken" landed on a
     * dose that wasn't due yet. */
    private fun proceedAfterResolving() {
        val next = stillRingingAlarms(this).firstOrNull { it.requestCode != requestCode }
        if (next != null) {
            val nextIntent = ringingAlarmIntent(this, next)
            setIntent(nextIntent)
            loadFromIntent(nextIntent, chained = true)
            return
        }
        openApp()
        finish()
    }

    private fun cancelSnoozeChain() {
        cancelAlarm(this, scheduleId + SNOOZE_REQUEST_CODE_OFFSET)
    }

    private fun armSnooze() {
        val triggerAt = System.currentTimeMillis() + selectedSnoozeMinutes * 60_000L
        // Always keyed off the schedule's own id — not this screen's requestCode — so a second
        // (or third...) snooze reuses the same request code instead of compounding into a new
        // one each time. Compounding would mean cancelDoseReminders' fixed
        // scheduleId + SNOOZE_REQUEST_CODE_OFFSET could no longer find the pending alarm once
        // snoozed more than once, leaving it armed even after Taken is pressed.
        val snoozeRequestCode = scheduleId + SNOOZE_REQUEST_CODE_OFFSET

        val medicationName = intent.getStringExtra(AlarmReceiver.EXTRA_MEDICATION_NAME) ?: "your medication"
        val dosage = intent.getStringExtra(AlarmReceiver.EXTRA_DOSAGE)

        armAlarm(
            this,
            AlarmSchedule(
                triggerAtMillis = triggerAt,
                requestCode = snoozeRequestCode,
                scheduleId = scheduleId,
                medicationId = medicationId,
                profileId = profileId,
                medicationName = medicationName,
                dosage = dosage,
                isPrimary = false,
                hour = 0,
                minute = 0,
                recurrenceType = "daily",
                daysOfWeek = "",
                startDate = "",
                endDate = "",
            ),
        )
    }

    /** No more deep link back into a JS runtime — there is no JS runtime. Marks the dose
     * directly against the Room database in-process, then proceeds (see
     * [proceedAfterResolving]). Wrapped so a failure here never leaves the user stuck on a
     * ringing-adjacent blank screen. */
    private fun markTakenThenOpenApp() {
        val container = (application as TymedApplication).container
        lifecycleScope.launch {
            try {
                val log = container.intakeLogRepository.findOrCreateTodayLogForSchedule(scheduleId.toLong())
                container.doseActions.markDose(log.id, DoseStatus.TAKEN)
            } catch (error: Exception) {
                captureException(error)
            } finally {
                proceedAfterResolving()
            }
        }
    }

    /** Switches the app's active profile to whichever profile owns this alarm before showing it
     * again — otherwise a dose/medication belonging to a profile other than the one currently
     * selected in the UI would look like it vanished. A no-op if profileId wasn't carried on the
     * intent (e.g. an alarm armed before this field existed, surviving a reboot). */
    private fun openApp() {
        if (profileId >= 0) {
            (application as TymedApplication).container.activeProfile.switchTo(profileId.toLong())
        }
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(launchIntent)
    }

    companion object {
        private const val COUNTDOWN_MILLIS = 5 * 60 * 1000L
        // Keep in sync with @color/alarm_background (the alarm theme's status/navigation bars).
        private const val BACKGROUND_GREEN = "#1F3325"
        private val DEFAULT_SNOOZE_OPTIONS_MINUTES = listOf(5, 10, 15, 30)
        const val ANOTHER_DOSE_LABEL = "Another dose is also due"
    }
}
