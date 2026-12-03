/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.shell

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import com.kitsumed.shizucallrecorder.services.shell.utils.FakeContext

/**
 * Finds which apps currently hold voice-communication audio.
 *
 * Android has no API exposing the owner of the audio mode, but a VoIP app in a call always has a
 * [AudioAttributes.USAGE_VOICE_COMMUNICATION] player and/or a [MediaRecorder.AudioSource.VOICE_COMMUNICATION] recorder.
 * The client UID of these configurations is anonymized for apps, it is only filled for callers holding
 * MODIFY_AUDIO_ROUTING, which is why this runs inside the shell process.
 */
class VoiceCommunicationInspector {

    private val audioManager: AudioManager by lazy {
        FakeContext.get().getSystemService(AudioManager::class.java)
    }

    // getClientUid() is a @SystemApi on both classes, not part of the public SDK we compile against.
    private val playbackClientUid by lazy { AudioPlaybackConfiguration::class.java.getMethod("getClientUid") }
    private val recordingClientUid by lazy { AudioRecordingConfiguration::class.java.getMethod("getClientUid") }

    /**
     * @return The package names owning an active voice-communication player or recorder, without duplicates.
     */
    fun getActivePackages(): Array<String> {
        val uids = LinkedHashSet<Int>()
        audioManager.activePlaybackConfigurations
            .filter { it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION }
            .mapTo(uids) { playbackClientUid.invoke(it) as Int }
        audioManager.activeRecordingConfigurations
            .filter { it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION }
            .mapTo(uids) { recordingClientUid.invoke(it) as Int }

        val packageManager = FakeContext.get().packageManager
        return uids
            .filter { it >= 0 } // -1 means the configuration was anonymized
            .flatMap { packageManager.getPackagesForUid(it)?.asList().orEmpty() }
            .distinct()
            .toTypedArray()
    }
}
