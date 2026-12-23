#!/usr/bin/env bash
set -euo pipefail

NCNN_VERSION="20261020"
ARCHIVE="ncnn-${NCNN_VERSION}-android.zip"
URL="https://github.com/Tencent/ncnn/releases/download/${NCNN_VERSION}/${ARCHIVE}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
THIRD_PARTY="${ROOT_DIR}/third_party"
TARGET_DIR="${THIRD_PARTY}/ncnn-${NCNN_VERSION}-android"

if [ -d "${TARGET_DIR}/arm64-v8a/lib/cmake/ncnn" ]; then
  echo "ncnn ${NCNN_VERSION} already present at ${TARGET_DIR}"
  exit 0
fi

mkdir -p "${THIRD_PARTY}"
echo "Downloading ${URL}..."
curl -fSL "${URL}" -o "${THIRD_PARTY}/${ARCHIVE}"
echo "Extracting into ${THIRD_PARTY}..."
unzip -q -o "${THIRD_PARTY}/${ARCHIVE}" -d "${THIRD_PARTY}"
rm -f "${THIRD_PARTY}/${ARCHIVE}"
echo "Done: ${TARGET_DIR}"
