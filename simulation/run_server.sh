#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
root="$(cd .. && pwd)"
sha256sum -c SHA256SUMS
export PYTHONPATH="$PWD:$root/deps"
export PYTHONNOUSERSITE=1
export OMP_NUM_THREADS=1 OPENBLAS_NUM_THREADS=1
if [[ -f /etc/vulkan/icd.d/nvidia_icd.json ]]; then
    export VK_ICD_FILENAMES=/etc/vulkan/icd.d/nvidia_icd.json
fi
if [[ "$(id -u)" = 0 ]]; then
    export OMNI_KIT_ALLOW_ROOT=1
fi
if [[ "${OMNI_KIT_ACCEPT_EULA:-}" != YES ]]; then
    echo "Set OMNI_KIT_ACCEPT_EULA=YES only after accepting NVIDIA's terms." >&2
    exit 1
fi
test -r "$root/assets/Isaac/Robots/FrankaRobotics/FrankaPanda/franka.usd"
exec "$root/venv/bin/python" -u run_isaac.py "$@" \
    --/persistent/isaac/asset_root/default="$root/assets" \
    --/app/extensions/registryEnabled=false
