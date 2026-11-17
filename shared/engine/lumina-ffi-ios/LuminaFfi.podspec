Pod::Spec.new do |s|
  s.name             = 'LuminaFfi'
  s.version          = '0.1.1'
  s.summary          = 'Lumina Rust FFI bindings'
  s.homepage         = 'https://github.com/bernaferrari/lumina'
  s.license          = { :type => 'MIT' }
  s.author           = { 'Lumina' => 'dev@lumina.app' }
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
  s.source           = { :path => '.' }
  s.vendored_frameworks = 'LuminaRustFFI.xcframework'
  s.source_files     = 'Sources/*.{swift,h}'
  s.exclude_files    = 'Sources/lumina_ffiFFI.modulemap'
  s.public_header_files = 'Sources/lumina_ffiFFI.h'
  s.frameworks       = 'Accelerate', 'AVFoundation', 'CoreImage', 'CoreMedia', 'CoreVideo', 'Foundation', 'Metal', 'QuartzCore', 'ReplayKit', 'VideoToolbox'
  s.libraries        = 'c++', 'z'
  s.pod_target_xcconfig = {
    'DEFINES_MODULE' => 'YES',
    'SWIFT_INCLUDE_PATHS' => '$(PODS_TARGET_SRCROOT)/Sources',
    'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'x86_64 i386',
    'ARCHS[sdk=iphonesimulator*]' => 'arm64',
    'ONLY_ACTIVE_ARCH' => 'YES',
  }
  s.user_target_xcconfig = {
    'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'x86_64 i386',
    'ARCHS[sdk=iphonesimulator*]' => 'arm64',
  }
end
