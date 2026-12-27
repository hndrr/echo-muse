@file:Suppress("DEPRECATION")

package dev.hndr.echomuse.audio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

// Some devices expose the SCO input only after a connection is requested.
internal inline fun headsetAvailable(scoInput: Boolean, canReadProfile: Boolean, profile: () -> Int?): Boolean =
    scoInput || (canReadProfile && runCatching { profile() == BluetoothAdapter.STATE_CONNECTED }.getOrDefault(false))

@SuppressLint("MissingPermission")
internal fun Context.hasHeadsetInput(scoInput: Boolean): Boolean {
    val canReadProfile = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    return headsetAvailable(scoInput, canReadProfile) {
        getSystemService(BluetoothManager::class.java)?.adapter?.getProfileConnectionState(BluetoothProfile.HEADSET)
    }
}

// The broadcast carries no state. Even a complete mute/unmute pair between
// reads must produce a muted sample before another frame can be accepted.
internal class MicrophoneMuteSignal {
    private val pending = AtomicBoolean()
    fun changed() = pending.set(true)
    fun poll(muted: () -> Boolean) = pending.getAndSet(false) || muted()
    fun discardFrame(muted: () -> Boolean): Boolean {
        if (muted()) changed()
        return pending.get()
    }
}

/** Single owner for AudioRecord, its route and our communication-device request. */
internal class AndroidMicrophone(
    private val context: Context,
    private val alarmAudio: AlarmAudioRoute,
    private val onStatus: (MicStatus) -> Unit,
) : Closeable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val route = MicrophoneRoute()
    private val capture = AndroidMic24kCapture()
    private var record: AudioRecord? = null
    private var requested = false
    private var ownsCommunicationMode = false
    private var preferredId = -1
    private var builtin: AudioDeviceInfo? = null
    private var headset: AudioDeviceInfo? = null
    private var connected = false
    private var playback = false
    private var refreshAt = 0L
    private var stalledAt = 0L
    private var filled = 0
    private var lastStatus = MicStatus()
    private var selectedAuto = false
    private var testing = false
    private var silentHeadset = false
    private var previouslyMuted = false
    private var lastRoutedId = -1
    private val signal = HeadsetSignal()
    private val privacySwitch = File("/sys/devices/platform/gpio-privacy/state")
        .takeIf { Build.DEVICE in setOf("athena", "cronos") && it.canRead() }

    @Volatile private var sco = false
    @Volatile private var changed = true
    private val muteSignal = MicrophoneMuteSignal()
    var generation = 0L
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> sco = intent.scoConnected()
                AudioManager.ACTION_MICROPHONE_MUTE_CHANGED -> muteSignal.changed()
            }
            changed = true
        }
    }

    private fun Intent.scoConnected() =
        getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) == AudioManager.SCO_AUDIO_STATE_CONNECTED

    init {
        val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED).apply {
            addAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED)
            addAction(AudioManager.ACTION_HEADSET_PLUG)
        }
        val initial = if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else context.registerReceiver(receiver, filter)
        if (initial?.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) sco = initial.scoConnected()
    }

    private fun muted(): Boolean {
        // The Echo privacy switch is separate from gain and digital silence on the selected input.
        if (runCatching { audio.isMicrophoneMute }.getOrDefault(true)) return true
        val switch = privacySwitch ?: return false
        return runCatching { switch.readText().trim() != "0" }.getOrDefault(true)
    }

    private fun refreshDevices(automatic: Boolean) {
        val inputs = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        builtin = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        headset = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        connected = automatic && context.hasHeadsetInput(headset != null)
        playback = automatic && audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    }

    private fun request(): Boolean {
        if (!alarmAudio.beginSco()) return false
        try {
            return requestDevice()
        } finally {
            if (!requested) alarmAudio.endSco()
        }
    }

    private fun requestDevice(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 31) {
            val device = audio.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
            requested = device != null && audio.setCommunicationDevice(device)
        } else if (audio.isBluetoothScoAvailableOffCall && audio.mode == AudioManager.MODE_NORMAL) {
            // On Android 11, opening SCO suspends A2DP. Without communication mode
            // assistant and media tracks keep writing to the suspended output.
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            ownsCommunicationMode = true
            audio.startBluetoothSco()
            requested = true
        }
        requested
    } catch (error: RuntimeException) {
        Log.w(TAG, "Bluetooth audio request unavailable", error)
        releaseRequest()
        false
    }

    private fun releaseRequest() {
        if (!requested && !ownsCommunicationMode) return
        val stop = requested
        requested = false
        signal.reset()
        if (stop) runCatching {
            if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice() else audio.stopBluetoothSco()
        }.onFailure { Log.w(TAG, "Could not release microphone route", it) }
        if (ownsCommunicationMode) {
            ownsCommunicationMode = false
            // MODE_NORMAL releases our own mode request in AudioService.
            runCatching { audio.mode = AudioManager.MODE_NORMAL }
                .onFailure { Log.w(TAG, "Could not restore audio mode", it) }
        }
        alarmAudio.endSco()
    }

    private fun status(status: MicStatus) {
        val value = status.copy(
            muted = status.muted || route.gate.silentBuiltIn,
            switchUnavailable = privacySwitch == null,
        )
        if (value == lastStatus) return
        lastStatus = value
        Log.i(TAG, "Mic route=$value")
        onStatus(value)
    }

    private fun closeRecord() {
        val old = record ?: return
        record = null
        filled = 0
        preferredId = -1
        lastRoutedId = -1
        generation++
        runCatching { old.stop() }
        old.release()
    }

    // Poll the device inventory only when needed. A non-blocking read keeps disconnection,
    // privacy and permission events responsive even when an audio HAL stops supplying data.
    suspend fun read(automatic: Boolean, frame: ShortArray, checkHeadset: Boolean = false): Boolean {
        if (testing != checkHeadset) {
            testing = checkHeadset
            if (testing) route.retry()
            changed = true
        }
        val now = SystemClock.elapsedRealtime()
        val mute = muteSignal.poll(::muted)
        if (mute != previouslyMuted) {
            previouslyMuted = mute
            closeRecord()
            changed = true
        }
        if (changed || selectedAuto != automatic || now >= refreshAt) {
            changed = false
            selectedAuto = automatic
            refreshAt = now + if (automatic) 450 else 3000
            refreshDevices(automatic)
        }
        val ready = requested && if (Build.VERSION.SDK_INT >= 31) {
            runCatching { audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }.getOrDefault(false)
        } else sco && audio.isBluetoothScoOn
        val routed = record?.routedDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        // Android can deny capture to a background service even with RECORD_AUDIO
        // granted. Don't open a virtual call until startRecording has succeeded.
        val recording = record?.recordingState == AudioRecord.RECORDSTATE_RECORDING
        val action = route.update(
            now, automatic, connected, mute, ready, routed, recording,
            alarmPlaying = alarmAudio.active, switchUnavailable = privacySwitch == null,
        )
        when (action) {
            RouteAction.REQUEST -> if (!request()) route.fail(now)
            RouteAction.RELEASE -> releaseRequest()
            RouteAction.KEEP -> Unit
        }
        if (!route.failed) silentHeadset = false
        if (mute) {
            status(MicStatus(muted = true))
            delay(80)
            return false
        }

        val target = if (ready && route.requested) headset else builtin
        val rec = record ?: capture.openRecord().also {
            record = it
            stalledAt = now
        }
        val targetId = target?.id ?: 0
        if (preferredId != targetId) {
            if (target != null || preferredId != -1) rec.preferredDevice = target
            preferredId = targetId
            filled = 0
            generation++
            stalledAt = now
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) rec.startRecording()
        val device = rec.routedDevice
        val input = if (device == null) MicInput.NONE else when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> MicInput.BUILT_IN
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> if (ready && route.requested) MicInput.HEADSET else MicInput.NONE
            else -> MicInput.OTHER
        }
        if ((device?.id ?: -1) != lastRoutedId) {
            // Switching the audio HAL on athena can block for ~3 seconds before
            // the new input even becomes available. Time stalls on that input only.
            signal.reset()
            lastRoutedId = device?.id ?: -1
            stalledAt = now
            generation++
            filled = 0
        }
        val current = MicStatus(
            input, route.connecting, route.failed || (!connected && playback),
            silentHeadset = silentHeadset,
        )
        val n = rec.read(frame, filled, frame.size - filled, AudioRecord.READ_NON_BLOCKING)
        if (n < 0 || (n == 0 || input == MicInput.NONE) && now - stalledAt > 4500L) {
            Log.w(TAG, "Input stalled: route=$input read=$n")
            if (route.requested) {
                route.fail(now)
                releaseRequest()
            }
            closeRecord()
            status(MicStatus(unavailable = route.failed))
            delay(100)
            return false
        }
        filled += n
        if (filled < frame.size) {
            delay(10)
            return false
        }
        filled = 0
        if (muteSignal.discardFrame(::muted) || rec.routedDevice?.id != device?.id) return false
        if (input != MicInput.NONE) stalledAt = now
        val zero = AndroidMic24kCapture.isPureDigitalSilence(frame, frame.size)
        if (input == MicInput.HEADSET) {
            when (signal.check(now, zero || HeadsetSignal.idlePattern(frame))) {
                HeadsetSignal.Result.WAITING -> {
                    status(MicStatus(connecting = true))
                    return false
                }
                HeadsetSignal.Result.UNAVAILABLE -> {
                    Log.w(TAG, "SCO opened without an audio signal")
                    silentHeadset = true
                    route.fail(now, silent = true)
                    releaseRequest()
                    status(MicStatus(unavailable = true))
                    return false
                }
                HeadsetSignal.Result.LIVE -> Unit
            }
        }
        val accepted = route.gate.accept(now, current, zero)
        status(current)
        return accepted
    }

    override fun close() {
        closeRecord()
        releaseRequest()
        context.unregisterReceiver(receiver)
    }

    private companion object { const val TAG = "EchoMic" }
}
