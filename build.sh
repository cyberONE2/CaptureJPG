#!/bin/sh
# 一键构建：./build.sh  ->  dist/CaptureJPG-<version>.apk
#
# 2.3.0 起不再包含 native 代码（LSPosed 的 SSL hook 已移除），
# 因此这里不再调用 build-native.sh，也不再需要 NDK。
set -e
cd "$(dirname "$0")"
: "${ANDROID_SDK:=/root/android-sdk/sdk}"
[ -f local.properties ] || echo "sdk.dir=$ANDROID_SDK" > local.properties
GRADLE=${GRADLE:-gradle}
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts | head -1)

# arm64 主机：AGP 自带的 aapt2 是 x86_64 二进制，需要用系统 arm64 aapt2 覆盖
EXTRA=""
case "$(uname -m)" in
  aarch64|arm64)
    for c in /usr/lib/android-sdk/build-tools/debian/aapt2 "$ANDROID_SDK"/build-tools/34.0.0/aapt2; do
      [ -x "$c" ] && EXTRA="-Pandroid.aapt2FromMavenOverride=$c" && break
    done
    ;;
esac

"$GRADLE" :app:assembleRelease --no-daemon $EXTRA

mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk "dist/CaptureJPG-$VERSION.apk"
echo "OK -> dist/CaptureJPG-$VERSION.apk"
