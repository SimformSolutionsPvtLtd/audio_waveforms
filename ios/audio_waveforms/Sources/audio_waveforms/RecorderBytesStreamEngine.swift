//
//  RecorderBytesStreamHandler.swift
//  audio_waveforms
//
//  Created by Ujas Majithiya on 10/04/25.
//

import Flutter
import Foundation
import AVFAudio
import Accelerate

class RecorderBytesStreamEngine {
    private var audioEngine = AVAudioEngine()
    private var flutterChannel: FlutterMethodChannel
    // Written on the main thread and read on the audio render thread.
    private let pausedLock = NSLock()
    private var _paused: Bool = false
    private var paused: Bool {
        get { pausedLock.lock(); defer { pausedLock.unlock() }; return _paused }
        set { pausedLock.lock(); _paused = newValue; pausedLock.unlock() }
    }
    private var totalFrames: AVAudioFramePosition = 0

    init(channel: FlutterMethodChannel) {
        flutterChannel = channel
    }

    /// Starts the audio engine with a fresh input tap. Throws if the engine fails to start; the
    /// caller owns replying to Flutter so the result is sent exactly once.
    func attach(sampleRate: Int) throws {
        let inputNode = audioEngine.inputNode

        // Reset any previous engine/tap state before installing a new tap.
        // Installing a tap on a bus that already has one throws a fatal
        // `nullptr == Tap()` exception (see issue #487). This also cleans up
        // a tap leaked when a prior `audioEngine.start()` failed.
        if audioEngine.isRunning {
            audioEngine.stop()
        }
        inputNode.removeTap(onBus: 0)
        totalFrames = 0
        // A recording stopped while paused must not leave the next one paused.
        paused = false

        inputNode.installTap(onBus: 0, bufferSize: 1024, format: nil) { (buffer, time) in
            if self.paused {
                return
            }
            if let (convertedBytes, normalizedRms) = self.convertToFlutterType(buffer) {
                self.totalFrames += AVAudioFramePosition(buffer.frameLength)
                let effectiveSampleRate = buffer.format.sampleRate > 0 ? buffer.format.sampleRate : Double(sampleRate)
                let duration = Double(self.totalFrames) / effectiveSampleRate
                let milliseconds = Int(duration * 1000)
                self.sendToFlutter(
                    convertedBytes,
                    normalizedRms: normalizedRms,
                    milliSeconds: milliseconds
                )
            }
        }
        do {
            try audioEngine.start()
        } catch {
            // Remove the tap so a failed start doesn't leak it onto the bus,
            // which would crash the next `attach` with `nullptr == Tap()`.
            inputNode.removeTap(onBus: 0)
            throw error
        }
    }

    func pause() {
        paused = true
    }

    func resume() {
        paused = false
    }

    func detach() {
        paused = false
        totalFrames = 0
        audioEngine.inputNode.removeTap(onBus: 0)
        audioEngine.stop()
    }

    private func convertToFlutterType(_ buffer: AVAudioPCMBuffer) -> (FlutterStandardTypedData, Double)? {
        guard let channelData = buffer.floatChannelData?[0] else { return nil }
        let frameLength = Int(buffer.frameLength)

        // Convert Float32 buffer to UInt8 (byte array)
        var audioSamples = [Float32](repeating: 0.0, count: frameLength)
        var sumOfSquares: Float = 0.0

        for i in 0..<frameLength {
            audioSamples[i] = channelData[i]
            sumOfSquares += channelData[i] * channelData[i]
        }

        // Calculate RMS
        var rms: Float = 0.0
        vDSP_rmsqv(
            audioSamples, 1, &rms,
            vDSP_Length(frameLength)
        )

        // Normalize RMS to 0-1 range (assuming max amplitude is 1.0 for Float32)
        let normalizedRms = Double(min(rms, 1.0))

        let byteBuffer = audioSamples.withUnsafeBufferPointer { bufferPointer in
            return Data(buffer: bufferPointer)
        }
        let convertedBuffer = FlutterStandardTypedData(bytes: byteBuffer)
        return (convertedBuffer, normalizedRms)

    }

    private func sendToFlutter(_ buffer: FlutterStandardTypedData, normalizedRms: Double, milliSeconds: Int) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            flutterChannel.invokeMethod(Constants.onAudioChunk, arguments: [
                Constants.bytes: buffer,
                Constants.normalisedRms: normalizedRms,
                Constants.recordedDuration: milliSeconds,
            ])
        }
    }
}
