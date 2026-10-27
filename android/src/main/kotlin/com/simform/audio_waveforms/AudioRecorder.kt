package com.simform.audio_waveforms

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import com.simform.audio_waveforms.Constants.LOG_TAG
import com.simform.audio_waveforms.encoders.*
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.PluginRegistry
import java.io.File
import kotlin.math.sqrt

class AudioRecorder : PluginRegistry.RequestPermissionsResultListener {
    private companion object {
        /** Upper bound for waiting on the recording thread so a stuck worker can't freeze the UI. */
        const val RECORDING_THREAD_JOIN_TIMEOUT_MS = 2000L
    }

    private var permissions = arrayOf(Manifest.permission.RECORD_AUDIO)
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var gainControl: AutomaticGainControl? = null
    private var channelConfig: Int = AudioFormat.CHANNEL_IN_MONO
    private var audioFormat: Int = AudioFormat.ENCODING_PCM_16BIT
    private var bufferSize: Int? = null
    // Written by the platform thread (stop/pause/resume) and read by the recording thread, so it
    // must be volatile for the stop request to be visible to the read loop, including while paused.
    @Volatile
    private var recorderState: RecorderState = RecorderState.Disposed
    private var filePath: String? = null
    private var recordingThread: Thread? = null
    private var recorderSettings: RecorderSettings? = null
    private var encoder: Encoder? = null
    lateinit var channel: MethodChannel
    private var commonEncoder = CommonEncoder()
    private var wavEncoder: WavEncoder? = null
    private var successCallback: RequestPermissionsSuccessCallback? = null
    private var totalSamples = 0L

    /**
     * Set while pause is still finishing the file. Callbacks added here run on
     * the main thread once it's done, so stop() doesn't return a partial file.
     */
    private var pendingPauseCallbacks: MutableList<() -> Unit>? = null
    private val channelCount: Int
        get() = when (channelConfig) {
            AudioFormat.CHANNEL_IN_MONO -> 1
            AudioFormat.CHANNEL_IN_STEREO -> 2
            else -> 1
        }
    private val bytesPerSample: Int
        get() = when (audioFormat) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 2
        }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ): Boolean {
        return if (requestCode == Constants.RECORD_AUDIO_REQUEST_CODE) {
            successCallback?.onSuccess(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        } else {
            false
        }
    }

    private fun isPermissionGranted(activity: Activity?): Boolean {
        val result = ActivityCompat.checkSelfPermission(activity!!, permissions[0])
        return result == PackageManager.PERMISSION_GRANTED
    }

    fun checkPermission(
        result: Result, activity: Activity?, successCallback: RequestPermissionsSuccessCallback
    ) {
        this.successCallback = successCallback
        if (!isPermissionGranted(activity)) {
            activity?.let {
                ActivityCompat.requestPermissions(
                    it, permissions, Constants.RECORD_AUDIO_REQUEST_CODE
                )
            }
        } else {
            result.success(true)
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    @SuppressLint("MissingPermission")
    fun initRecorder(
        recorderSettings: RecorderSettings, channel: MethodChannel, result: Result
    ) {
        filePath = recorderSettings.path
        if (filePath == null) return
        this.channel = channel
        bufferSize =
            AudioRecord.getMinBufferSize(recorderSettings.sampleRate, channelConfig, audioFormat)

        if (bufferSize == AudioRecord.ERROR || bufferSize == AudioRecord.ERROR_BAD_VALUE) {
            result.error(
                LOG_TAG,
                "Invalid buffer size: $bufferSize",
                null
            )
            return
        }
        val resolvedSource = resolveAudioSource(recorderSettings.audioSource)
        try {
            audioRecord = AudioRecord(
                resolvedSource,
                recorderSettings.sampleRate,
                channelConfig,
                audioFormat,
                bufferSize!!
            )
        } catch (e: Exception) {
            result.error(
                LOG_TAG,
                "Error initializing AudioRecord: ${e.message}",
                null
            )
            return
        }
        // A successfully constructed AudioRecord can still be unusable when the
        // requested (source, sampleRate, channel) combo is unsupported — e.g.
        // VOICE_COMMUNICATION at 44100Hz on some devices. Reading from an
        // uninitialised recorder yields garbage/wrong-rate PCM (loud noise),
        // so fail loudly instead of recording unusable audio.
        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord?.release()
            audioRecord = null
            result.error(
                LOG_TAG,
                "AudioRecord failed to initialise for source=$resolvedSource, " +
                    "sampleRate=${recorderSettings.sampleRate}. The audio source may not support this configuration.",
                null
            )
            return
        }
        attachAudioEffects(audioRecord!!.audioSessionId, recorderSettings)
        this.recorderSettings = recorderSettings
        encoder = recorderSettings.encoder
        recorderState = RecorderState.Initialised
        result.success(true)
    }

    /**
     * Resolves the requested audio source against the running API level.
     *
     * UNPROCESSED requires API 24 and VOICE_PERFORMANCE requires API 29. On older
     * devices these constants are unknown, so we fall back to MIC (the package
     * default, and the closest to the raw signal these sources ask for) instead of
     * passing an int the platform cannot honour. The constants are inlined at
     * compile time, so referencing them is safe on older APIs.
     */
    private fun resolveAudioSource(audioSource: Int): Int {
        return when {
            audioSource == MediaRecorder.AudioSource.UNPROCESSED && Build.VERSION.SDK_INT < Build.VERSION_CODES.N ->
                MediaRecorder.AudioSource.MIC
            audioSource == MediaRecorder.AudioSource.VOICE_PERFORMANCE && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ->
                MediaRecorder.AudioSource.MIC
            else -> audioSource
        }
    }

    /**
     * Attaches the audio effects the caller opted into to the recording session.
     *
     * Each effect is opt-in (off by default) and device-dependent, so we guard
     * with the caller's flag and isAvailable(), and swallow failures
     * individually — a missing or unsupported effect must not abort recording.
     * Idempotent: effects from a previous init are released first.
     */
    private fun attachAudioEffects(sessionId: Int, recorderSettings: RecorderSettings) {
        releaseAudioEffects()
        if (recorderSettings.useNoiseSuppressor) {
            attachEffect(
                "NoiseSuppressor",
                isAvailable = { NoiseSuppressor.isAvailable() },
                create = { NoiseSuppressor.create(sessionId) },
                store = { noiseSuppressor = it },
            )
        }
        if (recorderSettings.useEchoCanceler) {
            attachEffect(
                "AcousticEchoCanceler",
                isAvailable = { AcousticEchoCanceler.isAvailable() },
                create = { AcousticEchoCanceler.create(sessionId) },
                store = { echoCanceler = it },
            )
        }
        if (recorderSettings.useAutoGainControl) {
            attachEffect(
                "AutomaticGainControl",
                isAvailable = { AutomaticGainControl.isAvailable() },
                create = { AutomaticGainControl.create(sessionId) },
                store = { gainControl = it },
            )
        }
    }

    /**
     * Creates, stores and enables one effect. The effect is stored before it is enabled so that
     * [releaseAudioEffects] still releases it if enabling throws.
     */
    private fun <T : AudioEffect> attachEffect(
        name: String,
        isAvailable: () -> Boolean,
        create: () -> T?,
        store: (T) -> Unit,
    ) {
        try {
            if (!isAvailable()) return
            val effect = create() ?: return
            store(effect)
            enableEffect(effect, name)
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Error enabling $name: ${e.message}")
        }
    }

    /**
     * Enables an audio effect and logs when the platform refuses to enable it.
     *
     * [AudioEffect.setEnabled] returns a status code rather than throwing; a
     * non-SUCCESS result means the effect is attached but inactive, so the
     * recording keeps the unwanted noise/echo. Surface that instead of silently
     * pretending the effect is on.
     */
    private fun enableEffect(effect: AudioEffect, name: String) {
        val status = effect.setEnabled(true)
        if (status != AudioEffect.SUCCESS) {
            Log.e(LOG_TAG, "Failed to enable $name (status=$status); recording continues without it")
        }
    }

    private fun releaseAudioEffects() {
        try {
            noiseSuppressor?.release()
            echoCanceler?.release()
            gainControl?.release()
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Error releasing audio effects: ${e.message}")
        }
        noiseSuppressor = null
        echoCanceler = null
        gainControl = null
    }

    fun start(result: Result) {
        if (recorderSettings == null || bufferSize == null) {
            result.error(
                LOG_TAG,
                "recorder settings is null or bufferSize is null",
                "recorderSettings: $recorderSettings, bufferSize: $bufferSize"
            )
            return
        }
        if (recorderState != RecorderState.Recording && recorderState != RecorderState.Paused) {
            // Let the previous recording thread finish so it can't add to the reset counter.
            recordingThread?.join()
        }
        totalSamples = 0L
        if (encoder?.encodeForWav == true) {
            wavEncoder = WavEncoder(
                wavFile = File(recorderSettings!!.path!!),
                sampleRate = recorderSettings!!.sampleRate
            )
            wavEncoder?.start(result)
        } else {
            // initCodec already replied with the error if it failed.
            val isInitialised =
                commonEncoder.initCodec(recorderSettings = recorderSettings!!, result = result)
            if (!isInitialised) return
        }
        audioRecord?.startRecording()
        recorderState = RecorderState.Recording
        startRecordingThread()
        result.success(true)
    }

    private fun startRecordingThread() {
        val buffer = ByteArray(bufferSize!!)
        recordingThread = Thread {
            while (recorderState == RecorderState.Recording) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: 0

                if (read < 0) {
                    // Negative return is an AudioRecord error (e.g. ERROR_INVALID_OPERATION,
                    // ERROR_DEAD_OBJECT). Reading again would keep failing, so end the loop.
                    // Hitting this during stop() is expected and harmless. Mid-recording
                    // (e.g. ERROR_DEAD_OBJECT) the session ends silently: the Dart side is not
                    // notified and the encoder keeps waiting for stop(), which still finalizes
                    // whatever was captured so far.
                    Log.e(LOG_TAG, "AudioRecord.read() error: $read")
                    recorderState = RecorderState.Stopped
                    break
                }

                if (read > 0) {
                    val audioData = buffer.copyOf(read)
                    if (encoder?.encodeForWav == true) {
                        wavEncoder?.writePcmData(audioData)
                    } else {
                        commonEncoder.queueInputBuffer(audioData)
                    }
                    val rms = calculateRms(audioData, read)
                    totalSamples += read / (channelCount * bytesPerSample)
                    val durationSec =
                        totalSamples.toDouble() / (recorderSettings?.sampleRate
                            ?: Constants.DEFAULT_SAMPLE_RATE)
                    val milliSeconds = (durationSec * 1000).toLong()
                    sendBytesToFlutter(audioData, rms, milliSeconds)
                }
            }
        }
        recordingThread?.start()
    }

    fun stop(result: Result) {
        try {
            // Stop the read loop first, then unblock and join the recording thread so it
            // can never call audioRecord.read() after the AudioRecord is released below.
            val wasPaused = recorderState == RecorderState.Paused
            recorderState = RecorderState.Stopped
            audioRecord?.stop()
            recordingThread?.join(RECORDING_THREAD_JOIN_TIMEOUT_MS)
            if (recordingThread?.isAlive == true) {
                Log.w(LOG_TAG, "Recording thread did not exit within ${RECORDING_THREAD_JOIN_TIMEOUT_MS}ms")
            }
            recordingThread = null
            totalSamples = 0L
            if (encoder?.encodeForWav == true) {
                wavEncoder?.stop(result)
                sendRecordingResult(result)
            } else if (wasPaused) {
                // The encoder already finished the file when recording was paused,
                // but it may still be appending the resumed audio.
                val sendPausedResult = {
                    if (commonEncoder.stoppedWithoutOutput) {
                        result.error(
                            LOG_TAG,
                            "No audio was encoded",
                            "The recording was stopped before the encoder produced any output. The empty file was deleted."
                        )
                    } else {
                        sendRecordingResult(result)
                    }
                }
                val pending = pendingPauseCallbacks
                if (pending != null) {
                    pending.add { sendPausedResult() }
                } else {
                    sendPausedResult()
                }
            } else {
                commonEncoder.setOnEncodingCompleted { error ->
                    if (error != null) {
                        result.error(LOG_TAG, error.message, "Failed to save resumed recording")
                    } else if (commonEncoder.stoppedWithoutOutput) {
                        result.error(
                            LOG_TAG,
                            "No audio was encoded",
                            "The recording was stopped before the encoder produced any output. The empty file was deleted."
                        )
                    } else {
                        sendRecordingResult(result)
                    }
                }
                commonEncoder.signalToStop()
            }

        } catch (e: Exception) {
            result.error(LOG_TAG, e.message, "An error occurred while stopping the recorder")
            return
        }
        release()
    }

    private fun sendRecordingResult(result: Result) {
        val duration = getDuration(recorderSettings?.path)
        val hashMap = HashMap<String, Any?>()
        hashMap[Constants.resultFilePath] = recorderSettings?.path
        hashMap[Constants.resultDuration] = duration
        result.success(hashMap)
    }

    private fun sendBytesToFlutter(chunk: ByteArray, rms: Double, milliSeconds: Long) {
        val args: MutableMap<String, Any?> = HashMap()
        args[Constants.normalisedRms] = rms
        args[Constants.bytes] = chunk
        args[Constants.recordedDuration] = milliSeconds
        Handler(Looper.getMainLooper()).post {
            channel.invokeMethod(Constants.onAudioChunk, args)
        }
    }

    private fun calculateRms(chunk: ByteArray, size: Int): Double {
        var sum = 0.0
        var count = 0

        val adjustedSize = if (size % 2 == 0) size else size - 1
        for (i in 0 until adjustedSize step 2) {
            val low = chunk[i].toInt() and 0xff
            val high = chunk[i + 1].toInt()
            val sample = (high shl 8) or low

            sum += sample * sample.toDouble()
            count++
        }

        val normalisedRms = sqrt(sum / count) / 32767.0
        return normalisedRms
    }

    fun pause(result: Result) {
        try {
            recorderState = RecorderState.Paused
            audioRecord?.stop()
            recordingThread?.join(RECORDING_THREAD_JOIN_TIMEOUT_MS)
            // Finish the file so the audio recorded so far can be played while paused.
            if (encoder?.encodeForWav == true) {
                wavEncoder?.updateWavHeader()
                result.success(false)
            } else {
                val pending = mutableListOf<() -> Unit>()
                pendingPauseCallbacks = pending
                commonEncoder.setOnEncodingCompleted { error ->
                    Handler(Looper.getMainLooper()).post {
                        if (error != null) {
                            result.error(LOG_TAG, error.message, "Failed to save resumed recording")
                        } else {
                            result.success(false)
                        }
                        pendingPauseCallbacks = null
                        pending.forEach { it() }
                    }
                }
                commonEncoder.signalToStop()
            }
        } catch (e: Exception) {
            pendingPauseCallbacks?.let { pending ->
                pendingPauseCallbacks = null
                pending.forEach { it() }
            }
            result.error(LOG_TAG, e.message, "An error occurred while pausing the recorder")
        }
    }

    fun resume(result: Result) {
        // The encoder was finished on pause, so start a new one which appends to the file.
        if (encoder?.encodeForWav != true &&
            !commonEncoder.initCodec(recorderSettings!!, result, isResuming = true)
        ) {
            return
        }
        audioRecord?.startRecording()
        recorderState = RecorderState.Recording
        startRecordingThread()
        result.success(true)
    }

    fun release() {
        releaseAudioEffects()
        try {
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Error releasing AudioRecord: ${e.message}")
        }

        audioRecord = null
        recorderState = RecorderState.Disposed
    }

    private fun getDuration(path: String?): Int {
        val mediaMetadataRetriever = MediaMetadataRetriever()
        try {
            mediaMetadataRetriever.setDataSource(path)
            val duration = mediaMetadataRetriever.extractMetadata(METADATA_KEY_DURATION)
            return duration?.toInt() ?: -1
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Error getting duration: ${e.message}")
        } finally {
            mediaMetadataRetriever.release()
        }
        return -1
    }
}
