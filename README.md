![Audio Waveforms - Simform LLC.](https://raw.githubusercontent.com/SimformSolutionsPvtLtd/audio_waveforms/main/preview/banner.png)

# Audio Waveforms

[![pub package](https://img.shields.io/pub/v/audio_waveforms.svg)](https://pub.dev/packages/audio_waveforms)
[![license](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/SimformSolutionsPvtLtd/audio_waveforms/blob/main/LICENSE)

A Flutter package to generate waveforms while recording audio or from audio files. Features gesture controls to scroll through waveforms or seek positions, with extensive customization options.

_Check out other amazing open-source [Flutter libraries](https://simform-flutter-packages.web.app) and [Mobile libraries](https://github.com/SimformSolutionsPvtLtd/Awesome-Mobile-Libraries) developed by Simform Solutions!_

## Preview

![Audio Waveforms Demo](https://raw.githubusercontent.com/SimformSolutionsPvtLtd/audio_waveforms/main/preview/demo_v2_0_0.gif)

## Features

- **Recording**: Record audio with customizable encoder settings
- **Waveform Display**: Visualize audio in real-time during recording
- **Playback**: Play audio files with waveform visualization
- **Gesture Controls**: Scroll through waveforms and seek to specific positions
- **Customization**: Style waveforms with colors, gradients, and various appearance options
- **Waveform Extraction**: Extract and save waveform data for better performance

## Documentation

Visit our [documentation](https://simform-flutter-packages.web.app/audioWaveForm) site for all implementation details, usage instructions, code examples, and advanced features.

## Installation

```yaml
dependencies:
  audio_waveforms: <latest-version>
```

### Requirements

| Requirement | Minimum |
|---|---|
| Flutter | 3.41.0 |
| Dart | 3.11.0 |
| iOS | 13.0 |
| macOS | 10.15 |

Swift Package Manager is supported on iOS and macOS. CocoaPods continues to work.

### Migrating to 3.0.0

- Upgrade to Flutter 3.41.0 or newer.
- Raise your iOS deployment target to 13.0 (`platform :ios, '13.0'` in `ios/Podfile`) and macOS to 10.15.
- The iOS/macOS plugin class is now called `AudioWaveformsPlugin` (it used to be `SwiftAudioWaveformsPlugin`). Most apps don't need to change anything. Only update it if you wrote your own Swift or Objective-C code that uses the old name.

## AI agent skills

This package ships an [agent skill](https://dart.dev/tools/pub/package-skills), `audio-waveforms-expert`, for coding agents (Claude Code, Cursor, Copilot, Codex, ...). It covers recorder and player setup, non-obvious behavior, known limitations and common errors for the version you have installed.

Install it from your app's root (needs Dart 3.10 or later):

```bash
dart run skills@ get
```

Only packages that are direct dependencies of your app are scanned. Run the command again after upgrading `audio_waveforms` to update the skill.

## Support

For questions, issues, or feature requests, [create an issue](https://github.com/SimformSolutionsPvtLtd/audio_waveforms/issues) on GitHub or reach out via the GitHub Discussions tab. We're happy to help and encourage community contributions.
To contribute documentation updates specifically, please make changes to the doc/documentation.md file and submit a pull request.

## License

This project is licensed under the MIT License - see the [LICENSE](https://simform-flutter-packages.web.app/audioWaveForm/license) file for details.