#!/usr/bin/env bash
# Gets the llama.cpp version this app is made for and applies our changes to it. Safe to run again.
set -euo pipefail
cd "$(dirname "$0")/.."; C=9835ebd03ce75497e8c6ab04397d1ef4a5c47ebe
if [ ! -e llama.cpp/CMakeLists.txt ]; then
  git init -q llama.cpp
  git -C llama.cpp fetch -q --depth 1 "${LLAMA_FROM:-https://github.com/ggml-org/llama.cpp}" "$C"
  git -C llama.cpp checkout -q FETCH_HEAD
fi
[ "$(git -C llama.cpp rev-parse HEAD)" = "$C" ] || { echo "llama.cpp has another version" >&2; exit 1; }
if git -C llama.cpp diff --quiet; then git -C llama.cpp apply "$PWD"/patches/*.patch; fi
echo "llama.cpp ${C:0:7} with our patches"
