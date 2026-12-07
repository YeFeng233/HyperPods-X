package com.hyper.podsrx.device

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.UiText
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.i18n.text
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject

enum class SpatialMode { OFF, FIXED, HEAD_TRACKING }

data class SpatialState(
    val capable: Boolean = false,
    val available: Boolean = false,
    val enabled: Boolean = false,
    val route: Boolean = false,
    val compatible: Boolean = false,
    val bridge: Boolean = false,
    val codec: String = "",
    val rendering: Boolean = false,
    val headAvailable: Boolean = false,
    val nativeActive: Boolean = false,
    val status: String = "",
    val motionActive: Boolean = false,
    val motionStatus: String = "",
    val packets: Int = 0,
    val poses: Int = 0,
    val rate: Int = 0,
    val vector: List<Double> = emptyList(),
    val calibrated: Boolean = false,
    val calibrationStep: Int = 0,
    val collecting: Boolean = false,
    val testPlaying: Boolean = false,
    val testStatus: String = "",
    val selfTesting: Boolean = false,
    val acknowledgedService: Int = -1,
    val acknowledgementError: Long = 0,
    val sensorServices: String = "",
    val ownershipStatus: String = "",
    val trackingRequested: Boolean = false,
    val trackingStarting: Boolean = false,
    val stopping: Boolean = false,
    val calibrationMode: Boolean = false,
    val calibrationPreparing: Boolean = false,
    val notice: UiText = text(""),
    val modeChanging: Boolean = false,
    val requestedMode: SpatialMode? = null,
) {
    val mode: SpatialMode?
        get() = when {
            !bridge -> null
            compatible && nativeActive -> SpatialMode.HEAD_TRACKING
            compatible -> SpatialMode.FIXED
            else -> SpatialMode.OFF
        }

    val nativeModePending: Boolean
        get() = modeChanging || trackingStarting || stopping || calibrationMode || selfTesting

    fun diagnostic(strings: Strings): JSONObject = JSONObject()
        .put("capable", capable).put("available", available).put("enabled", enabled)
        .put("codec", codec).put("rendering", rendering).put("route", route)
        .put("compatible", compatible).put("bridge", bridge)
        .put("headAvailable", headAvailable).put("nativeActive", nativeActive)
        .put("status", status.ifBlank { strings(R.string.waiting_system_spatial) })
        .put("motionActive", motionActive)
        .put("motionStatus", motionStatus.ifBlank { strings(R.string.motion_not_started) })
        .put("packets", packets).put("poses", poses).put("rate", rate)
        .put("vector", vector.joinToString(","))
        .put("calibrated", calibrated).put("calibrationStep", calibrationStep).put("collecting", collecting)
        .put("testPlaying", testPlaying).put("testStatus", testStatus.ifBlank { strings(R.string.spatial_test_description) })
        .put("selfTesting", selfTesting)
        .put("acknowledgedService", acknowledgedService)
        .put("acknowledgementError", acknowledgementError).put("sensorServices", sensorServices)
        .put("ownershipStatus", ownershipStatus.ifBlank { strings(R.string.not_requested) })
        .put("trackingRequested", trackingRequested).put("trackingStarting", trackingStarting).put("stopping", stopping)
        .put("calibrationMode", calibrationMode).put("calibrationPreparing", calibrationPreparing)
        .put("notice", notice.resolve(strings))
        .put("mode", mode?.name).put("modeChanging", modeChanging).put("requestedMode", requestedMode?.name)
}

/** Local AudioTrack spatial/stereo test tone player. Head tracking & calibration live in HubHost. */
class SpatialAudio(context: Context) {
    private val strings = context.stringResolver()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var playbackJob: Job? = null

    private fun state(change: (SpatialState) -> SpatialState) =
        DeviceRepository.update { it.copy(spatial = change(it.spatial)) }

    private fun attributes() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
        .build()

    fun playTest(anchor: Boolean = false) {
        if (playbackJob?.isActive == true) return
        DeviceRepository.log(strings(R.string.stereo_test_request, true))
        playbackJob = scope.launch(Dispatchers.IO) {
            DeviceRepository.log(strings(R.string.stereo_test_start))
            var track: AudioTrack? = null
            try {
                if (audio.mode != AudioManager.MODE_NORMAL) error(strings(R.string.end_call_before_test))
                val device = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.address.equals(DeviceRepository.state.value.address, true) }
                    ?: error(strings(R.string.earbuds_not_audio_output))
                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
                val size = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                require(size > 0) { strings(R.string.pcm_format_rejected) }
                track = AudioTrack.Builder()
                    .setAudioAttributes(attributes())
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(max(size, 57600))
                    .build()
                check(track.state == AudioTrack.STATE_INITIALIZED && track.setPreferredDevice(device)) {
                    strings(R.string.test_output_lock_failed)
                }
                track.setVolume(0.35f)
                track.play()
                track.write(ShortArray(4800 * 2), 0, 4800 * 2, AudioTrack.WRITE_BLOCKING)
                delay(120)
                check(track.routedDevice?.id == device.id) { strings(R.string.test_wrong_output) }
                state { it.copy(testPlaying = true, testStatus = strings(R.string.test_tone_airpods)) }
                val labels = listOf(strings(R.string.channel_front_left), strings(R.string.channel_front_right))
                val seconds = if (anchor) 20 else 2
                val channels = if (anchor) listOf(0) else listOf(0, 1)
                for (channel in channels) {
                    state {
                        it.copy(
                            testStatus = if (anchor) strings(R.string.front_anchor_test)
                            else strings(R.string.stereo_test_status, labels[channel]),
                        )
                    }
                    for (chunk in 0 until seconds * 10) {
                        ensureActive()
                        check(audio.mode == AudioManager.MODE_NORMAL && track.routedDevice?.id == device.id) {
                            strings(R.string.test_route_changed)
                        }
                        val pcm = ShortArray(4800 * 2)
                        for (frame in 0 until 4800) {
                            val t = (chunk * 4800 + frame) / 48000.0
                            val fade = min(1.0, min(t / 0.05, (seconds - t) / 0.05)).coerceAtLeast(0.0)
                            val signal = if (anchor) (sin(2 * PI * 440 * t) + sin(2 * PI * 733 * t) + sin(2 * PI * 1173 * t)) / 3
                            else sin(2 * PI * 440 * t)
                            val sample = (signal * 32767 * 0.1 * fade).toInt().toShort()
                            if (anchor) {
                                pcm[frame * 2] = sample
                                pcm[frame * 2 + 1] = sample
                            } else {
                                pcm[frame * 2 + channel] = sample
                            }
                        }
                        check(track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) == pcm.size) {
                            strings(R.string.audio_write_interrupted)
                        }
                    }
                }
                delay(300)
                state { it.copy(testStatus = strings(R.string.test_finished)) }
            } catch (error: CancellationException) {
                state { it.copy(testStatus = strings(R.string.test_stopped)) }
                throw error
            } catch (error: Exception) {
                state { it.copy(testStatus = strings(R.string.test_incomplete, error.message)) }
            } finally {
                runCatching { track?.stop() }
                track?.release()
                state { it.copy(testPlaying = false) }
                DeviceRepository.saveDiagnostics()
            }
        }
    }

    fun stopPlayback() {
        playbackJob?.cancel()
    }

    fun close() {
        playbackJob?.cancel()
        scope.cancel()
    }
}
