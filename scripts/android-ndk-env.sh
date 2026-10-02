#!/usr/bin/env bash
# Source from mobile build entrypoints after setting ROOT.
resolve_android_ndk() {
  local candidate="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
  local android_sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  if [[ -z "$candidate" && -d "$android_sdk/ndk" ]]; then
    while IFS= read -r properties; do
      local directory="${properties%/source.properties}"
      if [[ -f "$directory/build/cmake/android.toolchain.cmake" && -d "$directory/toolchains/llvm/prebuilt" ]]; then
        candidate="$directory"
      fi
    done < <(find -L "$android_sdk/ndk" -mindepth 2 -maxdepth 2 -name source.properties -type f -print | sort -V)
  fi
  if [[ -z "$candidate" || ! -f "$candidate/source.properties" || ! -f "$candidate/build/cmake/android.toolchain.cmake" || ! -d "$candidate/toolchains/llvm/prebuilt" ]]; then
    echo "error: a complete Android NDK is required (set ANDROID_NDK_HOME or install it in the SDK)" >&2
    return 1
  fi
  ANDROID_NDK_HOME="$candidate"
  NDK_HOME="$candidate"
  export ANDROID_NDK_HOME NDK_HOME
}
resolve_android_ndk
