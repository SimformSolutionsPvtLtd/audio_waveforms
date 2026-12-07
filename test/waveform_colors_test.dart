import 'package:audio_waveforms/src/base/waveform_colors.dart';
// ignore: deprecated_member_use, compared against on purpose
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('WaveformColors match Material Colors', () {
    final pairs = {
      WaveformColors.white: Colors.white,
      WaveformColors.white54: Colors.white54,
      WaveformColors.black: Colors.black,
      WaveformColors.red: Colors.red,
      WaveformColors.redAccent: Colors.redAccent,
      WaveformColors.blueAccent: Colors.blueAccent,
      WaveformColors.blueGrey: Colors.blueGrey,
    };
    pairs.forEach((ours, material) {
      expect(ours.toARGB32(), material.toARGB32());
    });
  });
}
