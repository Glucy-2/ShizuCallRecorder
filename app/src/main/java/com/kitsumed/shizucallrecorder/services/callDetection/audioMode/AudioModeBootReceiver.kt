/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.callDetection.audioMode

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts [AudioModeMonitorService] after a reboot or an app update.
 *
 * Only enabled by [com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionOrchestrator]
 * while [com.kitsumed.shizucallrecorder.services.callDetection.CallDetectionMode.AudioMode] is selected.
 * These broadcasts allow starting a foreground service from the background.
 */
class AudioModeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AudioModeMonitorService.start(context)
    }
}
