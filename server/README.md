# MP3 Player Backend Service Setup Guide (Ubuntu Server)

This folder contains the FastAPI Python backend that runs on your server (Ubuntu Server) and handles:
1. YouTube music search and direct audio streaming (`yt-dlp`).
2. Full audio downloading, MP3 conversion (`ffmpeg`), ID3 tagging (`mutagen`).
3. **Beat-synchronous song structure analysis & segmentation**:
   - **Tier 1 (CPU Spectral AI)**: Novelty peak-picking over timbre, harmony and a Laplacian repetition embedding (ISMIR 2014), grouping of repeated sections, and musical section tagging (`INTRO`, `VERSE`, `CHORUS`, `BRIDGE`, `INSTRUMENTAL`, `OUTRO`). A small neural network (`vocal_activity.py`, weights in `vocal_activity.npz`, runs on NumPy) listens for singing in the full mix.
   - **Tier 2 (GPU Neural AI)**: CUDA-accelerated Demucs HDEMUCS source separation for isolated vocals so that a second network finds the singing much more reliably + SpeechBrain ECAPA-TDNN 192-dimensional speaker embeddings to tell singers apart.
4. Hardware acceleration on **NVIDIA GPU (GTX 1650 Ti / CUDA 12)** with high-efficiency CPU fallback on **AMD Ryzen 5 4600H**.

---

## Hardware Reality: CPU vs GPU Tiers

* **Tier 1 (CPU Spectral AI) is ultra-fast**:
  On an **AMD Ryzen 5 4600H**, finding and naming the sections takes only **a few seconds per song** on CPU.
* **Tier 2 (GPU Neural AI) provides vocal separation & singer profiling**:
  Demucs HDEMUCS and ECAPA-TDNN run on CUDA on your **GTX 1650 Ti 4GB** in ~8-12 seconds, isolating vocal stems and labeling distinct singers.
* Modern PyTorch wheels bundle their own CUDA runtime libraries. You do **not** need the full CUDA Toolkit SDK from NVIDIA. You only need the standard NVIDIA driver (`nvidia-driver-535` or `550`) so `nvidia-smi` works.

---

## Quick Install (Automated)

We've provided a helper script that updates your system, installs `ffmpeg` and `libsndfile1`, detects your GTX 1650 Ti GPU, creates the virtual environment, and checks everything:

```bash
cd server
chmod +x setup_ubuntu.sh
./setup_ubuntu.sh
```

---

## Manual Step-by-Step Installation

If you prefer running the commands manually:

### 1. Install System Dependencies
`ffmpeg` is required for audio extraction/transcoding, and `libsndfile1` is required for audio decoding:
```bash
sudo apt update
sudo apt install -y ffmpeg libsndfile1 python3 python3-venv python3-pip curl
```

### 2. (Optional) Enable NVIDIA GPU for GTX 1650 Ti

Check if the driver is already active:
```bash
nvidia-smi
```

* **If `nvidia-smi` shows your GTX 1650 Ti and driver version**:
  You're done with drivers! Proceed to step 3.
* **If `nvidia-smi` is not found**:
  Install the official Ubuntu NVIDIA driver:
  ```bash
  sudo apt install -y ubuntu-drivers-common
  sudo ubuntu-drivers install
  # Or explicitly:
  sudo apt install -y nvidia-driver-535
  sudo reboot
  ```
  After reboot, verify with `nvidia-smi`.

### 3. Setup Python Virtual Environment & Dependencies

```bash
cd /path/to/server
python3 -m venv venv
source venv/bin/activate
pip install --upgrade pip
pip install -r requirements.txt
```

### 4. (Optional) PyTorch with CUDA

If you want PyTorch with CUDA 12 support on your GTX 1650 Ti:
```bash
source venv/bin/activate
pip install torch==2.6.0 torchaudio==2.6.0 --index-url https://download.pytorch.org/whl/cu124
pip install speechbrain
```

To test if PyTorch sees your GPU:
```bash
python3 -c "import torch; print('CUDA Available:', torch.cuda.is_available(), '| GPU:', torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'None')"
```

---

## 3. Running & Testing

Test running directly with Uvicorn:
```bash
source venv/bin/activate
python main.py
```
This starts the backend on port `8000`. You can visit `http://YOUR_SERVER_IP:8000/` or `http://100.x.y.z:8000/` (via Tailscale) to see if the server status is OK.

---

## 4. Run 24/7 as a Systemd Background Service

To have the backend start automatically on boot and auto-restart if it crashes:

1. Create a service file:
   ```bash
   sudo nano /etc/systemd/system/mp3player.service
   ```

2. Paste the following configuration (replace `/home/youruser/Mp3Player/server` and `youruser` with your actual username and path):
   ```ini
   [Unit]
   Description=MP3 Player Backend FastAPI Service
   After=network.target

   [Service]
   User=youruser
   WorkingDirectory=/home/youruser/Mp3Player/server
   ExecStart=/home/youruser/Mp3Player/server/venv/bin/uvicorn main:app --host 0.0.0.0 --port 8000
   Restart=always
   RestartSec=5

   [Install]
   WantedBy=multi-user.target
   ```

3. Enable and start the service:
   ```bash
   sudo systemctl daemon-reload
   sudo systemctl enable mp3player.service
   sudo systemctl start mp3player.service
   ```

4. Check the service status:
   ```bash
   sudo systemctl status mp3player.service
   ```

---

## 5. Tailscale Connection with Android App

1. Check your server's Tailscale IP:
   ```bash
   tailscale ip -4
   ```
2. In the Android App **Settings**, enter:
   ```
   http://100.x.y.z:8000
   ```
   The plain IP address works too; the app then uses `http` and port 8000.
   Now the app can stream, download, and analyze song sections from anywhere (home Wi-Fi or mobile data).

---

## 6. Password

Without a password, anyone who can reach port 8000 can search, download and run GPU analyses on your server. On a shared network, such as a dorm's Wi-Fi, set one:

```bash
cd /path/to/server
nano password.txt          # one line with the password
chmod 600 password.txt
sudo systemctl restart mp3player.service
```

Then enter the same password in the app under **Settings**, below the server address. Delete the file and restart to go back to no password. The environment variable `MP3PLAYER_PASSWORD` works too.

> The app talks plain `http`, so on Wi-Fi without Tailscale someone skilled could read the password along the way. Pick one you use nowhere else, use the Tailscale address when you can, and do not forward the port on your router.

---

## 7. yt-dlp updates itself

YouTube changes often, and an old `yt-dlp` then fails on more and more songs. Every night between 3 and 6 the server looks for a new version that is at least a day old. It installs it in a folder of its own (`ytdlp/`), downloads three test songs with it, and only switches if that goes at least as well as with the current version. It restarts itself when no one is using it.

```bash
cat ytdlp/updates.log                        # what it did
venv/bin/python ytdlp_updater.py             # look for an update now
venv/bin/python ytdlp_updater.py rollback    # go back to the version before
```

`http://YOUR_SERVER_IP:8000/` shows the version in use. Set the environment variable `YTDLP_AUTO_UPDATE=off` to turn this off.
