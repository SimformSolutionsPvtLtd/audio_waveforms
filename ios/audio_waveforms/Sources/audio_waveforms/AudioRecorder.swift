import Flutter
import AVFoundation
import Accelerate

public class AudioRecorder: NSObject, AVAudioRecorderDelegate{
    var audioRecorder: AVAudioRecorder?
    var path: String?
    var useLegacyNormalization: Bool = false
    var audioUrl: URL?
    private struct PendingStop {
        var results: [FlutterResult]
        /// Path exactly as the caller passed it, so the returned path keeps the existing contract.
        let path: String?
        /// Recording file, and the resumed audio still to append to it, captured at stop time.
        let url: URL?
        let segment: URL?
    }
    /// Stops waiting for `audioRecorderDidFinishRecording`, keyed by the stopping recorder, so we
    /// only read the file and return its path once the recorder has finalized it on disk. Keying
    /// by recorder keeps a stop of a new recording from joining a previous recording's results.
    private var pendingStops: [ObjectIdentifier: PendingStop] = [:]
    /// Recorder of the most recent stop; a repeated `stop()` with no new recording joins it.
    private var lastStoppedRecorder: ObjectIdentifier?
    /// Pauses waiting for `audioRecorderDidFinishRecording`, keyed by the recorder they stopped.
    private var finishWaiters: [ObjectIdentifier: () -> Void] = [:]
    var flutterChannel: FlutterMethodChannel
    var bytesStreamEngine: RecorderBytesStreamEngine
    // Settings of the current recording, reused when recording resumes.
    private var recorderSettings: [String: Any] = [:]
    // After a resume, audio is recorded here and appended to `audioUrl`
    // on the next pause or stop.
    private var segmentUrl: URL?
    // Entered while a segment is being appended, so stop waits for it.
    private let appendGroup = DispatchGroup()
    // Whether the file is kept open on pause because it can't be appended to.
    private var isPausedInPlace = false
    init(channel: FlutterMethodChannel){
        flutterChannel = channel
        bytesStreamEngine = RecorderBytesStreamEngine(channel: channel)
    }

    func startRecording(_ result: @escaping FlutterResult,_ recordingSettings: RecordingSettings){
        useLegacyNormalization = recordingSettings.useLegacy ?? false

        var settings: [String: Any] = [
                AVFormatIDKey: getEncoder(recordingSettings.encoder ?? 0),
                AVSampleRateKey: recordingSettings.sampleRate ?? 44100,
                AVNumberOfChannelsKey: 1,
                AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue
            ]
        
        if (recordingSettings.bitRate != nil) {
            settings[AVEncoderBitRateKey] = recordingSettings.bitRate
        }

        if ((recordingSettings.encoder ?? 0) == Constants.kAudioFormatLinearPCM) {
            settings[AVLinearPCMBitDepthKey] = recordingSettings.linearPCMBitDepth
            settings[AVLinearPCMIsBigEndianKey] = recordingSettings.linearPCMIsBigEndian
            settings[AVLinearPCMIsFloatKey] = recordingSettings.linearPCMIsFloat
        }

        let options: AVAudioSession.CategoryOptions = [.defaultToSpeaker, .allowBluetooth]
        if (recordingSettings.path == nil) {
            let documentDirectory = getDocumentDirectory(result)
            let date = Date()
            let dateFormatter = DateFormatter()
            dateFormatter.dateFormat = recordingSettings.fileNameFormat
            let fileName = dateFormatter.string(from: date) + ".m4a"
            self.path = "\(documentDirectory)/\(fileName)"
        } else {
            self.path = recordingSettings.path
        }
        
        
        do {
            if recordingSettings.overrideAudioSession {
                try AVAudioSession.sharedInstance().setCategory(.playAndRecord, options: options)
                try AVAudioSession.sharedInstance().setActive(true)
            }
            audioUrl = URL(fileURLWithPath: self.path!)
            
            if(audioUrl == nil){
                result(FlutterError(code: Constants.audioWaveforms, message: "Failed to initialise file URL", details: nil))
                return
            }
            audioRecorder = try AVAudioRecorder(url: audioUrl!, settings: settings as [String : Any])
            recorderSettings = settings
            segmentUrl = nil
            isPausedInPlace = false
            lastStoppedRecorder = nil
            
            audioRecorder?.delegate = self
            audioRecorder?.isMeteringEnabled = true
            audioRecorder?.record()
            do {
                try bytesStreamEngine.attach(
                    sampleRate: recordingSettings.sampleRate ?? Constants.defaultSampleRate
                )
            } catch {
                // The file recorder is already running; stop it so Dart's failure matches native state.
                audioRecorder?.stop()
                result(FlutterError(code: Constants.audioWaveforms, message: "Error starting Audio Engine", details: error.localizedDescription))
                return
            }
            result(true)
        } catch {
            result(FlutterError(code: Constants.audioWaveforms, message: "Failed to start recording", details: error.localizedDescription))
        }
    }
    
    public func stopRecording(_ result: @escaping FlutterResult) {
        bytesStreamEngine.detach()
        // Take the recorder and files now, so a `startRecording` that follows can't mutate
        // what this stop finalizes; the closures below keep the recorder alive meanwhile.
        let recorder = audioRecorder
        let url = audioUrl
        let path = self.path
        let segment = segmentUrl
        audioRecorder = nil
        segmentUrl = nil
        isPausedInPlace = false
        // A pause may still be saving the recording; reading the file before then
        // would return a partial one.
        appendGroup.notify(queue: .main) { [weak self] in
            guard let self = self else { return }
            // `stop()` finalizes the file async; reading it early yields a truncated
            // container. Defer to the delegate; finalize now only if there is no recorder.
            guard let recorder = recorder else {
                // Repeated stop with no new recording: join the stop still in flight so it
                // resolves with the same finalized path/duration instead of an empty map.
                if let key = self.lastStoppedRecorder, self.pendingStops[key] != nil {
                    self.pendingStops[key]?.results.append(result)
                    return
                }
                self.finalizeRecording([result], url: url, path: path)
                return
            }
            let key = ObjectIdentifier(recorder)
            self.pendingStops[key] = PendingStop(results: [result], path: path, url: url, segment: segment)
            self.lastStoppedRecorder = key
            recorder.stop()
            // The delegate isn't guaranteed to fire, so force-finalize after a timeout
            // or Dart's `stop()` hangs forever. Whoever removes the entry first wins, so
            // the loser of delegate-vs-watchdog is a no-op.
            DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) { [weak self] in
                guard let self = self,
                      let pending = self.pendingStops.removeValue(forKey: key) else { return }
                self.completeStop(pending)
            }
        }
    }

    /// Appends any audio recorded after a resume to the recording, then returns its
    /// path and duration to every waiting `stop()`.
    private func completeStop(_ pending: PendingStop) {
        appendSegment(pending.segment, to: pending.url) { [weak self] error in
            guard let self = self else { return }
            if let error = error {
                let failure = FlutterError(code: Constants.audioWaveforms, message: "Failed to save resumed recording", details: error.localizedDescription)
                for result in pending.results { result(failure) }
                return
            }
            self.finalizeRecording(pending.results, url: pending.url, path: pending.path)
        }
    }

    /// Stops `recorder` and calls `completion` on the main thread once it has finalized
    /// its file. The delegate isn't guaranteed to fire, so a timeout calls it as well.
    private func stopAndWait(_ recorder: AVAudioRecorder, completion: @escaping () -> Void) {
        let key = ObjectIdentifier(recorder)
        finishWaiters[key] = completion
        recorder.stop()
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.0) { [weak self] in
            self?.finishWaiters.removeValue(forKey: key)?()
        }
    }

    /// Reads the file's duration and returns its path; call only after writing
    /// finished. URL/path passed in (not from `self`) to avoid a re-recording race.
    /// All queued `results` resolve with the same path/duration.
    private func finalizeRecording(_ results: [FlutterResult], url: URL?, path: String?) {
        guard let url = url else {
            sendResult(results, duration: 0, path: path)
            return
        }
        let asset = AVURLAsset(url: url)
        if #available(iOS 15.0, *) {
            Task {
                var durationMs = 0
                do {
                    let seconds = try await asset.load(.duration).seconds
                    // `seconds` is NaN/infinite for an invalid or unfinished
                    // container; `Int(NaN)` crashes, so only convert when finite.
                    if seconds.isFinite { durationMs = Int(seconds * 1000) }
                } catch let err {
                    debugPrint(err.localizedDescription)
                }
                // FlutterResult must be invoked on the platform (main) thread;
                // the Task continuation resumes on a background executor.
                DispatchQueue.main.async {
                    self.sendResult(results, duration: durationMs, path: path)
                }
            }
        } else {
            // `seconds` is NaN for an invalid container; `Int(NaN)` crashes.
            let seconds = asset.duration.seconds
            sendResult(results, duration: seconds.isFinite ? Int(seconds * 1000) : 0, path: path)
        }
    }

    public func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        // Hop to main: `pendingStops` is only mutated there and `FlutterResult`
        // must run on the platform thread.
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            let key = ObjectIdentifier(recorder)
            if let pending = self.pendingStops.removeValue(forKey: key) {
                // `flag == false`: recorder couldn't write a valid file. finalize still
                // returns the path (zero duration) since Dart doesn't catch errors here.
                if !flag {
                    debugPrint("audioRecorderDidFinishRecording reported failure for \(recorder.url)")
                }
                // Finalize the file captured at stop time so a re-recording can't redirect us.
                self.completeStop(pending)
            } else if let done = self.finishWaiters.removeValue(forKey: key) {
                done()
            }
        }
    }

    private func sendResult(_ results: [FlutterResult], duration: Int, path: String?) {
        var params = [String:Any?]()
        params[Constants.resultFilePath] = path
        params[Constants.resultDuration] = duration
        for result in results { result(params) }
    }
    
    public func pauseRecording(_ result: @escaping FlutterResult) {
        guard let audioUrl = audioUrl, getFileType(audioUrl) != nil else {
            // Resumed audio can't be appended to this file type, so keep
            // recording into the same file, which isn't playable while paused.
            isPausedInPlace = true
            audioRecorder?.pause()
            bytesStreamEngine.pause()
            result(false)
            return
        }
        bytesStreamEngine.pause()
        guard let recorder = audioRecorder else {
            result(false)
            return
        }
        let segment = segmentUrl
        audioRecorder = nil
        segmentUrl = nil
        // AVAudioRecorder only finalises the file on stop, so stop instead of
        // pausing to keep the audio recorded so far playable while paused. A stop
        // that arrives meanwhile waits until the file is saved.
        appendGroup.enter()
        stopAndWait(recorder) { [weak self] in
            guard let self = self else { return }
            self.appendSegment(segment, to: audioUrl) { error in
                self.appendGroup.leave()
                if let error = error {
                    result(FlutterError(code: Constants.audioWaveforms, message: "Failed to save resumed recording", details: error.localizedDescription))
                    return
                }
                result(false)
            }
        }
    }
    
    public func resumeRecording(_ result: @escaping FlutterResult) {
        guard let audioUrl = audioUrl else {
            result(FlutterError(code: Constants.audioWaveforms, message: "Failed to resume recording", details: "Recording was never started"))
            return
        }
        if isPausedInPlace {
            isPausedInPlace = false
            audioRecorder?.record()
            bytesStreamEngine.resume()
            result(true)
            return
        }
        // Recording into `audioUrl` again would overwrite it, so record the
        // rest into a separate file and append it on pause or stop.
        let segmentUrl = FileManager.default.temporaryDirectory
            .appendingPathComponent("resumed_\(audioUrl.lastPathComponent)")
        do {
            audioRecorder = try AVAudioRecorder(url: segmentUrl, settings: recorderSettings)
        } catch {
            result(FlutterError(code: Constants.audioWaveforms, message: "Failed to resume recording", details: error.localizedDescription))
            return
        }
        self.segmentUrl = segmentUrl
        audioRecorder?.delegate = self
        audioRecorder?.isMeteringEnabled = true
        audioRecorder?.record()
        bytesStreamEngine.resume()
        result(true)
    }

    /// Appends the audio recorded since the last resume (`segmentUrl`) to the
    /// recording file. Runs in the background and calls `completion` on the main
    /// thread. If appending fails, the segment is kept so the resumed audio isn't lost.
    private func appendSegment(_ segmentUrl: URL?, to audioUrl: URL?, _ completion: @escaping (Error?) -> Void) {
        guard let segmentUrl = segmentUrl, let audioUrl = audioUrl, let fileType = getFileType(audioUrl) else {
            completion(nil)
            return
        }
        let mergedUrl = FileManager.default.temporaryDirectory
            .appendingPathComponent("merged_\(audioUrl.lastPathComponent)")
        DispatchQueue.global(qos: .userInitiated).async {
            var mergeError: Error?
            do {
                try? FileManager.default.removeItem(at: mergedUrl)
                try self.writeSamples(of: [audioUrl, segmentUrl], to: mergedUrl, fileType: fileType)
                _ = try FileManager.default.replaceItemAt(audioUrl, withItemAt: mergedUrl)
                try? FileManager.default.removeItem(at: segmentUrl)
            } catch {
                try? FileManager.default.removeItem(at: mergedUrl)
                mergeError = self.appendError("\(error.localizedDescription) Resumed audio is kept at \(segmentUrl.path)")
            }
            DispatchQueue.main.async {
                completion(mergeError)
            }
        }
    }

    /// Writes the encoded samples of each source, one after another, into a
    /// new file without re-encoding them.
    ///
    /// AVAssetExportSession can't pass AAC through here, as each recording
    /// carries encoder priming that may only be trimmed at the file edges.
    private func writeSamples(of sources: [URL], to url: URL, fileType: AVFileType) throws {
        var outputs: [(AVAssetReader, AVAssetReaderTrackOutput)] = []
        var formatHint: CMFormatDescription?
        for source in sources {
            let asset = AVURLAsset(url: source)
            guard let (track, formats) = try loadAudioTrack(of: asset) else { continue }
            let reader = try AVAssetReader(asset: asset)
            let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
            reader.add(output)
            outputs.append((reader, output))
            if formatHint == nil {
                formatHint = formats.first
            }
        }
        guard let formatHint = formatHint else { throw appendError("Recording has no audio") }

        let writer = try AVAssetWriter(outputURL: url, fileType: fileType)
        let input = AVAssetWriterInput(mediaType: .audio, outputSettings: nil, sourceFormatHint: formatHint)
        input.expectsMediaDataInRealTime = false
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? appendError("Unable to start writing") }
        writer.startSession(atSourceTime: .zero)
        for (reader, _) in outputs {
            guard reader.startReading() else { throw reader.error ?? appendError("Unable to read recording") }
        }

        var index = 0
        var offset = CMTime.zero
        var start: CMTime?
        var failure: Error?
        let done = DispatchSemaphore(value: 0)
        input.requestMediaDataWhenReady(on: DispatchQueue(label: "audio_waveforms.append")) {
            func finish(_ error: Error? = nil) {
                failure = error
                input.markAsFinished()
                done.signal()
            }
            while input.isReadyForMoreMediaData {
                let (reader, output) = outputs[index]
                guard let buffer = output.copyNextSampleBuffer() else {
                    if reader.status == .failed {
                        finish(reader.error ?? self.appendError("Unable to read recording"))
                        return
                    }
                    index += 1
                    start = nil
                    if index == outputs.count {
                        finish()
                        return
                    }
                    continue
                }
                // Skip marker buffers, as appending them ends the track early.
                guard CMSampleBufferGetNumSamples(buffer) > 0 else { continue }
                if start == nil {
                    start = CMSampleBufferGetPresentationTimeStamp(buffer)
                }
                let shifted: CMSampleBuffer
                do {
                    shifted = try self.shiftTiming(of: buffer, by: offset - start!)
                } catch {
                    finish(error)
                    return
                }
                // Priming may only be trimmed at the start and end of the file.
                if index > 0 {
                    CMRemoveAttachment(shifted, key: kCMSampleBufferAttachmentKey_TrimDurationAtStart)
                }
                if index < outputs.count - 1 {
                    CMRemoveAttachment(shifted, key: kCMSampleBufferAttachmentKey_TrimDurationAtEnd)
                }
                guard input.append(shifted) else {
                    finish(writer.error ?? self.appendError("Unable to append samples"))
                    return
                }
                offset = CMSampleBufferGetPresentationTimeStamp(shifted) + CMSampleBufferGetDuration(shifted)
            }
        }
        done.wait()
        if let failure = failure {
            writer.cancelWriting()
            throw failure
        }
        let finished = DispatchSemaphore(value: 0)
        writer.finishWriting { finished.signal() }
        finished.wait()
        if writer.status != .completed { throw writer.error ?? appendError("Unable to finish writing") }
    }

    /// Loads the first audio track of `asset` and its format descriptions.
    /// Blocks, so it must not be called on the main thread.
    private func loadAudioTrack(of asset: AVURLAsset) throws -> (AVAssetTrack, [CMFormatDescription])? {
        if #available(iOS 15.0, *) {
            final class Loaded { var result: Result<(AVAssetTrack, [CMFormatDescription])?, Error> = .success(nil) }
            let loaded = Loaded()
            let done = DispatchSemaphore(value: 0)
            Task {
                do {
                    if let track = try await asset.loadTracks(withMediaType: .audio).first {
                        loaded.result = .success((track, try await track.load(.formatDescriptions)))
                    }
                } catch {
                    loaded.result = .failure(error)
                }
                done.signal()
            }
            done.wait()
            return try loaded.result.get()
        }
        guard let track = asset.tracks(withMediaType: .audio).first else { return nil }
        return (track, track.formatDescriptions as? [CMFormatDescription] ?? [])
    }

    private func shiftTiming(of buffer: CMSampleBuffer, by offset: CMTime) throws -> CMSampleBuffer {
        var count: CMItemCount = 0
        CMSampleBufferGetSampleTimingInfoArray(buffer, entryCount: 0, arrayToFill: nil, entriesNeededOut: &count)
        var timing = [CMSampleTimingInfo](repeating: CMSampleTimingInfo(), count: count)
        CMSampleBufferGetSampleTimingInfoArray(buffer, entryCount: count, arrayToFill: &timing, entriesNeededOut: &count)
        for i in 0..<count {
            timing[i].presentationTimeStamp = timing[i].presentationTimeStamp + offset
            if timing[i].decodeTimeStamp.isValid {
                timing[i].decodeTimeStamp = timing[i].decodeTimeStamp + offset
            }
        }
        var shifted: CMSampleBuffer?
        let status = CMSampleBufferCreateCopyWithNewTiming(allocator: nil, sampleBuffer: buffer, sampleTimingEntryCount: count, sampleTimingArray: &timing, sampleBufferOut: &shifted)
        guard status == noErr, let shifted = shifted else { throw appendError("Unable to shift sample timing") }
        return shifted
    }

    private func appendError(_ message: String) -> NSError {
        return NSError(domain: Constants.audioWaveforms, code: -1, userInfo: [NSLocalizedDescriptionKey: message])
    }

    /// File type to append resumed audio with, or nil if AVAssetWriter can't
    /// write this file's format (e.g. ADTS `.aac`).
    private func getFileType(_ url: URL) -> AVFileType? {
        switch url.pathExtension.lowercased() {
        case "wav", "wave":
            return .wav
        case "caf":
            return .caf
        case "aif", "aiff":
            return .aiff
        case "aifc":
            return .aifc
        case "m4a":
            return .m4a
        case "mp4":
            return .mp4
        case "3gp":
            return .mobile3GPP
        case "3g2":
            return .mobile3GPP2
        default:
            return nil
        }
    }
    
    public func getDecibel(_ result: @escaping FlutterResult) {
        audioRecorder?.updateMeters()
        if(useLegacyNormalization){
            let amp = audioRecorder?.averagePower(forChannel: 0) ?? 0.0
            result(amp)
        } else {
            let amp = audioRecorder?.peakPower(forChannel: 0) ?? 0.0
            let linear = pow(10, amp / 20);
            result(linear)
        }
    }
    
    public func checkHasPermission(_ result: @escaping FlutterResult){
        switch AVAudioSession.sharedInstance().recordPermission{
            
        case .undetermined:
            AVAudioSession.sharedInstance().requestRecordPermission() { [unowned self] allowed in
                DispatchQueue.main.async {
                    result(allowed)
                }
            }
        case .denied:
            result(false)
        case .granted:
            result(true)
        @unknown default:
            result(false)
        }
    }
    public func getEncoder(_ enCoder: Int) -> Int {
        switch(enCoder) {
        case Constants.kAudioFormatMPEG4AAC:
            return Int(kAudioFormatMPEG4AAC)
        case Constants.kAudioFormatMPEGLayer1:
            return Int(kAudioFormatMPEGLayer1)
        case Constants.kAudioFormatMPEGLayer2:
            return Int(kAudioFormatMPEGLayer2)
        case Constants.kAudioFormatMPEGLayer3:
            return Int(kAudioFormatMPEGLayer3)
        case Constants.kAudioFormatMPEG4AAC_ELD:
            return Int(kAudioFormatMPEG4AAC_ELD)
        case Constants.kAudioFormatMPEG4AAC_HE:
            return Int(kAudioFormatMPEG4AAC_HE)
        case Constants.kAudioFormatOpus:
            return Int(kAudioFormatOpus)
        case Constants.kAudioFormatAMR:
            return Int(kAudioFormatAMR)
        case Constants.kAudioFormatAMR_WB:
            return Int(kAudioFormatAMR_WB)
        case Constants.kAudioFormatLinearPCM:
            return Int(kAudioFormatLinearPCM)
        case Constants.kAudioFormatAppleLossless:
            return Int(kAudioFormatAppleLossless)
        case Constants.kAudioFormatMPEG4AAC_HE_V2:
            return Int(kAudioFormatMPEG4AAC_HE_V2)
        default:
            return Int(kAudioFormatMPEG4AAC)
        }
    }
    
    private func getDocumentDirectory(_ result: @escaping FlutterResult) -> String {
        let directory = NSSearchPathForDirectoriesInDomains(.documentDirectory, .userDomainMask, true)[0]
        let ifExists = FileManager.default.fileExists(atPath: directory)
        if(directory.isEmpty){
            result(FlutterError(code: Constants.audioWaveforms, message: "The document directory path is empty", details: nil))
            return ""
        } else if(!ifExists) {
            result(FlutterError(code: Constants.audioWaveforms, message: "The document directory does't exists", details: nil))
            return ""
        }
        return directory
    }
}
