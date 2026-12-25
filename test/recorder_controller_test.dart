import 'package:audio_waveforms/audio_waveforms.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const channel = MethodChannel('simform_audio_waveforms_plugin/methods');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test('stop() leaves the recording state when the platform fails', () async {
    var failStop = true;
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'stopRecording') {
        if (failStop) throw PlatformException(code: 'AudioWaveforms');
        return {'resultFilePath': '/a.m4a', 'resultDuration': 1000};
      }
      return true;
    });

    final controller = RecorderController();
    await controller.record(path: '/a.m4a');
    expect(controller.isRecording, isTrue);

    await expectLater(controller.stop(), throwsA(isA<PlatformException>()));
    expect(controller.isRecording, isFalse);
    expect(controller.recorderState, RecorderState.stopped);

    failStop = false;
    await controller.record(path: '/a.m4a');
    expect(controller.isRecording, isTrue);
    expect(await controller.stop(), '/a.m4a');
  });
}
