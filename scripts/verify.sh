#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)
# Run host-side regression tests and inspect the actual APKs, including merged permissions.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
gradle_bin="${GRADLE_BIN:-./gradlew}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
build_tools_dir=""
if [[ -n "$sdk" && -d "$sdk/build-tools" ]]; then
  if [[ -x "$sdk/build-tools/35.0.0/aapt2" ]]; then
    build_tools_dir="$sdk/build-tools/35.0.0"
  else
    latest_bt="$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
    if [[ -n "$latest_bt" && -x "$latest_bt/aapt2" ]]; then
      build_tools_dir="$latest_bt"
    fi
  fi
fi
aapt2="${AAPT2:-${build_tools_dir:+$build_tools_dir/aapt2}}"
if [[ -z "$aapt2" || ! -x "$aapt2" ]]; then
  aapt2="$(command -v aapt2 || true)"
fi
if [[ -z "$aapt2" ]]; then
  echo 'Set ANDROID_HOME or AAPT2 to locate the Android build tools.' >&2
  exit 1
fi
command -v python3 >/dev/null || {
  echo 'Python 3 is required to check ZIP and ELF page alignment.' >&2
  exit 1
}
zipalign_bin="${ZIPALIGN:-${build_tools_dir:+$build_tools_dir/zipalign}}"
if [[ -z "$zipalign_bin" || ! -x "$zipalign_bin" ]]; then
  zipalign_bin="$(command -v zipalign || true)"
fi

# Build Tools 34 only supports the legacy 4 KiB -p flag. Use the SDK tool as
# a cross-check when present. The mandatory checker below also verifies ELF segments.
zipalign_args=(-c)
if [[ -n "$zipalign_bin" && "$("$zipalign_bin" 2>&1 || true)" == *"-P "* ]]; then
  zipalign_args+=(-P 16)
fi

scripts/fetch_ncnn.sh
mkdir -p build/host
"${CXX:-c++}" -std=c++17 -O2 -Wall -Wextra -Werror \
  app/src/test/cpp/yuv_preprocess_test.cpp app/src/main/cpp/yuv_preprocess.cpp -o build/host/yuv_test
build/host/yuv_test
"$gradle_bin" testDebugUnitTest lintDebug assembleDebug assembleRelease "$@"

check_apk() {
  local apk="$1" permissions files abi model unexpected
  permissions="$("$aapt2" dump permissions "$apk")"
  # Check the merged application, including any permissions (Android or vendor/SDK) added by dependencies.
  unexpected="$(awk -F"'" '
    /^uses-permission/ && NF >= 2 {
      perm = $2
      if (perm !~ /^android\.permission\.(CAMERA|FOREGROUND_SERVICE|FOREGROUND_SERVICE_CAMERA|POST_NOTIFICATIONS|RECEIVE_BOOT_COMPLETED|WRITE_SETTINGS|SYSTEM_ALERT_WINDOW)$/ &&
          perm !~ /^dev\.rotateyes(\.debug)?\.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION$/) {
        print perm
      }
    }' <<<"$permissions")"
  if [[ -n "$unexpected" ]]; then
    printf 'Unexpected permission in %s\n%s\n' "$apk" "$unexpected" >&2
    exit 1
  fi
  grep -Fq "name='android.permission.CAMERA'" <<<"$permissions" || {
    echo "Missing CAMERA permission in $apk" >&2
    exit 1
  }
  files="$(unzip -Z1 "$apk")"
  for abi in arm64-v8a armeabi-v7a; do
    grep -Fxq "lib/$abi/librotateyes_vision.so" <<<"$files" || {
      echo "Missing native library for $abi in $apk" >&2
      exit 1
    }
  done
  for model in blaze_face_short_range.tflite face_landmarks_detector.tflite yunet.ncnn.bin yunet.ncnn.param; do
    if [[ ! -s "app/src/main/assets/models/$model" ]] ||
       ! unzip -p "$apk" "assets/models/$model" | cmp "app/src/main/assets/models/$model" -; then
      echo "Missing or mismatched $model in $apk" >&2
      exit 1
    fi
  done
  local manifest_tree resources_dump xml_res_id xml_path xml_tree
  manifest_tree="$("$aapt2" dump xmltree "$apk" --file AndroidManifest.xml)"
  grep -Fq 'A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.accessibilityservice"' <<<"$manifest_tree" || {
    echo "Missing or misspelled AccessibilityService SERVICE_META_DATA (android.accessibilityservice) in $apk" >&2
    exit 1
  }
  xml_res_id="$(awk '
    /"android\.accessibilityservice"/ { found = 1; next }
    found && /android:resource\(/ {
      if (match($0, /@0x[0-9a-fA-F]+/)) {
        print substr($0, RSTART + 1, RLENGTH - 1)
        exit
      }
    }
  ' <<<"$manifest_tree")"
  [[ -n "$xml_res_id" ]] || {
    echo "Could not resolve android.accessibilityservice meta-data resource ID in $apk" >&2
    exit 1
  }
  resources_dump="$("$aapt2" dump resources "$apk")"
  xml_path="$(awk -v id="$xml_res_id" '
    $1 == "resource" && $2 == id { found = 1; next }
    found && /\(file\)/ {
      for (i = 1; i <= NF; i++) {
        if ($i == "(file)" && (i + 1) <= NF) {
          print $(i + 1)
          exit
        }
      }
    }
  ' <<<"$resources_dump")"
  [[ -n "$xml_path" ]] || {
    echo "Could not resolve accessibility XML path for $xml_res_id in $apk" >&2
    exit 1
  }
  xml_tree="$("$aapt2" dump xmltree "$apk" --file "$xml_path")"
  grep -Fq 'android:accessibilityEventTypes(' <<<"$xml_tree" || {
    echo "Missing accessibilityEventTypes in $xml_path ($apk)" >&2
    exit 1
  }
  grep -Fq 'android:canRetrieveWindowContent(0x01010385)=false' <<<"$xml_tree" || {
    echo "Expected canRetrieveWindowContent=false in $xml_path ($apk)" >&2
    exit 1
  }
  if grep -Fq 'accessibilityFlags' <<<"$xml_tree"; then
    echo "Unexpected accessibilityFlags (e.g. flagDefault) in $xml_path ($apk)" >&2
    exit 1
  fi
  python3 scripts/check_apk_alignment.py "$apk"
  if [[ -n "$zipalign_bin" ]]; then
    "$zipalign_bin" "${zipalign_args[@]}" 4 "$apk" >/dev/null || {
      echo "SDK zipalign check failed for $apk" >&2
      exit 1
    }
  fi
  echo "Verified permissions, accessibility meta-data, 16 KiB alignment, vision libraries and models in $apk"
}

check_apk app/build/outputs/apk/debug/app-debug.apk
# Read the variant metadata so a stale signed APK cannot mask a missing unsigned release.
release_dir=app/build/outputs/apk/release
release_file="$(sed -n 's/.*"outputFile": *"\([^"]*\.apk\)".*/\1/p' "$release_dir/output-metadata.json" | head -n 1)"
[[ -n "$release_file" && -f "$release_dir/$release_file" ]] || {
  echo "Missing release APK from $release_dir/output-metadata.json" >&2
  exit 1
}
check_apk "$release_dir/$release_file"

# An APK can be validly signed yet fail to update an existing installation. Check
# continuity on official release tags only. Local builds and forks use their own keys.
if [[ "${GITHUB_REPOSITORY:-}" == "Zack2006/Rotateyes" && "${GITHUB_REF:-}" == refs/tags/v* ]]; then
  certs="$("$build_tools_dir/apksigner" verify --print-certs "$release_dir/$release_file")"
  fingerprint="$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' <<<"$certs")"
  if [[ "$fingerprint" != "44bdcf67deab19f54cec2ecadf0c4047d213ef6694dbedad4320e23df268c053" ]]; then
    echo 'Official release signing certificate mismatch. Refusing to publish.' >&2
    exit 1
  fi
  echo 'Verified official release signing certificate'
fi
