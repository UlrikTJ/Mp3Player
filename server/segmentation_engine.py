"""
server/segmentation_engine.py
Modular Audio Segmentation & Musical Structure Engine for Mp3Player Server

Features:
1. Tier 1 (CPU Default): Foote novelty over timbre, harmony and a Laplacian repetition embedding
   (ISMIR 2014) finds the section boundaries; comparing every section with every other one finds
   the repeats. (Runs in a few seconds, 0 model weights required).
2. Tier 2 (GPU / Deep Learning): Meta HDEMUCS 4-stem separation + SpeechBrain ECAPA-TDNN
   (192-dim neural voiceprints) for authentic artist timbre identification (Solo vs Duet).
3. Seamless Audio Section Stitcher: Equal-power cosine crossfades (cos^2 + sin^2 = 1.0)
   on non-contiguous segment jumps, 0-crossfade pass-through on contiguous segments.
"""

import os
import sys

if hasattr(sys.stdout, 'reconfigure'):
    try:
        sys.stdout.reconfigure(encoding='utf-8')
    except Exception:
        pass
if hasattr(sys.stderr, 'reconfigure'):
    try:
        sys.stderr.reconfigure(encoding='utf-8')
    except Exception:
        pass

import math
from typing import List, Dict, Tuple, Optional
import numpy as np
import scipy.ndimage
import scipy.signal
import scipy.linalg
import scipy.sparse.csgraph
import librosa
from sklearn.cluster import AgglomerativeClustering, KMeans

# The app compares the version at the end to offer a new analysis for older results: raise it
# (and CURRENT_ALGORITHM_VERSION in MusicViewModel.kt) whenever the sections change noticeably.
TIER_CPU = "cpu_laplacian_spectral_v3"
TIER_GPU = "gpu_hdemucs_ecapa_v3"

HOP_LENGTH = 512
KERNEL_BEATS = 24
DEFAULT_MIN_SEGMENT_SEC = 10.0

def get_audio_duration_ms(audio_path: str) -> int:
    return int(librosa.get_duration(path=audio_path) * 1000)

def _zscore(x: np.ndarray) -> np.ndarray:
    return (x - x.mean(axis=1, keepdims=True)) / (x.std(axis=1, keepdims=True) + 1e-6)

def _unit_columns(x: np.ndarray) -> np.ndarray:
    return x / (np.linalg.norm(x, axis=0, keepdims=True) + 1e-9)

def _beat_features(y: np.ndarray, sr: int) -> Tuple[Dict[str, np.ndarray], np.ndarray, float]:
    """
    Describes the sound of every beat. Column j covers times[j]..times[j + 1], so times has one
    more entry than there are columns (the last one is the end of the song).
    """
    onset = librosa.onset.onset_strength(y=y, sr=sr, hop_length=HOP_LENGTH)
    tempo, beats = librosa.beat.beat_track(onset_envelope=onset, sr=sr, hop_length=HOP_LENGTH, trim=False)
    n_frames = len(onset)
    beats = np.unique(np.concatenate([[0], beats[(beats > 4) & (beats < n_frames - 4)]])).astype(int)
    times = np.append(librosa.frames_to_time(beats, sr=sr, hop_length=HOP_LENGTH), len(y) / sr)

    def per_beat(x, aggregate):
        return librosa.util.sync(x[:, :n_frames], beats, aggregate=aggregate)

    cqt = np.abs(librosa.cqt(y=y, sr=sr, hop_length=HOP_LENGTH, bins_per_octave=36, n_bins=36 * 7))
    chroma = librosa.feature.chroma_cqt(C=cqt, sr=sr, hop_length=HOP_LENGTH, bins_per_octave=36, n_octaves=7)
    mfcc = librosa.feature.mfcc(y=y, sr=sr, n_mfcc=20, hop_length=HOP_LENGTH)
    spectrum = np.abs(librosa.stft(y, hop_length=HOP_LENGTH))
    freqs = librosa.fft_frequencies(sr=sr)
    bands = np.vstack([
        librosa.amplitude_to_db(np.sqrt((spectrum[(freqs >= lo) & (freqs < hi)] ** 2).sum(axis=0)), ref=np.max)
        for lo, hi in ((20, 150), (150, 500), (500, 2000), (2000, 5000), (5000, 11025))
    ])
    rms = librosa.feature.rms(S=spectrum)

    features = {
        "cqt": per_beat(librosa.amplitude_to_db(cqt, ref=np.max), np.median),
        "chroma": per_beat(chroma, np.median),
        "mfcc": per_beat(mfcc, np.mean),
        "bands": per_beat(bands, np.mean),
        "loudness": per_beat(librosa.amplitude_to_db(rms, ref=np.max), np.mean),
        "rms": per_beat(rms / (rms.max() + 1e-9), np.mean),
    }
    return features, times, float(np.mean(tempo))

def _repetition_embedding(features: Dict[str, np.ndarray], n_components: int = 5) -> np.ndarray:
    """
    Laplacian embedding of the repetition graph (McFee & Ellis, ISMIR 2014): beats that belong to
    the same repeated part of the song get similar columns.
    """
    stacked = librosa.feature.stack_memory(features["cqt"], n_steps=4, mode="edge")
    try:
        repeats = librosa.segment.recurrence_matrix(stacked, width=3, mode="affinity", sym=True)
    except librosa.util.exceptions.ParameterError: # silence or a perfect loop: no distances to scale by
        repeats = np.zeros((stacked.shape[1], stacked.shape[1]))
    repeats = librosa.segment.timelag_filter(scipy.ndimage.median_filter)(repeats, size=(1, 7))
    # Neighbouring beats are linked too, more strongly the more alike they sound
    step = np.sum(np.diff(features["mfcc"], axis=1) ** 2, axis=0)
    link = np.exp(-step / (np.median(step) + 1e-9))
    path = np.diag(link, 1) + np.diag(link, -1)
    deg_repeats, deg_path = repeats.sum(axis=1), path.sum(axis=1)
    mu = deg_path.dot(deg_repeats + deg_path) / (np.sum((deg_repeats + deg_path) ** 2) + 1e-9)
    laplacian = scipy.sparse.csgraph.laplacian(mu * repeats + (1 - mu) * path, normed=True)
    _, vectors = scipy.linalg.eigh(laplacian, subset_by_index=[0, n_components - 1])
    vectors = scipy.ndimage.median_filter(vectors, size=(9, 1))
    return (vectors / (np.linalg.norm(vectors, axis=1, keepdims=True) + 1e-9)).T

def _novelty(x: np.ndarray, half: int = KERNEL_BEATS) -> np.ndarray:
    """Foote novelty: how much the `half` beats after each beat differ from the `half` beats before it."""
    x = _unit_columns(x)
    similarity = np.pad(x.T @ x, half, mode="edge")
    taper = scipy.signal.windows.gaussian(2 * half, half / 2)
    kernel = np.outer(taper, taper) * np.kron([[1, -1], [-1, 1]], np.ones((half, half)))
    curve = np.array([
        np.sum(similarity[j:j + 2 * half, j:j + 2 * half] * kernel) for j in range(x.shape[1])
    ])
    curve = np.maximum(curve, 0)
    return curve / (curve.max() + 1e-9)

def _find_boundaries(features: Dict[str, np.ndarray], times: np.ndarray, min_segment_sec: float) -> List[int]:
    """Beats where a new section starts, plus the end of the song."""
    n_beats = len(times) - 1
    timbre = np.vstack([_zscore(features["mfcc"]) * 0.7, _zscore(features["bands"]) * 1.2])
    curve = (_novelty(timbre)
             + 0.3 * _novelty(_zscore(features["chroma"]))
             + 0.4 * _novelty(_repetition_embedding(features)))
    curve /= curve.max() + 1e-9
    beat_sec = float(np.median(np.diff(times)))
    peaks, _ = scipy.signal.find_peaks(
        curve, height=0.1, prominence=0.07, distance=max(2, int(min_segment_sec / beat_sec)))
    return [0] + [int(p) for p in peaks if times[p] > 3 and times[-1] - times[p] > 3] + [n_beats]

def _group_repeats(features: Dict[str, np.ndarray], segments: List[Tuple[int, int]]) -> np.ndarray:
    """Gives sections that sound like the same musical part the same group number."""
    n = len(segments)
    if n < 2:
        return np.zeros(n, dtype=int)
    x = _unit_columns(np.vstack([
        _zscore(features["chroma"]), _zscore(features["mfcc"]) * 0.5, _zscore(features["bands"]) * 0.8]))
    similarity = x.T @ x
    distance = np.zeros((n, n))
    for i in range(n):
        for j in range(i + 1, n):
            (a, b), (c, d) = sorted((segments[i], segments[j]), key=lambda s: s[1] - s[0])
            length = b - a
            block = similarity[a:b, c:d]
            # Compare beat by beat, at the position where the shorter section fits the longer one best
            best = max(np.trace(block, offset=o) / length for o in range(d - c - length + 1))
            distance[i, j] = distance[j, i] = 1 - best
    return AgglomerativeClustering(
        n_clusters=None, metric="precomputed", linkage="average", distance_threshold=0.6
    ).fit_predict(distance)

def _classify_sections(
    features: Dict[str, np.ndarray],
    times: np.ndarray,
    segments: List[Tuple[int, int]],
    groups: np.ndarray
) -> List[str]:
    """Names each section from how loud and bright it is, how often its group returns, and where it is."""
    total = times[-1]
    energy_curve = (_zscore(features["loudness"])[0] + _zscore(features["bands"])[2:].mean(axis=0)) / 2
    energy = np.array([energy_curve[a:b].mean() for a, b in segments])
    length = np.array([times[b] - times[a] for a, b in segments])
    middle = np.array([(times[a] + times[b]) / 2 / total for a, b in segments])

    returns, chorus_score = {}, {}
    for g in set(groups):
        members = np.where(groups == g)[0]
        weight = length[members] / length[members].sum()
        returns[g] = sum(1 for i in members if i == 0 or groups[i - 1] != g)
        # A chorus is energetic, keeps coming back, fills about a third of the song and leans to its end
        chorus_score[g] = (0.6 * np.sum(energy[members] * weight)
                           + 0.45 * min(returns[g], 4)
                           - abs(length[members].sum() / total - 0.35)
                           + 0.8 * np.sum(middle[members] * weight))
    best_score = max(chorus_score.values())

    types = []
    for i, g in enumerate(groups):
        if chorus_score[g] == best_score or (chorus_score[g] > best_score - 0.3 and energy[i] > 0.5):
            types.append("CHORUS")
        elif returns[g] < 2 and 0.5 < middle[i] < 0.85:
            types.append("BRIDGE")
        else:
            types.append("VERSE")

    if len(segments) > 1:
        for i, (_, end) in enumerate(segments[:-1]):
            if times[end] > 25 or (i > 0 and energy[i] >= energy.mean() + 0.3):
                break
            types[i] = "INTRO"
        if length[-1] <= 33 and (energy[-1] < energy.mean() or length[-1] < 12):
            types[-1] = "OUTRO"
    return types

def segment_song_structure(
    y: np.ndarray,
    sr: int,
    min_segment_sec: float = DEFAULT_MIN_SEGMENT_SEC
) -> Tuple[List[Dict], float]:
    """
    Splits a song into sections on the CPU and names them (INTRO, VERSE, CHORUS, BRIDGE, OUTRO):
    1. Boundaries: peaks in how much timbre, harmony and repetition pattern change (Foote novelty).
    2. Repeats: every section is compared with every other one, so a returning chorus is recognised.
    3. Names: from energy, number of repeats and position in the song.
    The weights were tuned on 24 annotated songs from SongFormBench and checked on 24 others.
    Returns: (sections, bpm)
    """
    features, times, bpm = _beat_features(y, sr)
    if len(times) <= 16:
        segments, types = [(0, len(times) - 1)], ["VERSE"]
    else:
        bounds = _find_boundaries(features, times, min_segment_sec)
        segments = list(zip(bounds[:-1], bounds[1:]))
        types = _classify_sections(features, times, segments, _group_repeats(features, segments))
        while types[:2] == ["INTRO", "INTRO"]:
            segments[:2] = [(segments[0][0], segments[1][1])]
            types.pop(0)

    sections = []
    counts = {"VERSE": 0, "CHORUS": 0, "BRIDGE": 0}
    for i, ((a, b), stype) in enumerate(zip(segments, types)):
        label = stype.capitalize()
        if stype in counts:
            counts[stype] += 1
            if types.count(stype) > 1 or stype != "BRIDGE":
                label = f"{label} {counts[stype]}"
        if len(segments) == 1:
            label = "Full Track"
        start_ms, end_ms = int(times[a] * 1000), int(times[b] * 1000)
        energy = round(float(features["rms"][0, a:b].mean()), 3)
        has_singer = stype in counts
        sections.append({
            "index": i,
            "label": label,
            "type": stype,
            "start_ms": start_ms,
            "end_ms": end_ms,
            "duration_ms": end_ms - start_ms,
            "singer_id": 1 if has_singer else None,
            "singer_name": "Solo Artist" if has_singer else None,
            "vocal_energy": energy,
            "beat_energy": energy
        })
    return sections, bpm

def extract_neural_artist_identities(
    vocals_audio: np.ndarray,
    sr: int,
    sec_stats: List[Tuple],
    med_vocal: float,
    device: str = "cuda"
) -> List[Optional[str]]:
    """
    Uses SpeechBrain ECAPA-TDNN neural speaker recognition model (192-dim voiceprints)
    to identify artists from isolated acappella sections.
    Detects Solo Artist vs Duet (Artist 1 vs Artist 2).
    """
    try:
        import torch
        import torchaudio
        from speechbrain.inference.speaker import EncoderClassifier
        
        resampler = torchaudio.transforms.Resample(orig_freq=sr, new_freq=16000)
        vocals_t = torch.tensor(vocals_audio).float()
        vocals_16k = resampler(vocals_t).unsqueeze(0).to(device)
        
        dev_str = device if device != "cuda" else "cuda:0"
        classifier = EncoderClassifier.from_hparams(
            source="speechbrain/spkrec-ecapa-voxceleb",
            run_opts={"device": dev_str}
        )
        
        sec_embeddings = []
        vocal_indices = []
        
        for idx, (s_sec, e_sec, avg_vocal, _, _, _) in enumerate(sec_stats):
            if avg_vocal > med_vocal * 0.7:
                s_samp = int(s_sec * 16000)
                e_samp = min(vocals_16k.shape[-1], int(e_sec * 16000))
                if e_samp - s_samp >= 16000 * 1.5:
                    chunk = vocals_16k[:, s_samp:e_samp]
                    with torch.no_grad():
                        emb = classifier.encode_batch(chunk).squeeze().cpu().numpy()
                        emb = emb / (np.linalg.norm(emb) + 1e-6)
                        sec_embeddings.append(emb)
                        vocal_indices.append(idx)
                        
        if len(sec_embeddings) < 2:
            return [("Solo Artist" if s[2] > med_vocal * 0.7 else None) for s in sec_stats]
            
        embs = np.vstack(sec_embeddings)
        kmeans = KMeans(n_clusters=2, random_state=42, n_init=5)
        labels = kmeans.fit_predict(embs)
        
        c0 = embs[labels == 0]
        c1 = embs[labels == 1]
        mean_c0 = np.mean(c0, axis=0)
        mean_c1 = np.mean(c1, axis=0)
        mean_c0 /= (np.linalg.norm(mean_c0) + 1e-6)
        mean_c1 /= (np.linalg.norm(mean_c1) + 1e-6)
        inter_sim = float(np.dot(mean_c0, mean_c1))
        
        # If inter-cluster centroid similarity >= 0.65, same singer timbre -> Solo Artist
        # If < 0.65, two distinct singers -> Duet (Artist 1 vs Artist 2)
        is_duet = inter_sim < 0.65 and len(c0) >= 1 and len(c1) >= 1
        
        artist_tags = [None] * len(sec_stats)
        for i, idx in enumerate(vocal_indices):
            if is_duet:
                artist_tags[idx] = f"Artist {labels[i] + 1}"
            else:
                artist_tags[idx] = "Solo Artist"
                
        for idx, s in enumerate(sec_stats):
            if artist_tags[idx] is None and s[2] > med_vocal * 0.7:
                artist_tags[idx] = "Artist 1" if is_duet else "Solo Artist"
                
        try:
            del classifier
            del vocals_16k
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
        except Exception:
            pass

        return artist_tags
    except Exception as e:
        print(f"[WARN] ECAPA-TDNN speaker embedding skipped ({e}), falling back to Solo Artist.")
        return [("Solo Artist" if s[2] > med_vocal * 0.7 else None) for s in sec_stats]

def separate_audio_stems_gpu(
    audio_path: str,
    max_duration_sec: float = 300.0,
    device: Optional[str] = None
) -> Dict[str, np.ndarray]:
    """
    Separates audio into 4 stems ('drums', 'bass', 'other', 'vocals')
    using PyTorch HDEMUCS neural network running on CUDA GPU.
    """
    import torch
    import torchaudio
    
    if device is None:
        device = "cuda" if torch.cuda.is_available() else "cpu"
        
    print(f"[INFO] Loading PyTorch HDEMUCS neural network on device: {device}...")
    bundle = torchaudio.pipelines.HDEMUCS_HIGH_MUSDB
    model = bundle.get_model().to(device)
    model.eval()
    
    waveform, sr = torchaudio.load(audio_path)
    if sr != bundle.sample_rate:
        resampler = torchaudio.transforms.Resample(sr, bundle.sample_rate)
        waveform = resampler(waveform)
        sr = bundle.sample_rate
        
    max_samples = int(max_duration_sec * sr)
    if waveform.shape[1] > max_samples:
        waveform = waveform[:, :max_samples]
        
    if waveform.shape[0] == 1:
        waveform = waveform.repeat(2, 1)
    elif waveform.shape[0] > 2:
        waveform = waveform[:2, :]
        
    chunk_len = sr * 10
    overlap = sr * 1
    step = chunk_len - overlap
    total_len = waveform.shape[1]
    
    separated = torch.zeros(4, 2, total_len)
    weight = torch.zeros(total_len)
    
    print(f"[INFO] Running deep learning source separation across {total_len / sr:.0f}s...")
    with torch.no_grad():
        for start in range(0, total_len, step):
            end = min(start + chunk_len, total_len)
            chunk = waveform[:, start:end].unsqueeze(0).to(device)
            actual_len = end - start
            if actual_len < chunk_len:
                chunk = torch.nn.functional.pad(chunk, (0, chunk_len - actual_len))
                
            out_chunk = model(chunk).squeeze(0).cpu()
            window = torch.ones(actual_len)
            fade_len = min(overlap, actual_len // 2)
            if start > 0 and fade_len > 0:
                window[:fade_len] = torch.linspace(0, 1, fade_len)
            if end < total_len and fade_len > 0:
                window[-fade_len:] = torch.linspace(1, 0, fade_len)
                
            separated[:, :, start:end] += out_chunk[:, :, :actual_len] * window
            weight[start:end] += window
            
    weight = weight.clamp(min=1e-6)
    separated /= weight.unsqueeze(0).unsqueeze(0)
    
    stems = {}
    sources = ['drums', 'bass', 'other', 'vocals']
    for idx, src in enumerate(sources):
        mono = separated[idx].mean(dim=0).numpy()
        stems[src] = mono
        
    stems["sr"] = sr
    print("[SUCCESS] GPU Source separation complete!")
    try:
        del model
        del waveform
        del separated
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
    except Exception:
        pass
    return stems

def enrich_sections_with_gpu_vocals(
    sections: List[Dict],
    audio_path: str,
    max_duration_sec: float = 300.0,
    device: Optional[str] = None
) -> List[Dict]:
    """
    Given structural sections computed by segment_song_structure,
    uses PyTorch HDEMUCS to isolate pure vocals and SpeechBrain ECAPA-TDNN to
    extract 192-dim voiceprints for authentic singer tagging (Solo vs Duet).
    Guarantees that segment cuts and boundaries remain 100% identical to the CPU tier.
    """
    import torch
    eff_dev = device or ("cuda" if torch.cuda.is_available() else "cpu")
    
    stems = separate_audio_stems_gpu(audio_path, max_duration_sec=max_duration_sec, device=eff_dev)
    sr = stems["sr"]
    vocals = stems["vocals"]
    total_samples = len(vocals)
    
    sec_stats = []
    for s in sections:
        s_sec = s["start_ms"] / 1000.0
        e_sec = s["end_ms"] / 1000.0
        s_samp = max(0, int(s_sec * sr))
        e_samp = min(total_samples, int(e_sec * sr))
        if e_samp > s_samp:
            chunk = vocals[s_samp:e_samp]
            rms_val = float(np.sqrt(np.mean(chunk**2)))
        else:
            rms_val = 0.0
        sec_stats.append((s_sec, e_sec, rms_val, 0.0, 0, 0))
        
    all_rms = [stat[2] for stat in sec_stats]
    max_rms = max(all_rms) if all_rms and max(all_rms) > 0 else 1.0
    norm_stats = [(s[0], s[1], s[2] / max_rms, 0.0, 0, 0) for s in sec_stats]
    med_vocal = float(np.median([s[2] for s in norm_stats])) if norm_stats else 0.25
    
    artist_tags = extract_neural_artist_identities(vocals, sr, norm_stats, med_vocal, device=eff_dev)
    
    for idx, s in enumerate(sections):
        v_norm = norm_stats[idx][2]
        s["vocal_energy"] = round(v_norm, 3)
        tag = artist_tags[idx]
        
        # If intro or outro has low vocal energy, mark as instrumental (no singer)
        if s["type"] in ("INTRO", "OUTRO") and v_norm <= med_vocal * 0.8:
            s["singer_name"] = None
            s["singer_id"] = None
        elif v_norm <= 0.20:
            s["singer_name"] = None
            s["singer_id"] = None
        else:
            s["singer_name"] = tag
            if tag in ("Artist 1", "Solo Artist"):
                s["singer_id"] = 1
            elif tag == "Artist 2":
                s["singer_id"] = 2
            else:
                s["singer_id"] = None

    try:
        del stems
        del vocals
        if torch.cuda.is_available():
            torch.cuda.empty_cache()
        import gc
        gc.collect()
    except Exception:
        pass
        
    return sections

def segment_audio_smart(
    audio_path: str,
    max_duration_sec: float = 300.0,
    force_deep: bool = False,
    min_segment_sec: float = DEFAULT_MIN_SEGMENT_SEC
) -> Tuple[List[Dict], float, str]:
    """
    Intelligent dual-tier dispatcher:
    1. Always runs segment_song_structure on the CPU as the structural segment finder
       (guaranteeing consistent, musically sound boundaries across all tiers).
    2. If force_deep=True:
       Enriches those segments with GPU HDEMUCS vocal isolation & SpeechBrain ECAPA-TDNN voiceprints.
    3. Otherwise:
       Returns the Tier 1 sections directly, in a few seconds on CPU.
    Returns: (sections, bpm, tier_used)
    """
    print("[INFO] Computing song sections on the CPU...")
    y, sr = librosa.load(audio_path, sr=22050, duration=max_duration_sec)
    sections, bpm = segment_song_structure(y, sr, min_segment_sec=min_segment_sec)

    if force_deep:
        try:
            import torch
            if torch.cuda.is_available():
                print("[INFO] Enriching sections with Tier 2 GPU HDEMUCS + ECAPA-TDNN Voiceprints...")
                sections = enrich_sections_with_gpu_vocals(
                    sections=sections,
                    audio_path=audio_path,
                    max_duration_sec=max_duration_sec,
                    device="cuda"
                )
                return sections, bpm, TIER_GPU
            else:
                print("[WARN] GPU requested but CUDA is not available on this host. Falling back to Tier 1 CPU.")
        except Exception as e:
            print(f"[WARN] Tier 2 GPU analysis encountered error ({e}), falling back to Tier 1 CPU sections...")

    return sections, bpm, TIER_CPU
