package com.simform.audio_waveforms

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlin.math.pow
import kotlin.math.sqrt
import androidx.core.net.toUri

/**
 * WaveformExtractor handles the process of extracting amplitude data from audio files
 * to generate waveform visualizations.
 * 
 * This class uses the Android MediaCodec API to decode audio files and extract
 * RMS (Root Mean Square) values at regular intervals, which represent the amplitude
 * of the audio signal. These values can then be used to draw waveform visualizations.
 * 
 * The extractor supports various audio formats and bit depths (8-bit, 16-bit, and 32-bit)
 * and handles both mono and stereo audio channels.
 */
class WaveformExtractor(
    /** Path to the audio file to analyze */
    private val path: String,
    /** Number of waveform data points to generate */
    private val expectedPoints: Int,
    /** Unique identifier for this extraction process */
    private val key: String,
    /** Method channel for sending progress updates to Flutter */
    private val methodChannel: MethodChannel,
    /** Result callback for sending the final result back to Flutter */
    private val result: MethodChannel.Result,
    /** Callback for notifying about progress changes */
    private val extractorCallBack: ExtractorCallBack,
    /** Application context for accessing content URIs */
    private val context: Context,
) {
    /** MediaCodec for decoding audio data */
    private var decoder: MediaCodec? = null
    /** MediaExtractor for reading audio tracks from the file */
    private var extractor: MediaExtractor? = null
    /** Duration of the audio file in milliseconds */
    private var durationMillis = 0L
    /** Current extraction progress (0.0 to 1.0) */
    private var progress = 0F
    /** Number of processed chunks */
    private var currentProgress = 0F

    /** Latch for synchronizing completion of the extraction process */
    private val finishCount = CountDownLatch(1)
    /** Flag indicating end of input data */
    private var inputEof = false
    /** Sample rate of the audio in Hz */
    private var sampleRate = 0
    /** Number of audio channels (1=mono, 2=stereo) */
    private var channels = 1
    /** Bit depth of the audio (8, 16, or 32) */
    private var pcmEncodingBit = 16
    /** Total number of audio samples */
    private var totalSamples = 0L
    /** Number of audio samples per waveform data point */
    private var perSamplePoints = 0L
    /** Flag to prevent submitting multiple results. Guarded by [lock]; read/written from the decode and codec callback threads. */
    @Volatile
    private var isReplySubmitted = false
    /**
     * Background looper thread that owns the whole decode lifecycle. The codec is created on it, so
     * MediaCodec delivers its callbacks here (not on the main looper) and the blocking network reads
     * done from those callbacks cannot freeze the UI. Teardown is posted to it as well, so a release
     * never races a running callback. Guarded by [lock].
     */
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    /** Delivers MethodChannel replies/events on the platform (main) thread, since decode runs off it. */
    private val mainHandler = Handler(Looper.getMainLooper())
    /**
     * Guards the decoder/extractor references and the reply flag. Never held across a blocking call
     * (setDataSource, readSampleData, codec release) so stop() from the main thread cannot stall on it.
     */
    private val lock = Any()
    /** Set once stop() has claimed the codec/extractor so in-flight callbacks bail out */
    @Volatile
    private var released = false

    /**
     * Delivers the final waveform data to Flutter exactly once, on the main thread.
     * Idempotent: the first reply (success or error) wins and every later call is a no-op.
     */
    fun submitWaveformData() {
        synchronized(lock) {
            if (isReplySubmitted) return
            isReplySubmitted = true
        }
        // Snapshot: the reply is posted async and sampleData may still be mutated by the decode thread.
        val data = ArrayList(sampleData)
        mainHandler.post { result.success(data) }
    }

    /**
     * Delivers an error to Flutter exactly once, on the main thread.
     * Idempotent: a no-op if a result (success or error) was already submitted.
     */
    private fun submitError(message: String?, details: String) {
        synchronized(lock) {
            if (isReplySubmitted) return
            isReplySubmitted = true
        }
        mainHandler.post { result.error(Constants.LOG_TAG, message, details) }
    }

    /**
     * Retrieves the audio format from the given media file
     *
     * This method:
     * 1. Creates a MediaExtractor to read the file
     * 2. Finds the first audio track in the file
     * 3. Retrieves and selects that track
     * 4. Extracts the audio duration
     *
     * @param path Path to the audio file (content URI format)
     * @return MediaFormat of the audio track, or null if no audio track is found
     */
    private fun getFormat(path: String): MediaFormat? {
        if (path.isEmpty()) {
            return null
        }
        val mediaExtractor = MediaExtractor()
        // Publish before the blocking setDataSource() so stop() can claim and release it, unless
        // stop() already ran, in which case nobody else would ever release it.
        synchronized(lock) {
            if (released) {
                mediaExtractor.release()
                error("Waveform extraction was stopped")
            }
            this.extractor = mediaExtractor
        }
        val uri = path.toUri()
        mediaExtractor.setDataSource(context, uri, null)
        val trackCount = mediaExtractor.trackCount
        repeat(trackCount) {
            val format = mediaExtractor.getTrackFormat(it)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.contains("audio")) {
                durationMillis = format.getLong(MediaFormat.KEY_DURATION) / 1000
                mediaExtractor.selectTrack(it)
                return format
            }
        }
        return null
    }

    /**
     * Starts the decoding and waveform extraction process
     * 
     * This method initializes the MediaCodec decoder with appropriate
     * callbacks to process audio frames. It handles:
     * 1. Setting up the decoder with the proper format
     * 2. Processing input buffers from the MediaExtractor
     * 3. Processing decoded PCM audio data in output buffers
     * 4. Calculating RMS values for waveform visualization
     * 5. Reporting progress via the callback interface and method channel
     */
    fun startDecode() {
        // setDataSource()/readSampleData() block synchronously and, for network sources with poor or no
        // connectivity, can stall for tens of seconds (native NuCachedSource2 retries). The codec binds its
        // callbacks to the looper of the thread that creates it (the main looper when that thread has none),
        // so decode must run on a HandlerThread: a plain Thread would still run the callbacks on the UI thread.
        val thread = HandlerThread("WaveformExtractor").also { it.start() }
        val handler = Handler(thread.looper)
        synchronized(lock) {
            if (released) {
                thread.quitSafely()
                return
            }
            decodeThread = thread
            decodeHandler = handler
        }
        handler.post { decodeInternal() }
    }

    private fun decodeInternal() {
        try {
            val format = getFormat(path) ?: error("No audio format found")
            val mime = format.getString(MediaFormat.KEY_MIME) ?: error("No MIME type found")
            val codec = MediaCodec.createDecoderByType(mime)
            // stop() may have run while the codec was being created; it only releases what it could
            // see, so a codec published after that would be started and never released.
            synchronized(lock) {
                if (released) {
                    codec.release()
                    return
                }
                decoder = codec
            }
            codec.also {
                it.configure(format, null, null, 0)
                it.setCallback(object : MediaCodec.Callback() {
                    // Callbacks, the setup above and the teardown posted by stop() all run on the decode
                    // looper, so they are serialized and need no lock. Holding one here would let a blocking
                    // readSampleData() stall stop() on the main thread.
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                        if (released || inputEof || index < 0) return
                        val extractor = extractor ?: return
                        codec.getInputBuffer(index)?.let { buf ->
                            val size = extractor.readSampleData(buf, 0)
                            val sampleTime = extractor.sampleTime
                            if (size > 0 && sampleTime >= 0) {
                                try {
                                    codec.queueInputBuffer(index, 0, size, sampleTime, 0)
                                    extractor.advance()
                                } catch (e: Exception) {
                                    inputEof = true
                                    submitError(e.message, "Invalid input buffer.")
                                }
                            } else {
                                codec.queueInputBuffer(
                                    index,
                                    0,
                                    0,
                                    0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEof = true
                            }
                        }
                    }

                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmEncodingBit = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                when (format.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                                    AudioFormat.ENCODING_PCM_16BIT -> 16
                                    AudioFormat.ENCODING_PCM_8BIT -> 8
                                    AudioFormat.ENCODING_PCM_FLOAT -> 32
                                    else -> 16
                                }
                            } else {
                                16
                            }
                        } else {
                            16
                        }
                        totalSamples = (sampleRate.toLong() * durationMillis) / 1000
                        perSamplePoints = totalSamples / expectedPoints
                    }

                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        submitError(e.message, "An error is thrown while decoding the audio file")
                        stop()
                    }

                    override fun onOutputBufferAvailable(
                        codec: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo
                    ) {
                        if (released || index < 0) return

                        try {
                            if (info.size > 0) {
                                codec.getOutputBuffer(index)?.let { buf ->
                                    try {
                                        val size = info.size
                                        // Set both position and limit to ensure buffer is accessible
                                        buf.position(info.offset)
                                        buf.limit(info.offset + info.size)
                                        
                                        when (pcmEncodingBit) {
                                            8 -> {
                                                handle8bit(size, buf)
                                            }
                                            16 -> {
                                                handle16bit(size, buf)
                                            }
                                            32 -> {
                                                handle32bit(size, buf)
                                            }
                                            else -> {
                                                Log.e(Constants.LOG_TAG, "Unsupported PCM encoding bit: $pcmEncodingBit")
                                            }
                                        }
                                    } catch (e: Exception) {
                                        Log.e(Constants.LOG_TAG, "Error processing output buffer: ${e.message}")
                                    }
                                }
                            }
                        } finally {
                            // Always release the buffer, even if processing failed
                            try {
                                codec.releaseOutputBuffer(index, false)
                            } catch (e: IllegalStateException) {
                                Log.e(Constants.LOG_TAG, "Error releasing output buffer: ${e.message}")
                            }
                        }

                        if (info.isEof()) {
                            updateProgress()
                            val rms = sqrt(sampleSum / perSamplePoints).toFloat()
                            sendProgress(rms)
                            // A dropped network stream reads as a normal end of stream, so a truncated
                            // waveform must not be reported as a successful extraction.
                            if (sampleData.size < expectedPoints * MIN_COMPLETE_RATIO) {
                                submitError(
                                    "Audio stream ended early",
                                    "Only ${sampleData.size} of $expectedPoints waveform points were extracted. The source may have been interrupted."
                                )
                            } else {
                                submitWaveformData()
                            }
                            stop()
                        }
                    }

                })
                it.start()
            }

        } catch (e: Exception) {
            submitError(e.message, "An error is thrown before decoding the audio file")
            stop()
        }


    }

    /** Collected waveform amplitude data points */
    var sampleData = ArrayList<Float>()
    /** Count of samples processed for the current data point */
    private var sampleCount = 0L
    /** Sum of squared sample values for RMS calculation */
    private var sampleSum = 0.0

    /**
     * Processes each audio sample and accumulates data for RMS calculation
     *
     * This method:
     * 1. Accumulates squared sample values
     * 2. When enough samples are collected for a data point, calculates the RMS
     * 3. Updates progress and sends the new data point to Flutter
     * 
     * @param value The normalized audio sample value (-1.0 to 1.0)
     */
    private fun handleBufferDivision(value: Float) {
        if (sampleCount == perSamplePoints) {
            updateProgress()

            // Discard redundant values and release resources
            if (progress > 1.0F) {
                submitWaveformData()
                stop()
                return
            }
            val rms = sqrt(sampleSum / perSamplePoints).toFloat()
            sendProgress(rms)
        }

        sampleCount++
        sampleSum += value.toDouble().pow(2.0)
    }

    /**
     * Processes 8-bit PCM audio data
     *
     * Reads 8-bit samples from the buffer, normalizes them to the range [-1.0, 1.0],
     * and passes them to handleBufferDivision for RMS calculation.
     * 
     * @param size Size of the buffer in bytes
     * @param buf ByteBuffer containing the audio data
     */
    private fun handle8bit(size: Int, buf: ByteBuffer) {
        repeat(size / if (channels == 2) 2 else 1) {
            // ENCODING_PCM_8BIT is unsigned, with 128 as silence, while a Kotlin
            // Byte is signed: it has to be widened and then centered on zero.
            val sample = (buf.get().toInt() and 0xFF) - 128
            val result = sample / Constants.EIGHT_BITS
            if (channels == 2) {
                buf.get()
            }
            handleBufferDivision(result)
        }
    }

    /**
     * Processes 16-bit PCM audio data
     *
     * Reads 16-bit samples from the buffer, normalizes them to the range [-1.0, 1.0],
     * and passes them to handleBufferDivision for RMS calculation.
     * 
     * @param size Size of the buffer in bytes
     * @param buf ByteBuffer containing the audio data
     */
    private fun handle16bit(size: Int, buf: ByteBuffer) {
        repeat(size / if (channels == 2) 4 else 2) {
            // Little endian, low byte first. The low byte has to be masked: a
            // Kotlin Byte above 0x7F widens to a negative Int, and its sign bits
            // then swallow the high byte through the `or`. The high byte is left
            // signed on purpose — that is the sample's own sign.
            val low = buf.get().toInt() and 0xFF
            val high = buf.get().toInt() shl 8
            val value = (low or high) / Constants.SIXTEEN_BITS
            if (channels == 2) {
                buf.get()
                buf.get()
            }
            handleBufferDivision(value)
        }
    }

    /**
     * Processes 32-bit float PCM audio data
     *
     * A pcmEncodingBit of 32 is only ever set for AudioFormat.ENCODING_PCM_FLOAT,
     * so the samples are IEEE-754 floats already in the range [-1.0, 1.0] and are
     * read as such, then passed to handleBufferDivision for RMS calculation.
     *
     * @param size Size of the buffer in bytes
     * @param buf ByteBuffer containing the audio data
     */
    private fun handle32bit(size: Int, buf: ByteBuffer) {
        val floats = buf.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        repeat(size / if (channels == 2) 8 else 4) {
            val value = floats.get()
            if (channels == 2) {
                floats.get()
            }
            handleBufferDivision(value)
        }
    }

    /**
     * Updates the extraction progress
     * 
     * Increments the progress counter and calculates the overall
     * extraction progress as a ratio of current to expected data points.
     */
    private fun updateProgress() {
        currentProgress++
        progress = currentProgress / expectedPoints
    }

    /**
     * Sends a new waveform data point and current progress to Flutter
     *
     * This method:
     * 1. Adds the new RMS value to the waveform data
     * 2. Reports the progress via the callback interface
     * 3. Resets the sample counters for the next data point
     * 4. Sends the current waveform data and progress to Flutter via the method channel
     * 
     * @param rms The calculated RMS value for this data point
     */
    private fun sendProgress(rms: Float) {
        sampleData.add(rms)
        extractorCallBack.onProgress(progress)
        sampleCount = 0
        sampleSum = 0.0

        val args: MutableMap<String, Any?> = HashMap()
        args[Constants.waveformData] = ArrayList(sampleData)
        args[Constants.progress] = progress
        args[Constants.playerKey] = key
        // Decode runs on the background decode thread; MethodChannel must be invoked on the main thread.
        mainHandler.post {
            methodChannel.invokeMethod(
                Constants.onCurrentExtractedWaveformData,
                args
            )
        }
    }

    /**
     * Stops the extraction process and releases resources
     *
     * This method:
     * 1. Claims the MediaCodec decoder and MediaExtractor so late callbacks bail out
     * 2. Fails the pending result, if no result was submitted yet
     * 3. Posts the actual release to the decode thread, then quits that thread
     * 4. Signals completion via the countdown latch
     *
     * Never blocks the caller: the release is serialized behind any running callback on the decode
     * thread instead of waiting for it.
     */
    fun stop() {
        var decoderToRelease: MediaCodec? = null
        var extractorToRelease: MediaExtractor? = null
        var thread: HandlerThread? = null
        var handler: Handler? = null
        synchronized(lock) {
            if (released) return
            released = true
            decoderToRelease = decoder
            extractorToRelease = extractor
            thread = decodeThread
            handler = decodeHandler
            decoder = null
            extractor = null
            decodeThread = null
            decodeHandler = null
        }
        // No-op when a result was already delivered; otherwise fail it so the Dart future completes.
        submitError("Waveform extraction was stopped", "The extraction was stopped before it completed")

        val teardown = Runnable {
            // Wrap in try/catch so an already-released codec can't crash teardown.
            try {
                decoderToRelease?.stop()
            } catch (e: Exception) {
                Log.e(Constants.LOG_TAG, "Error stopping decoder: ${e.message}")
            }
            try {
                decoderToRelease?.release()
            } catch (e: Exception) {
                Log.e(Constants.LOG_TAG, "Error releasing decoder: ${e.message}")
            }
            try {
                extractorToRelease?.release()
            } catch (e: Exception) {
                Log.e(Constants.LOG_TAG, "Error releasing extractor: ${e.message}")
            }
            thread?.quitSafely()
        }
        // Falls back to releasing inline when the decode thread never started or already quit.
        if (handler?.post(teardown) != true) teardown.run()
        finishCount.countDown()
    }

    private companion object {
        /** Fraction of [expectedPoints] below which a finished extraction is treated as truncated. */
        const val MIN_COMPLETE_RATIO = 0.5f
    }
}

/**
 * Extension function to check if a buffer contains the end-of-stream flag
 * 
 * @return true if this buffer marks the end of the stream, false otherwise
 */
fun MediaCodec.BufferInfo.isEof() = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0

/**
 * Callback interface for reporting waveform extraction progress
 * 
 * Implementations of this interface receive progress updates during
 * the waveform extraction process.
 */
interface ExtractorCallBack {
    /**
     * Called when extraction progress changes
     * 
     * @param value Progress value from 0.0 to 1.0, where 1.0 indicates completion
     */
    fun onProgress(value: Float)
}