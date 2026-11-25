#!/bin/sh
# 一键构建：./build.sh  ->  dist/XkwGrab-<version>.apk
set -e
cd "$(dirname "$0")"
: "${ANDROID_SDK:=/root/android-sdk/sdk}"
[ -f local.properties ] || echo "sdk.dir=$ANDROID_SDK" > local.properties
GRADLE=${GRADLE:-gradle}

# arm64 主机：AGP 自带的 aapt2 是 x86_64，需要换成系统 aapt2
EXTRA=""
case "$(uname -m)" in
  aarch64|arm64)
    for c in /usr/lib/android-sdk/build-tools/debian/aapt2 /usr/lib/android-sdk/build-tools/29.0.3/aapt2; do
      [ -x "$c" ] && EXTRA="-Pandroid.aapt2FromMavenOverride=$c" && break
    done
    ;;
esac

sh "$(dirname "$0")/build-native.sh"
"$GRADLE" :app:assembleRelease --no-daemon $EXTRA
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk dist/CaptureJPG-2.2.0.apk
echo "OK -> dist/CaptureJPG-2.2.0.apk"
