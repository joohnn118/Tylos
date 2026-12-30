package com.udm.download

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.udm.common.AppDispatchers
import com.udm.data.SettingsDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

@Singleton
class CompletionAlertPlayer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsDataStore,
    dispatchers: AppDispatchers
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val playMutex = Mutex()
    private val lastAlertAtMs = AtomicLong(0L)

    fun onSingleDownloadCompleted() {
        trigger(isQueueComplete = false)
    }

    fun onQueueCompleted() {
        trigger(isQueueComplete = true)
    }

    private fun trigger(isQueueComplete: Boolean) {
        scope.launch {
            val appSettings = runCatching { settings.settings.first() }.getOrNull() ?: return@launch
            if (!appSettings.completionSoundEnabled && !appSettings.completionVibrateEnabled) return@launch

            val now = SystemClock.elapsedRealtime()
            val prev = lastAlertAtMs.get()
            if (!isQueueComplete && (now - prev) < SINGLE_DEBOUNCE_MS) return@launch
            lastAlertAtMs.set(now)

            if (isSystemDndSilencing()) return@launch
            val ringerMode = currentRingerMode()
            if (ringerMode == AudioManager.RINGER_MODE_SILENT) return@launch

            playMutex.withLock {
                if (appSettings.completionVibrateEnabled) {
                    vibrate(isQueueComplete)
                }
                if (appSettings.completionSoundEnabled && ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                    playSynthesizedChime(isQueueComplete)
                }
            }
        }
    }

    private fun currentRingerMode(): Int {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        return am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
    }

    private fun isSystemDndSilencing(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        return when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
            else -> false
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate(isQueueComplete: Boolean) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = if (isQueueComplete) {
                    VibrationEffect.createWaveform(longArrayOf(0L, 55L, 75L, 85L), intArrayOf(0, 140, 0, 190), -1)
                } else {
                    VibrationEffect.createOneShot(45L, 120)
                }
                vibrator.vibrate(effect)
            } else {
                if (isQueueComplete) {
                    vibrator.vibrate(longArrayOf(0L, 55L, 75L, 85L), -1)
                } else {
                    vibrator.vibrate(45L)
                }
            }
        }
    }

    private fun playSynthesizedChime(isQueueComplete: Boolean) {
        runCatching {
            val pcm = if (isQueueComplete) buildQueueCompletePcm() else buildSingleCompletePcm()
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val byteCount = pcm.size * 2
            val track = AudioTrack(
                attrs,
                format,
                byteCount,
                AudioTrack.MODE_STATIC,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                val durationMs = ((pcm.size * 1000L) / SAMPLE_RATE) + 60L
                Thread.sleep(durationMs)
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }
    /** Rich, recognizable water-drop resonance with warm multi-tap acoustic echo. */
    private fun buildSingleCompletePcm(): ShortArray {
        val totalSamples = (SAMPLE_RATE * 0.72).toInt()
        val dry = DoubleArray(totalSamples)

        // 1. Crisp liquid surface impact ("plop" onset)
        addWaterSweepDouble(
            target = dry,
            startSec = 0.000,
            durationSec = 0.020,
            startFreqHz = 330.0,
            endFreqHz = 170.0,
            amplitude = 0.32,
            decayRate = 7.2,
            curveExp = 1.0
        )
        // 2. Primary unmistakable Minnaert bubble upward chirp ("bloop")
        addWaterSweepDouble(
            target = dry,
            startSec = 0.010,
            durationSec = 0.096,
            startFreqHz = 470.0,
            endFreqHz = 1660.0,
            amplitude = 1.00,
            decayRate = 4.1,
            curveExp = 1.15
        )
        // 3. Delicate secondary droplet rebound sparkle
        addWaterSweepDouble(
            target = dry,
            startSec = 0.056,
            durationSec = 0.058,
            startFreqHz = 1040.0,
            endFreqHz = 2280.0,
            amplitude = 0.24,
            decayRate = 5.2,
            curveExp = 0.95
        )

        // Multi-tap damped echo reflections (each repeat becomes softer and warmer)
        val mixed = dry.copyOf()
        val echoTaps = arrayOf(
            Triple(0.044, 0.22, 0.42),
            Triple(0.128, 0.44, 0.32),
            Triple(0.250, 0.25, 0.24),
            Triple(0.382, 0.13, 0.18),
            Triple(0.518, 0.06, 0.14)
        )
        for ((delaySec, gain, lpAlpha) in echoTaps) {
            val delaySamples = (delaySec * SAMPLE_RATE).toInt()
            var lpState = 0.0
            for (i in delaySamples until totalSamples) {
                val src = dry[i - delaySamples]
                lpState += lpAlpha * (src - lpState)
                mixed[i] += lpState * gain
            }
        }

        // Smooth 24ms tail fade-out to avoid end-of-buffer click
        val fadeSamples = (SAMPLE_RATE * 0.024).toInt().coerceAtMost(totalSamples)
        for (k in 0 until fadeSamples) {
            val idx = totalSamples - fadeSamples + k
            val gain = 1.0 - (k.toDouble() / fadeSamples.toDouble())
            mixed[idx] *= gain
        }

        // Peak-normalize to 0.88 full-scale for loud, distortion-free playback on phone speakers
        var peak = 1e-6
        for (v in mixed) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        val normScale = (0.88 / peak) * Short.MAX_VALUE
        return ShortArray(totalSamples) { i ->
            (mixed[i] * normScale).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
    private fun buildQueueCompletePcm(): ShortArray {
        val totalSamples = (SAMPLE_RATE * 0.48).toInt()
        val out = ShortArray(totalSamples)
        // First bright syllable ("twi")
        addBirdSyllable(
            target = out,
            startSec = 0.00,
            durationSec = 0.125,
            startFreqHz = 2150.0,
            peakFreqHz = 3350.0,
            endFreqHz = 3050.0,
            peakAt = 0.72,
            amplitude = 0.24,
            vibratoHz = 28.0,
            vibratoDepthHz = 32.0
        )
        // Second melodic syllable ("twee-oo") after a brief natural breath
        addBirdSyllable(
            target = out,
            startSec = 0.185,
            durationSec = 0.270,
            startFreqHz = 2350.0,
            peakFreqHz = 3850.0,
            endFreqHz = 3220.0,
            peakAt = 0.54,
            amplitude = 0.27,
            vibratoHz = 24.0,
            vibratoDepthHz = 42.0
        )
        return out
    }
    private fun addWaterSweepDouble(
        target: DoubleArray,
        startSec: Double,
        durationSec: Double,
        startFreqHz: Double,
        endFreqHz: Double,
        amplitude: Double,
        decayRate: Double,
        curveExp: Double
    ) {
        val startIdx = (startSec * SAMPLE_RATE).toInt().coerceIn(0, target.size)
        val count = (durationSec * SAMPLE_RATE).toInt().coerceAtLeast(1)
        val endIdx = min(target.size, startIdx + count)
        val attackSamples = (SAMPLE_RATE * 0.0035).coerceAtLeast(1.0)
        val releaseSamples = (SAMPLE_RATE * 0.012).coerceAtLeast(1.0)
        val freqRatio = endFreqHz / startFreqHz
        var phase = 0.0

        for (i in startIdx until endIdx) {
            val local = i - startIdx
            val progress = local.toDouble() / count.toDouble()
            val instFreq = startFreqHz * freqRatio.pow(progress.pow(curveExp))
            phase += 2.0 * PI * instFreq / SAMPLE_RATE

            val attack = (local.toDouble() / attackSamples).coerceIn(0.0, 1.0)
            val release = ((count - 1 - local).toDouble() / releaseSamples).coerceIn(0.0, 1.0)
            val env = attack * release * exp(-progress * decayRate)
            val wave = sin(phase) * 0.90 + sin(phase * 2.0) * 0.10
            target[i] += wave * amplitude * env
        }
    }

    private fun addBirdSyllable(
        target: ShortArray,
        startSec: Double,
        durationSec: Double,
        startFreqHz: Double,
        peakFreqHz: Double,
        endFreqHz: Double,
        peakAt: Double,
        amplitude: Double,
        vibratoHz: Double,
        vibratoDepthHz: Double
    ) {
        val startIdx = (startSec * SAMPLE_RATE).toInt().coerceIn(0, target.size)
        val count = (durationSec * SAMPLE_RATE).toInt().coerceAtLeast(1)
        val endIdx = min(target.size, startIdx + count)
        val attackSamples = (SAMPLE_RATE * 0.016).coerceAtLeast(1.0)
        val releaseSamples = (SAMPLE_RATE * 0.032).coerceAtLeast(1.0)
        var phase = 0.0

        for (i in startIdx until endIdx) {
            val local = i - startIdx
            val t = local.toDouble() / SAMPLE_RATE
            val p = local.toDouble() / count.toDouble()

            val baseFreq = if (p <= peakAt) {
                val u = (p / peakAt).coerceIn(0.0, 1.0)
                val eased = sin(u * (PI / 2.0))
                startFreqHz + (peakFreqHz - startFreqHz) * eased
            } else {
                val u = ((p - peakAt) / (1.0 - peakAt)).coerceIn(0.0, 1.0)
                val eased = u * u
                peakFreqHz + (endFreqHz - peakFreqHz) * eased
            }
            val vibrato = sin(2.0 * PI * vibratoHz * t) * vibratoDepthHz * (p * 1.8).coerceIn(0.0, 1.0)
            val instFreq = (baseFreq + vibrato).coerceAtLeast(200.0)
            phase += 2.0 * PI * instFreq / SAMPLE_RATE

            val attack = sin((local.toDouble() / attackSamples).coerceIn(0.0, 1.0) * (PI / 2.0))
            val release = ((count - 1 - local).toDouble() / releaseSamples).coerceIn(0.0, 1.0)
            val env = attack * release * exp(-p * 1.35)
            val wave = sin(phase) * 0.88 + sin(phase * 2.0) * 0.12
            val sample = (wave * amplitude * env * Short.MAX_VALUE).toInt()
            val mixed = (target[i].toInt() + sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            target[i] = mixed.toShort()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
        const val SINGLE_DEBOUNCE_MS = 2_500L
    }
}
