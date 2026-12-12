#!/bin/sh
# Optional, local ARM64 CPU inference. No model weights or private data in Git.
set -eu
cd "$(dirname "$0")/.."
root=${LINKMIND_MEMORY_MODELS:-"$PWD/.memory-models"}
mkdir -p "$root/e5" "$root/rerank"
uv venv --allow-existing --python 3.12 "$root/.venv"
uv pip install --python "$root/.venv/bin/python" numpy==2.5.5 onnxruntime==1.32.0 tokenizers==0.23.3
fetch() {
    dest="$root/$1"
    if ! echo "$3  $dest" | shasum -a 256 -c - >/dev/null 2>&1; then
        curl -fsSL --retry 2 "https://huggingface.co/$2" -o "$dest.part"
        echo "$3  $dest.part" | shasum -a 256 -c -
        mv "$dest.part" "$dest"
    fi
}
e5=Xenova/multilingual-e5-small/resolve/761b726dd34fb83930e26aab4e9ac3899aa1fa78
rank=cross-encoder/mmarco-mMiniLMv2-L12-H384-v1/resolve/1427fd652930e4ba29e8149678df786c240d8825
fetch e5/tokenizer.json "$e5/tokenizer.json" 0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39
fetch e5/model_quantized.onnx "$e5/onnx/model_quantized.onnx" f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193
fetch rerank/tokenizer.json "$rank/tokenizer.json" 62c24cdc13d4c9952d63718d6c9fa4c287974249e16b7ade6d5a85e7bbb75626
fetch rerank/model_qint8_arm64.onnx "$rank/onnx/model_qint8_arm64.onnx" 1825907d6c1a9001ff78124780bbde20a614a8c3df3b63409cf3c72c6fe5c8b4
cp scripts/memory-inference.py "$root/inference.py"
echo "Local memory models installed in $root"
