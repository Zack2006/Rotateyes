#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)
# Run host-side regression tests and inspect every built debug/release split APK.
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
  echo 'Python 3 is required to check metadata, ZIP, and ELF page alignment.' >&2
  exit 1
}
zipalign_bin="${ZIPALIGN:-${build_tools_dir:+$build_tools_dir/zipalign}}"
if [[ -z "$zipalign_bin" || ! -x "$zipalign_bin" ]]; then
  zipalign_bin="$(command -v zipalign || true)"
fi
apksigner_bin="${APKSIGNER:-${build_tools_dir:+$build_tools_dir/apksigner}}"
if [[ -z "$apksigner_bin" || ! -x "$apksigner_bin" ]]; then
  apksigner_bin="$(command -v apksigner || true)"
fi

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

REQUIRED_PERMS=(
  android.permission.CAMERA
  android.permission.FOREGROUND_SERVICE
  android.permission.FOREGROUND_SERVICE_CAMERA
  android.permission.POST_NOTIFICATIONS
  android.permission.RECEIVE_BOOT_COMPLETED
  android.permission.WRITE_SETTINGS
  android.permission.SYSTEM_ALERT_WINDOW
)

check_apk() {
  local apk="$1" expected_abi="$2" permissions badging model unexpected perm
  permissions="$("$aapt2" dump permissions "$apk")"
  # Verify exact merged permission set (strict 7 user/system permissions + AndroidX internal receiver perm only).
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
  for perm in "${REQUIRED_PERMS[@]}"; do
    grep -Fq "name='${perm}'" <<<"$permissions" || {
      echo "Missing required permission ${perm} in $apk" >&2
      exit 1
    }
  done
  badging="$("$aapt2" dump badging "$apk")"
  grep -Fqx "native-code: '${expected_abi}'" <<<"$badging" || {
    echo "Expected exact single-ABI native-code '${expected_abi}' in $apk" >&2
    exit 1
  }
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
  grep -Fq 'android:localeConfig(' <<<"$manifest_tree" || {
    echo "Missing android:localeConfig in merged manifest of $apk" >&2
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
  grep -Fq 'android:canRetrieveWindowContent(0x01010385)=true' <<<"$xml_tree" || {
    echo "Expected canRetrieveWindowContent=true (for top-level window bounds) in $xml_path ($apk)" >&2
    exit 1
  }
  grep -Eq 'android:accessibilityFlags\([^)]+\)=0x0*40([[:space:]]|$)' <<<"$xml_tree" || {
    echo "Expected exact accessibilityFlags=0x40 (flagRetrieveInteractiveWindows only) in $xml_path ($apk)" >&2
    exit 1
  }
  if grep -Eq 'canPerformGestures\([^)]+\)=true|canTakeScreenshot\([^)]+\)=true' <<<"$xml_tree"; then
    echo "Unexpected invasive accessibility capability in $xml_path ($apk)" >&2
    exit 1
  fi
  python3 scripts/check_apk_alignment.py "$apk" --abi "$expected_abi"
  if [[ -n "$zipalign_bin" ]]; then
    "$zipalign_bin" "${zipalign_args[@]}" 4 "$apk" >/dev/null || {
      echo "SDK zipalign check failed for $apk" >&2
      exit 1
    }
  fi
  echo "Verified exact permissions, ABI isolation ($expected_abi), accessibility XML, localeConfig, 16 KiB alignment & models in $apk"
}

enumerate_split_apks() {
  local variant_dir="$1"
  python3 - "$variant_dir" <<'PY'
import json, pathlib, sys
variant_dir = pathlib.Path(sys.argv[1])
meta_path = variant_dir / "output-metadata.json"
if not meta_path.is_file():
    sys.exit(f"Missing {meta_path}")
meta = json.loads(meta_path.read_text(encoding="utf-8"))
elements = meta.get("elements", [])
found = {}
expected_files = []
version_codes = set()
for el in elements:
    abi = None
    for f in el.get("filters", []):
        if f.get("filterType") == "ABI":
            abi = f.get("value")
    out_file = el.get("outputFile")
    if not abi or not out_file:
        sys.exit(f"Unexpected non-ABI or incomplete element in {meta_path}: {el}")
    if abi in found:
        sys.exit(f"Duplicate ABI {abi} in {meta_path}")
    apk_path = variant_dir / out_file
    if not apk_path.is_file():
        sys.exit(f"Missing split APK file {apk_path}")
    found[abi] = str(apk_path)
    expected_files.append(out_file)
    version_codes.add(el.get("versionCode"))
expected = {"arm64-v8a", "armeabi-v7a"}
if set(found.keys()) != expected:
    sys.exit(f"Expected exact ABI set {sorted(expected)} in {meta_path}, got {sorted(found.keys())}")
if len(version_codes) != 1:
    sys.exit(f"Split APKs in {meta_path} must share the same versionCode, got {sorted(version_codes)}")
actual_apks = sorted(p.name for p in variant_dir.glob("*.apk"))
if actual_apks != sorted(expected_files):
    sys.exit(f"Unexpected stray APKs in {variant_dir}: found {actual_apks}, expected {sorted(expected_files)}")
for abi in sorted(expected):
    print(f"{abi}\t{found[abi]}")
PY
}

for variant in debug release; do
  variant_dir="app/build/outputs/apk/$variant"
  split_apks="$(enumerate_split_apks "$variant_dir")"
  if [[ -z "$split_apks" ]]; then
    echo "No split APKs enumerated in $variant_dir" >&2
    exit 1
  fi
  while IFS=$'\t' read -r abi apk_path; do
    check_apk "$apk_path" "$abi"
    if [[ "$variant" == "release" && "${GITHUB_REPOSITORY:-}" == "Zack2006/Rotateyes" && "${GITHUB_REF:-}" == refs/tags/v* ]]; then
      if [[ -z "$apksigner_bin" ]]; then
        echo "apksigner is required to verify official release signatures" >&2
        exit 1
      fi
      certs="$("$apksigner_bin" verify --print-certs "$apk_path")"
      fingerprint="$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' <<<"$certs")"
      if [[ "$fingerprint" != "44bdcf67deab19f54cec2ecadf0c4047d213ef6694dbedad4320e23df268c053" ]]; then
        echo "Official release signing certificate mismatch on $apk_path. Refusing to publish." >&2
        exit 1
      fi
      echo "Verified official release signing certificate on $apk_path ($abi)"
    fi
  done <<<"$split_apks"
done
