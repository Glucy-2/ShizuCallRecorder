/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.callDetection.audioMode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.kitsumed.shizucallrecorder.IShellService
import com.kitsumed.shizucallrecorder.MainActivity
import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.data.call.RawCallData
import com.kitsumed.shizucallrecorder.integrations.shizuku.ShizukuConnectionManager
import com.kitsumed.shizucallrecorder.services.RecordingDecisionEngine
import com.kitsumed.shizucallrecorder.services.recording.RecordingNotificationHelper
import com.kitsumed.shizucallrecorder.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Detects VoIP calls of apps that do not go through Android Telecom (e.g. QQ, WeChat) by watching the system audio mode.
 *
 * A VoIP call switches the audio mode to [AudioManager.MODE_IN_COMMUNICATION] for its whole duration, and an incoming
 * one first rings in [AudioManager.MODE_RINGTONE]. The mode itself does not tell which app set it, so the app is resolved
 * through the shell process ([IShellService.getActiveVoiceCommunicationPackages]) and checked against
 * [AppPreferences.getAudioModePackages].
 *
 * Audio mode changes are not broadcast, so this listener has to live in a foreground service. It is started and stopped by
 * [com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionOrchestrator] and after boot by [AudioModeBootReceiver].
 */
class AudioModeMonitorService : Service() {

    companion object {
        private const val CHANNEL_ID = "call_detection_audio_mode"
        private const val NOTIFICATION_ID = 10

        /** Grace period before ending a session, the mode briefly flips to RINGTONE/NORMAL while some apps tear a call down. */
        private val END_DEBOUNCE = 1500.milliseconds
        /** Apps switch the mode slightly before creating their voice player and recorder. */
        private val CALLER_LOOKUP_TIMEOUT = 3.seconds
        private val CALLER_LOOKUP_INTERVAL = 200.milliseconds

        fun start(context: Context) {
            context.startForegroundService(Intent(context, AudioModeMonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AudioModeMonitorService::class.java))
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var audioManager: AudioManager
    private lateinit var preferences: AppPreferences
    private lateinit var shizukuManager: ShizukuConnectionManager
    private var shellService: IShellService? = null

    /** An incoming call rings (MODE_RINGTONE) before entering MODE_IN_COMMUNICATION, an outgoing one does not. */
    private var ringingSeen = false
    private var detectionJob: Job? = null
    private var endJob: Job? = null
    /** True once the decision pipeline was fired for the current communication session. */
    private var sessionStarted = false
    /** True when the current communication session belongs to an app that is not allowed, so it is not looked up again. */
    private var sessionIgnored = false

    private val modeListener = AudioManager.OnModeChangedListener { mode -> onModeChanged(mode) }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        preferences = AppPreferences(this)
        shizukuManager = ShizukuConnectionManager(this) { shellService = null }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)

        audioManager.addOnModeChangedListener(mainExecutor, modeListener)
        // The listener only reports changes; the service may be (re)started in the middle of a call.
        onModeChanged(audioManager.mode)
        AppLogger.i( "Audio mode monitor started")
    }

    // Restarted by the OS if its process is killed, the listener must stay alive.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        audioManager.removeOnModeChangedListener(modeListener)
        serviceScope.cancel()
        if (sessionStarted) {
            RecordingDecisionEngine.getInstance(this).endRecordingSession()
        }
        shizukuManager.unbind()
        AppLogger.i( "Audio mode monitor stopped")
        super.onDestroy()
    }

    private fun onModeChanged(mode: Int) {
        AppLogger.d( "Audio mode changed to $mode (sessionStarted=$sessionStarted, sessionIgnored=$sessionIgnored, ringingSeen=$ringingSeen)")
        when (mode) {
            AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_COMMUNICATION_REDIRECT -> {
                endJob?.cancel()
                endJob = null
                if (!sessionStarted && !sessionIgnored && detectionJob?.isActive != true) {
                    val direction = if (ringingSeen) CallDirection.INCOMING else CallDirection.OUTGOING
                    detectionJob = serviceScope.launch { detectCall(direction) }
                }
            }
            AudioManager.MODE_RINGTONE -> {
                if (sessionStarted || sessionIgnored) scheduleSessionEnd() else ringingSeen = true
            }
            // MODE_NORMAL, or MODE_IN_CALL for a carrier call which is not ours to handle.
            else -> scheduleSessionEnd()
        }
    }

    private fun scheduleSessionEnd() {
        if (endJob?.isActive == true) return
        endJob = serviceScope.launch {
            delay(END_DEBOUNCE)
            detectionJob?.cancel()
            if (sessionStarted) {
                AppLogger.i( "Communication session ended, stopping recording")
                RecordingDecisionEngine.getInstance(this@AudioModeMonitorService).endRecordingSession()
            }
            sessionStarted = false
            sessionIgnored = false
            ringingSeen = false
        }
    }

    private suspend fun detectCall(direction: CallDirection) {
        try {
            val packageName = resolveCallingPackage(preferences.getAudioModePackages())
            if (packageName == null) {
                sessionIgnored = true
                return
            }
            AppLogger.i( "Voice communication started by $packageName ($direction), firing the decision pipeline")
            val rawCallData = RawCallData(
                rawPhoneNumber = "",
                direction = direction,
                packageName = packageName,
                isCallAudioVoIpBased = true,
                supportsNumberFilters = false,
            )
            sessionStarted = RecordingDecisionEngine.getInstance(this).executeDecisionPipeline(rawCallData)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Shizuku not running, permission missing, or the shell process died (the proxy is then dead too).
            AppLogger.e( "Could not resolve the app holding voice communication audio", e)
            shellService = null
            sessionIgnored = true
            RecordingNotificationHelper(this).apply {
                createNotificationChannels()
                showErrorNotification(getString(R.string.recording_shizuku_not_started) + "\nLocalized: " + e.localizedMessage)
            }
        }
    }

    /**
     * Polls the shell process until an allowed app holds voice-communication audio.
     * @return The allowed package, or null if none showed up within [CALLER_LOOKUP_TIMEOUT].
     */
    private suspend fun resolveCallingPackage(allowedPackages: Set<String>): String? {
        val service = shellService ?: shizukuManager.getShellService().also { shellService = it }
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val holders = service.activeVoiceCommunicationPackages
            holders.firstOrNull { it in allowedPackages }?.let { return it }
            if (start.elapsedNow() >= CALLER_LOOKUP_TIMEOUT) {
                AppLogger.i( "No allowed app holds voice communication audio (holders: ${holders.joinToString()}), ignoring this session")
                return null
            }
            delay(CALLER_LOOKUP_INTERVAL)
        }
    }

    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.audio_mode_monitor_channel_name), NotificationManager.IMPORTANCE_MIN)
        )
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.audio_mode_monitor_notification_title))
            .setContentText(getString(R.string.audio_mode_monitor_notification_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }
}
