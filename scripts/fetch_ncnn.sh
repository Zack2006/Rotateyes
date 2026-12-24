#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)
set -euo pipefail

NCNN_VERSION="20261020"
PACKAGE="ncnn-${NCNN_VERSION}-android"
URL="https://github.com/Tencent/ncnn/releases/download/${NCNN_VERSION}/${PACKAGE}.zip"
SHA256="62a9edb493ceb42a5c9cbf2d3a79b3f44bff06c625134ffb64d183dcc42c25fc"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
THIRD_PARTY="${ROOT_DIR}/third_party"
TARGET_DIR="${THIRD_PARTY}/${PACKAGE}"

check_installation() {
  local abi
  for abi in arm64-v8a armeabi-v7a; do
    [[ -s "$TARGET_DIR/$abi/lib/libncnn.a" &&
       -s "$TARGET_DIR/$abi/lib/cmake/ncnn/ncnnConfig.cmake" &&
       -s "$TARGET_DIR/$abi/include/ncnn/net.h" ]] || return 1
  done
}

if check_installation; then
  echo "ncnn ${NCNN_VERSION} already present at ${TARGET_DIR}"
  exit 0
fi

mkdir -p "$THIRD_PARTY"
archive="$(mktemp "$THIRD_PARTY/$PACKAGE.XXXXXXXX")"
trap 'rm -f -- "$archive"' EXIT
curl --fail --location --show-error --retry 3 --connect-timeout 20 "$URL" -o "$archive"
if command -v sha256sum >/dev/null; then
  actual="$(sha256sum "$archive")"
else
  actual="$(shasum -a 256 "$archive")"
fi
if [[ "${actual%% *}" != "$SHA256" ]]; then
  echo "ncnn SHA-256 mismatch. Refusing to unpack." >&2
  exit 1
fi
# Extract just the architectures packaged by the app, after checking the entire archive.
unzip -q -o "$archive" "$PACKAGE/arm64-v8a/*" "$PACKAGE/armeabi-v7a/*" -d "$THIRD_PARTY"
check_installation
echo "Installed $PACKAGE"
