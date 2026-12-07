part of 'player_controller.dart';

/// WaveformExtractionController is used for
/// extraction of waveform data as List\<double\>,
/// which can be used to show [AudioFileWaveforms]
///
/// It is used by [PlayerController] internally for handling data extraction,
/// in case you only want data yourself you can use it as
///
/// ```dart
///      final waveformExtraction = WaveformExtractionController();
///      final waveformData = await waveformExtraction.extractWaveformData(path: '../audioFile.mp3');
///
///      ...
///
///      AudioFileWaveforms(
///         ...
///         waveformData: waveformData,
///      ),
/// ```dart
class WaveformExtractionController {
  WaveformExtractionController() : _extractorKey = shortHash(UniqueKey());

  WaveformExtractionController._(this._extractorKey);

  final String _extractorKey;

  /// Client of the in-progress remote download (iOS/macOS), so
  /// [stopWaveformExtraction] can abort it.
  HttpClient? _downloadClient;

  /// Set by [stopWaveformExtraction] and reset when a new extraction starts.
  /// Checked after a download so a stop during it isn't silently ignored.
  bool _isStopRequested = false;

  final List<double> _waveformData = [];

  /// This returns waveform data which can be used by [AudioFileWaveforms]
  /// to display waveforms.
  List<double> get waveformData => _waveformData.toList();

  /// A stream to get current extracted waveform data. This stream will emit
  /// list of doubles which are waveform data point.
  Stream<List<double>> get onCurrentExtractedWaveformData => PlatformStreams
      .instance
      .onCurrentExtractedWaveformData
      .filter(_extractorKey);

  /// A stream to get current progress of waveform extraction.
  Stream<double> get onExtractionProgress =>
      PlatformStreams.instance.onExtractionProgress.filter(_extractorKey);

  /// Extracts waveform data from provided audio file path.
  /// [noOfSamples] indicates number of extracted data points. This will
  /// determine number of bars in the waveform.
  ///
  /// This function will decode whole audio file and will calculate RMS
  /// according to provided number of samples. So it may take a while to fully
  /// decode audio file, specifically on android.
  ///
  /// For example, an audio file of 58 min and about 18 MB of size took about
  /// 4 minutes to decode on android while the same file took about 6-7 seconds
  /// on IOS.
  ///
  /// Providing less number if sample doesn't make a difference because it
  /// still have to decode whole file.
  ///
  /// [noOfSamples] defaults to 100 if both [noOfSamples] and [noOfSamplesPerSecond] are null.
  ///
  /// [noOfSamplesPerSecond] can be used as an alternative to [noOfSamples] to specify
  /// the number of samples per second of audio. The actual [noOfSamples] will
  /// be calculated as: noOfSamplesPerSecond * durationInSeconds.
  /// This is useful when the full duration is not known in advance.
  ///
  /// **Important**: Provide only ONE of [noOfSamples] OR [noOfSamplesPerSecond], not both.
  /// - To use fixed sample count: provide only [noOfSamples]
  /// - To use samples per second: provide only [noOfSamplesPerSecond]
  /// - If both are null, defaults to [noOfSamples] = 100
  Future<List<double>> extractWaveformData({
    required String path,
    int? noOfSamples,
    int? noOfSamplesPerSecond,
  }) async {
    // Validate that user doesn't provide both parameters
    assert(
      !(noOfSamples != null && noOfSamplesPerSecond != null),
      'Cannot provide both noOfSamples and noOfSamplesPerSecond. '
      'Use noOfSamples for fixed count OR noOfSamplesPerSecond for dynamic calculation based on duration.',
    );

    // Determine which sampling strategy to use
    final int actualNoOfSamples;
    if (noOfSamplesPerSecond != null) {
      // Get duration to calculate actual samples
      final duration = await AudioWaveformsInterface.instance.getDuration(
        _extractorKey,
        DurationType.max.index,
      );

      if (duration != null && duration > 0) {
        actualNoOfSamples = (noOfSamplesPerSecond * (duration / 1000)).round();
      } else {
        // Fallback if duration unavailable
        actualNoOfSamples = noOfSamplesPerSecond;
      }
    } else {
      // Use fixed sample count (default to 100 if not provided)
      actualNoOfSamples = noOfSamples ?? 100;
    }

    // Waveform extraction on iOS/macOS uses AVAudioFile, which can only read
    // local files. Remote URLs are downloaded to a temporary file first and
    // cleaned up afterwards. Android's MediaExtractor handles network URIs
    // directly, so the path is passed through unchanged there.
    _isStopRequested = false;
    var effectivePath = path;
    File? tempFile;
    final uri = Uri.tryParse(path);
    final isRemote =
        uri != null && (uri.isScheme('http') || uri.isScheme('https'));
    if (isIosOrMacOS && isRemote) {
      final client = HttpClient();
      _downloadClient = client;
      try {
        effectivePath = await downloadAudioToTempFile(path, client: client);
        tempFile = File(effectivePath);
      } catch (_) {
        // The download was aborted by stopWaveformExtraction().
        if (_isStopRequested) throw StateError(_stoppedMessage);
        rethrow;
      } finally {
        _downloadClient = null;
      }
    }

    try {
      // Nothing is extracting natively while downloading, so a stop during the
      // download only reaches us through this flag.
      if (_isStopRequested) throw StateError(_stoppedMessage);
      // iOS/macOS pick the parser from the file extension, so correct a wrong
      // one (issue #113) for the duration of the extraction.
      return await withNormalizedAudioPath(
        effectivePath,
        (extractionPath) =>
            AudioWaveformsInterface.instance.extractWaveformData(
              key: _extractorKey,
              path: extractionPath,
              noOfSamples: actualNoOfSamples,
            ),
      );
    } finally {
      if (tempFile != null && tempFile.existsSync()) {
        try {
          await tempFile.delete();
        } catch (_) {
          // Best-effort cleanup; ignore failures.
        }
      }
    }
  }

  /// Stops current waveform extraction, if any.
  Future<void> stopWaveformExtraction() async {
    _isStopRequested = true;
    _downloadClient?.close(force: true);
    return await AudioWaveformsInterface.instance.stopWaveformExtraction(
      _extractorKey,
    );
  }
}

const String _stoppedMessage = 'Waveform extraction was stopped.';
