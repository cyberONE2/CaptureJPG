#!/bin/sh
# 单独编译 native 库（宿主是 arm64，NDK 自带的 clang 是 x86_64 跑不了，
# 所以用系统 clang-18 + NDK sysroot 做交叉编译）
set -e

NDK="${NDK:-/root/android-sdk/sdk/ndk/26.1.10909125}"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
SRC="$(dirname "$0")/app/src/main/cpp"
OUT="$(dirname "$0")/app/src/main/jniLibs"
CLANG="${CLANG:-clang-18}"
API=26

build_abi() {
  ABI="$1"
  TARGET="$2"
  LIBDIR="$3"          # sysroot 下实际的多架构目录名（armv7a 与 arm 不一致）
  DEST="$OUT/$ABI"
  mkdir -p "$DEST"

  echo "=== 编译 $ABI ==="
  $CLANG --target="$TARGET$API" \
    --sysroot="$SYSROOT" \
    --rtlib=compiler-rt \
    -resource-dir "$NDK/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/17" \
    -fuse-ld=lld \
    -O2 -fPIC -shared -fvisibility=hidden \
    -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections \
    -Wl,--gc-sections -Wl,-z,max-page-size=16384 \
    -I "$SRC/include" \
    -I "$SYSROOT/usr/include" \
    -I "$SYSROOT/usr/include/$TARGET" \
    -DANDROID -D__ANDROID_API__=$API \
    -nostdlib++ \
    "$SRC/ssl_hook.cpp" \
    "$SRC/cpp/http_parser.cpp" \
    "$SRC/cpp/byte_writer.cpp" \
    "$SRC/cpp/inline_hook.cpp" \
    "$SYSROOT/usr/lib/$LIBDIR/libc++_static.a" \
    "$SYSROOT/usr/lib/$LIBDIR/libc++abi.a" \
    -llog -landroid -ldl \
    -o "$DEST/libcapturejpg.so"

  echo "  → $DEST/libcapturejpg.so ($(du -h "$DEST/libcapturejpg.so" | cut -f1))"
}

build_abi arm64-v8a aarch64-linux-android aarch64-linux-android
build_abi armeabi-v7a armv7a-linux-androideabi arm-linux-androideabi
echo "OK"
