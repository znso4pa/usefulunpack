#!/bin/bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
echo "==========================================="
echo " UsefulUnpack Builder v4.0"
echo "==========================================="

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
        export ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME/ndk/"*/ | sort -r | head -1)
        echo "[0/3] NDK: $ANDROID_NDK_HOME"
    else
        echo "[!] ANDROID_NDK_HOME not set"
        exit 1
    fi
fi

echo ""
# 视频核心的 ffmpeg 静态库必须**先于 cargo** 编好：crates/video-core/build.rs 要
# 读 .ffmpeg-cache/ 才能链接和生成绑定。这一步不产出 .so，只把 ffmpeg 编出来缓存。
echo "[1/4] Building ffmpeg static libs (for crates/video-core)..."
bash "$PROJECT_DIR/scripts/build_ffmpeg.sh"

echo ""
echo "[2/4] Building Rust native libraries..."
cd "$PROJECT_DIR"

# package name:library artifact suffix
CRATES=(
    "archive_xp3-core:xp3_core"
    "archive_pfs-core:pfs_core"
    "archive_nsa-core:nsa_core"
    "archive_iso-core:iso_core"
    "archive_ypf-core:ypf_core"
    "archive_zip_core:zip_core"
    "archive_sevenz_core:sevenz_core"
    "archive_rar_core:rar_core"
    "archive_lz4_core:lz4_core"
    "archive_gzip-core:gzip_core"
    "archive_bzip2-core:bzip2_core"
    "archive_xz-core:xz_core"
    "archive_zstd-core:zstd_core"
    "archive_lzma-core:lzma_core"
    "archive_tar-core:tar_core"
    "archive_ksd-core:ksd_core"
    "archive_scan-core:scan_core"
    "archive_cso-core:cso_core"
    "archive_brotli-core:brotli_core"
    "archive_rgss-core:rgss_core"
    "archive_rpa-core:rpa_core"
    "archive_int-core:int_core"
    "archive_bgi-core:bgi_core"
    "archive_lpk-core:lpk_core"
    "archive_audio-core:audio_core"
    "archive_video-core:video_core",
    "archive_plugin-core:plugin_core"
)
# Two ABIs only: arm64 for every current device and armeabi-v7a for old ones.
# x86_64 (emulator / x86 tablets) was dropped — it tripled the .so payload for
# a target no user runs this on.
TARGETS=("aarch64-linux-android" "armv7-linux-androideabi")

for target in "${TARGETS[@]}"; do
    echo "  → $target"
    args=()
    for crate in "${CRATES[@]}"; do
        package="${crate%%:*}"
        args+=("-p" "$package")
    done
    cargo ndk --target "$target" --platform 26 build --release "${args[@]}"
done

# Copy .so files
echo "  Copying .so files..."
LIBDIR="$PROJECT_DIR/app/src/main/jniLibs"
mkdir -p "$LIBDIR/arm64-v8a" "$LIBDIR/armeabi-v7a"

ARCH_MAP=("aarch64-linux-android:arm64-v8a" "armv7-linux-androideabi:armeabi-v7a")

for pair in "${ARCH_MAP[@]}"; do
    target="${pair%%:*}"
    jni_dir="${pair##*:}"
    for crate in "${CRATES[@]}"; do
        lib_suffix="${crate##*:}"
        src="$PROJECT_DIR/target/$target/release/libarchive_${lib_suffix}.so"
        dst="$LIBDIR/$jni_dir/"
        cp -f "$src" "$dst"
    done
done

echo "  ✅ Rust build done"

echo ""
echo "[3/4] Building APK with Gradle..."
cd "$PROJECT_DIR"
./gradlew assembleRelease

echo ""
echo "[4/4] Done!"
APK="$PROJECT_DIR/app/build/outputs/apk/release/app-release.apk"
if [ -f "$APK" ]; then
    cp "$APK" "$PROJECT_DIR/UsefulUnpack.apk"
    echo "  ✅ APK: $PROJECT_DIR/UsefulUnpack.apk"
fi
echo ""
echo "==========================================="
