#
# To learn more about a Podspec see http://guides.cocoapods.org/syntax/podspec.html.
# Run `pod lib lint flutter_gapless_loop_plus.podspec` to validate before publishing.
#
Pod::Spec.new do |s|
  s.name             = 'flutter_gapless_loop_plus'
  s.version          = '0.0.13'
  s.summary          = 'True sample-accurate gapless audio looping for macOS using AVAudioEngine.'
  s.description      = <<-DESC
Achieves zero-gap, zero-click audio loop playback using AVAudioEngine scheduleBuffer with .loops
option. Supports loop regions, crossfade, BPM detection, metronome, and automatic click prevention
via micro-fades.
                       DESC
  s.homepage         = 'https://github.com/AmrSalahDev/flutter_gapless_loop_plus'
  s.license          = { :file => '../LICENSE' }
  s.author           = { 'AmrSalahDev' => 'https://github.com/AmrSalahDev' }
  s.source           = { :path => '.' }
  s.source_files = '../darwin/flutter_gapless_loop_plus/Sources/flutter_gapless_loop_plus/**/*'
  s.dependency 'FlutterMacOS'
  s.frameworks = 'AVFoundation'

  # macOS 11.0 minimum — required for os.log.Logger.
  s.platform = :osx, '11.0'

  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.swift_version = '5.0'
end
