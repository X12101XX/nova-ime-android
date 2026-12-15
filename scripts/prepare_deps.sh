#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GGML_DIR="${ROOT_DIR}/third_party/ggml"
GGML_COMMIT="417a024b4fb6bc3116d41af7c067166a039bdf12"
MODEL_DIR="${ROOT_DIR}/app/src/main/assets/nova_lm"
MODEL_URL="https://github.com/nova-ime/nova-model/releases/download/v1/gpt2.gguf"

echo "==> 1/2 Preparing ggml (${GGML_COMMIT})..."
if [ ! -f "${GGML_DIR}/CMakeLists.txt" ]; then
  mkdir -p "$(dirname "${GGML_DIR}")"
  git clone --no-checkout https://github.com/ggml-org/ggml.git "${GGML_DIR}"
  git -C "${GGML_DIR}" checkout "${GGML_COMMIT}"
else
  echo "    ggml already present at ${GGML_DIR}"
fi

echo "==> 2/2 Downloading bundled Nova-1 base model (gpt2.gguf, ~111 MB)..."
mkdir -p "${MODEL_DIR}"
if [ ! -s "${MODEL_DIR}/gpt2.gguf" ]; then
  curl -fL --retry 3 "${MODEL_URL}" -o "${MODEL_DIR}/gpt2.gguf.part"
  mv "${MODEL_DIR}/gpt2.gguf.part" "${MODEL_DIR}/gpt2.gguf"
else
  echo "    gpt2.gguf already present at ${MODEL_DIR}/gpt2.gguf"
fi

echo "Done! You can now build with: ./gradlew testDebugUnitTest assembleRelease"
