#!/bin/bash
# Exercise the SwiftUI sources without an iOS signing identity or a live host.
set -euo pipefail
cd "$(dirname "$0")"
plutil -lint Jarvis.xcodeproj/project.pbxproj App/*.lproj/*.strings Sources/Jarvis/Resources/*.lproj/*.strings
xmllint --noout Jarvis.xcodeproj/xcshareddata/xcschemes/Jarvis.xcscheme
# Parse iOS-only branches on hosts where full SDK typechecking is unavailable.
if ! xcrun --sdk iphoneos --show-sdk-path >/dev/null 2>&1; then
    env -u SDKROOT "$(xcrun --find swiftc)" -frontend -parse -target arm64-apple-ios17.0 -swift-version 6 Sources/Jarvis/*.swift
fi

# On a standalone CLT install SwiftPM does not add Apple's bundled Testing framework paths.
developer="${DEVELOPER_DIR:-$(xcode-select -p)}/Library/Developer"
if [[ -d "$developer/Frameworks/Testing.framework" ]]; then
    exec swift test --disable-xctest -Xswiftc "-F$developer/Frameworks" \
        -Xlinker "-F$developer/Frameworks" -Xlinker -rpath -Xlinker "$developer/Frameworks" \
        -Xlinker "-L$developer/usr/lib" -Xlinker -rpath -Xlinker "$developer/usr/lib" "$@"
else
    exec swift test "$@"
fi
