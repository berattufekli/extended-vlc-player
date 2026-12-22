require 'json'

package = JSON.parse(File.read(File.join(__dir__, '..', 'package.json')))

Pod::Spec.new do |s|
  s.name           = 'ExtendedVlcPlayer'
  s.version        = package['version']
  s.summary        = package['description']
  s.description    = package['description']
  s.license        = 'MIT'
  s.author         = 'bbStudio'
  s.homepage       = 'https://github.com/berattufekli/iptv_expo'
  s.platforms      = {
    :ios => '16.4',
    :tvos => '16.4'
  }
  s.swift_version  = '5.9'
  s.source         = { git: 'https://github.com/berattufekli/iptv_expo' }
  s.static_framework = true

  s.dependency 'ExpoModulesCore'
  s.ios.dependency 'MobileVLCKit', '~> 3.7.0'
  s.tvos.dependency 'TVVLCKit', '~> 3.7.0'

  # The view is implemented as an ExpoView, registered through the same
  # View(...) definition as Android. The only Objective-C file is the libVLC
  # frame sink, which needs the C callback API.
  s.source_files = '**/*.{swift,h,m}'
  s.pod_target_xcconfig = {
    'DEFINES_MODULE' => 'YES',
    'CLANG_CXX_LANGUAGE_STANDARD' => 'c++20',
    'CLANG_CXX_LIBRARY' => 'libc++',
    # React Native 0.86's prebuilt React headers keep Yoga's C++ headers
    # one directory below the public React-Core-prebuilt include root.
    # Fabric's RCTViewComponentView.h includes them as <yoga/...>.
    'HEADER_SEARCH_PATHS' => '$(inherited) "$(PODS_ROOT)/Headers/Public/React-Core-prebuilt/Yoga"',
    'SWIFT_OBJC_INTERFACE_HEADER_NAME' => 'ExtendedVlcPlayer-Swift.h',
    'OTHER_SWIFT_FLAGS' => '$(inherited) -D COCOAPODS -Xfrontend -module-name -Xfrontend ExtendedVlcPlayer',
    # The host app's Podfile already enables use_frameworks! :linkage => :static
    # so we keep this pod consistent with that mode.
  }
end
