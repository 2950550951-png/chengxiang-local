#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if ls app/src/main/cpp/ncnn-*-android-vulkan >/dev/null 2>&1; then exit 0; fi
curl -fL --retry 3 -o /tmp/ncnn.zip https://github.com/Tencent/ncnn/releases/download/20240820/ncnn-20240820-android-vulkan.zip
unzip -q /tmp/ncnn.zip -d app/src/main/cpp
