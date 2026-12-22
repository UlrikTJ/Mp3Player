#!/usr/bin/env bash
# ==============================================================================
# MP3 Player Backend - Ubuntu Server Setup & Verification Script
# ==============================================================================
set -e

echo "========================================================"
echo " MP3 Player Backend Setup for Ubuntu Server"
echo " Target: AMD Ryzen CPU + optional NVIDIA GTX 1650 Ti GPU"
echo "========================================================"

# 1. System packages
echo ""
echo "[1/5] Updating package lists and installing system dependencies..."
sudo apt update
sudo apt install -y ffmpeg libsndfile1 python3 python3-venv python3-pip curl

# 2. Check GPU & CUDA status
echo ""
echo "[2/5] Checking GPU hardware..."
if lspci | grep -i nvidia > /dev/null; then
    echo " -> NVIDIA GPU hardware detected:"
    lspci | grep -i nvidia
    
    if command -v nvidia-smi &> /dev/null; then
        echo " -> NVIDIA driver is active:"
        nvidia-smi --query-gpu=name,driver_version,memory.total --format=csv,noheader
        HAS_NVIDIA_DRIVER=true
    else
        echo " -> WARNING: NVIDIA GPU detected, but 'nvidia-smi' was not found."
        echo "    To enable GPU acceleration, install the driver with:"
        echo "      sudo apt install -y nvidia-driver-535"
        echo "      sudo reboot"
        HAS_NVIDIA_DRIVER=false
    fi
else
    echo " -> No NVIDIA GPU detected on PCIe bus. Running in CPU-only mode (Ryzen 5 4600H)."
    HAS_NVIDIA_DRIVER=false
fi

# 3. Setup Python virtual environment
echo ""
echo "[3/5] Setting up Python virtual environment..."
SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
cd "$SCRIPT_DIR"

if [ ! -d "venv" ]; then
    python3 -m venv venv
    echo " -> Created virtual environment in $SCRIPT_DIR/venv"
fi

source venv/bin/activate
pip install --upgrade pip

# 4. Install dependencies
echo ""
echo "[4/5] Installing Python dependencies from requirements.txt..."
pip install -r requirements.txt

# Optional PyTorch CUDA setup
if [ "$HAS_NVIDIA_DRIVER" = true ]; then
    echo ""
    read -p "Would you like to install PyTorch with CUDA 12 support for GTX 1650 Ti? (y/n): " INSTALL_CUDA_TORCH
    if [[ "$INSTALL_CUDA_TORCH" =~ ^[Yy]$ ]]; then
        echo " -> Installing PyTorch with CUDA 12.4..."
        # Same versions as the running server; torchaudio and speechbrain are needed for the GPU tier
        pip install torch==2.6.0 torchaudio==2.6.0 --index-url https://download.pytorch.org/whl/cu124
        pip install speechbrain
    fi
fi

# 5. Verification
echo ""
echo "[5/5] Verifying environment & packages..."
python3 -c "
import sys
import librosa
import numpy as np

print(' -> Python version:', sys.version.split()[0])
print(' -> Librosa version:', librosa.__version__)
print(' -> NumPy version:', np.__version__)

try:
    import torch
    cuda_avail = torch.cuda.is_available()
    print(' -> PyTorch detected! CUDA available:', cuda_avail)
    if cuda_avail:
        print('    Device Name:', torch.cuda.get_device_name(0))
        print('    VRAM Total:', round(torch.cuda.get_device_properties(0).total_memory / (1024**3), 2), 'GB')
except ImportError:
    print(' -> PyTorch not installed (CPU DSP mode active, running on Ryzen 5 4600H).')

print('\n[SUCCESS] Environment is properly configured!')
"

echo ""
echo "========================================================"
echo " Setup Complete!"
echo " To run the server manually:"
echo "   source venv/bin/activate"
echo "   python main.py"
echo "========================================================"
