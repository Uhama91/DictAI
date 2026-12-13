#!/usr/bin/env bash
set -euo pipefail

readonly tinyasr_repo_url="https://github.com/dkaraush/tinyasr.git"
readonly tinyasr_commit="70ba462fabf7683f1da0252f8223a94396aca4f6"
readonly rust_target="aarch64-linux-android"
readonly android_abi="arm64-v8a"
readonly android_api="30"

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
ndk_root="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to Android NDK r28b}"
toolchain_file="$ndk_root/build/cmake/android.toolchain.cmake"
tool_root=$(find "$ndk_root/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d | head -n 1)

if [[ ! -f "$toolchain_file" || -z "$tool_root" ]]; then
    echo "Android NDK r28b toolchain is incomplete: $ndk_root" >&2
    exit 1
fi

clang="$tool_root/bin/${rust_target}${android_api}-clang"
llvm_ar="$tool_root/bin/llvm-ar"
strip_tool="$tool_root/bin/llvm-strip"
for tool in "$clang" "$llvm_ar" "$strip_tool"; do
    if [[ ! -x "$tool" ]]; then
        echo "Missing Android NDK tool: $tool" >&2
        exit 1
    fi
done

build_root=$(mktemp -d "${TMPDIR:-/tmp}/tinyasr-android.XXXXXX")
source_dir="${TINYASR_SOURCE_DIR:-$build_root/tinyasr}"
cargo_target_dir="$build_root/cargo-target"
bridge_build="$build_root/bridge-build"
stage_dir="$build_root/bundle"
bundle_dir="${TINYASR_BUNDLE_DIR:-$repo_root/app/src/main/jniLibs/$android_abi}"

# The repository carries about 1 GB of model files: fetch every blob on demand and skip models/ entirely.
if [[ ! -d "$source_dir/.git" ]]; then
    git clone --filter=blob:none --no-checkout "$tinyasr_repo_url" "$source_dir"
fi
git -C "$source_dir" sparse-checkout set --no-cone '/*' '!/models/'
git -C "$source_dir" checkout --detach "$tinyasr_commit"
if [[ "$(git -C "$source_dir" rev-parse HEAD)" != "$tinyasr_commit" ]]; then
    echo "Could not resolve tinyasr commit $tinyasr_commit" >&2
    exit 1
fi

CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$clang" \
AR_aarch64_linux_android="$llvm_ar" \
cargo build --release --features c-api --target "$rust_target" \
    --target-dir "$cargo_target_dir" \
    --manifest-path "$source_dir/Cargo.toml"

static_lib="$cargo_target_dir/$rust_target/release/libtinyasr.a"
if [[ ! -f "$static_lib" ]]; then
    echo "Missing cross-compiled static library: $static_lib" >&2
    exit 1
fi
"$llvm_ar" t "$static_lib" >/dev/null

cmake -S "$repo_root/app/src/main/cpp/tinyasr" -B "$bridge_build" -G "Unix Makefiles" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$toolchain_file" \
    -DANDROID_ABI="$android_abi" \
    -DANDROID_PLATFORM="android-$android_api" \
    -DANDROID_STL=c++_static \
    -DTINYASR_SOURCE_DIR="$source_dir" \
    -DTINYASR_STATIC_LIB="$static_lib" \
    -DCMAKE_SHARED_LINKER_FLAGS='-Wl,-z,max-page-size=16384'
cmake --build "$bridge_build" --parallel

mkdir -p "$stage_dir"
install -m 0755 "$bridge_build/libtinyasr_jni.so" "$stage_dir/libtinyasr_jni.so"
"$strip_tool" --strip-unneeded "$stage_dir/libtinyasr_jni.so"

ANDROID_NDK_HOME="$ndk_root" TINYASR_BUNDLE_DIR="$stage_dir" "$repo_root/scripts/test_tinyasr_bundle.sh"

mkdir -p "$bundle_dir"
install -m 0755 "$stage_dir/libtinyasr_jni.so" "$bundle_dir/libtinyasr_jni.so"

echo "Built tinyasr $tinyasr_commit for $android_abi (API $android_api): $bundle_dir/libtinyasr_jni.so"
