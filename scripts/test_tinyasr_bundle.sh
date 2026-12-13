#!/usr/bin/env bash
set -euo pipefail

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
bundle_dir="${TINYASR_BUNDLE_DIR:-$repo_root/app/src/main/jniLibs/arm64-v8a}"
ndk_root="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to Android NDK r28b}"
tool_root=$(find "$ndk_root/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d | head -n 1)
library_path="$bundle_dir/libtinyasr_jni.so"

if [[ -z "$tool_root" ]]; then
    echo "Android NDK host toolchain not found under $ndk_root" >&2
    exit 1
fi

readelf="$tool_root/bin/llvm-readelf"
if [[ ! -x "$readelf" ]]; then
    echo "llvm-readelf not found at $readelf" >&2
    exit 1
fi

if [[ ! -f "$library_path" ]]; then
    echo "Missing native bundle member: $library_path" >&2
    exit 1
fi

"$readelf" -h "$library_path" | grep -E 'Class:.*ELF64' >/dev/null
"$readelf" -h "$library_path" | grep -E 'Machine:.*AArch64' >/dev/null

# Android 15+ loads 16 KB pages: every PT_LOAD segment must be aligned accordingly.
"$readelf" -lW "$library_path" | awk '
    $1 == "LOAD" {
        found = 1
        if ($NF != "0x4000") bad = 1
    }
    END { exit(found && !bad ? 0 : 1) }
'

if "$readelf" -SW "$library_path" | grep -E '\.debug_' >/dev/null; then
    echo "Unstripped debug section in $library_path" >&2
    exit 1
fi

if ! "$readelf" -Ws "$library_path" | grep -E 'GLOBAL.*JNI_OnLoad$' >/dev/null; then
    echo "Missing exported JNI_OnLoad in $library_path" >&2
    exit 1
fi

allowed_dependencies=(liblog.so libm.so libdl.so libc.so)
needed_dependencies=$("$readelf" -dW "$library_path" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' | sort -u)
for dependency in $needed_dependencies; do
    supported=0
    for allowed in "${allowed_dependencies[@]}"; do
        if [[ "$dependency" == "$allowed" ]]; then
            supported=1
            break
        fi
    done
    if [[ "$supported" -ne 1 ]]; then
        echo "Unexpected shared library dependency in $library_path: $dependency" >&2
        exit 1
    fi
done

echo "tinyasr Android arm64-v8a bundle contract: PASS"
