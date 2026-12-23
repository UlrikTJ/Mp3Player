"""
server/vocal_activity.py
Finds out when someone is singing.

Two small neural networks look at the spectrum of a song in steps of 50 ms: one at the separated voice (deep
analysis), one at the full mix (quick analysis). They were trained on songs with timed lyrics and need nothing but
NumPy to run. Their weights are in vocal_activity.npz.
"""

import os
from typing import Dict, List, Optional, Tuple

import librosa
import numpy as np

SAMPLE_RATE = 16000
STEP_SEC = 0.05
HOP = int(SAMPLE_RATE * STEP_SEC)

# Singing starts where the network is fairly sure and lasts until it is fairly sure of the opposite
SURE, UNSURE = 0.6, 0.35
SHORTEST_PAUSE_SEC = 0.15
SHORTEST_SINGING_SEC = 0.25

_weights: Optional[Dict[str, np.ndarray]] = None


def _load_weights() -> Dict[str, np.ndarray]:
    global _weights
    if _weights is None:
        path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "vocal_activity.npz")
        with np.load(path) as stored:
            _weights = {name: stored[name].astype(np.float32) for name in stored.files}
    return _weights


def _spectrum(y: np.ndarray, steps: int) -> np.ndarray:
    """Loudness (dB) in 64 frequency bands at every step."""
    mel = librosa.feature.melspectrogram(y=y, sr=SAMPLE_RATE, n_fft=1024, hop_length=HOP, n_mels=64, fmin=60, fmax=7600)
    return librosa.power_to_db(mel, ref=1.0, amin=1e-8, top_db=None)[:, :steps]


def _conv(x: np.ndarray, weight: np.ndarray, bias: np.ndarray, pad_bands: int, dilation: int = 1) -> np.ndarray:
    """Convolution of [channels, bands, steps] with a [out, channels, bands, steps] kernel; keeps the number of steps."""
    pad = (weight.shape[3] // 2) * dilation
    x = np.pad(x, ((0, 0), (pad_bands, pad_bands), (pad, pad)))
    span = (weight.shape[3] - 1) * dilation + 1
    windows = np.lib.stride_tricks.sliding_window_view(x, (weight.shape[2], span), axis=(1, 2))[..., ::dilation]
    return np.tensordot(weight, windows, axes=((1, 2, 3), (0, 3, 4))) + bias[:, None, None]


def _pool(x: np.ndarray) -> np.ndarray:
    channels, bands, steps = x.shape
    return x.reshape(channels, bands // 4, 4, steps).max(axis=2)


def _run_network(name: str, x: np.ndarray) -> np.ndarray:
    """How likely someone is singing (0..1) at every step."""
    w = {key.split(".", 1)[1]: value for key, value in _load_weights().items() if key.startswith(name + ".")}
    context, block, parts = 24, 2000, []
    for start in range(0, x.shape[2], block): # in blocks, so that long recordings do not need much memory
        first = max(0, start - context)
        h = x[:, :, first:start + block + context]
        h = _pool(np.maximum(_conv(h, w["w1"], w["b1"], 1), 0))
        h = _pool(np.maximum(_conv(h, w["w2"], w["b2"], 1), 0))
        h = np.maximum(_conv(h, w["w3"], w["b3"], 0), 0)
        h = h + np.maximum(_conv(h, w["w4"], w["b4"], 0, dilation=2), 0)
        h = h + np.maximum(_conv(h, w["w5"], w["b5"], 0, dilation=4), 0)
        score = _conv(h, w["w6"], w["b6"], 0)[0, 0]
        parts.append(score[start - first:][:block])
    return 1.0 / (1.0 + np.exp(-np.concatenate(parts)))


def _to_ranges(likely: np.ndarray) -> List[Tuple[int, int]]:
    """Turns the likelihood per step into [start, end] ranges in milliseconds."""
    ranges: List[List[int]] = []
    start = None
    for i, p in enumerate(likely):
        if start is None and p >= SURE:
            start = i
            while start > 0 and likely[start - 1] >= UNSURE and (not ranges or start > ranges[-1][1]):
                start -= 1
        elif start is not None and p < UNSURE:
            ranges.append([start, i])
            start = None
    if start is not None:
        ranges.append([start, len(likely)])

    merged: List[List[int]] = []
    for r in ranges:
        if merged and (r[0] - merged[-1][1]) * STEP_SEC < SHORTEST_PAUSE_SEC - 1e-6:
            merged[-1][1] = r[1]
        else:
            merged.append(r)
    step_ms = int(round(STEP_SEC * 1000))
    return [(a * step_ms, b * step_ms) for a, b in merged if (b - a) * STEP_SEC >= SHORTEST_SINGING_SEC - 1e-6]


def _prepare(y: np.ndarray, sr: int) -> np.ndarray:
    y = np.asarray(y, dtype=np.float32)
    return y if sr == SAMPLE_RATE else librosa.resample(y, orig_sr=sr, target_sr=SAMPLE_RATE, res_type="soxr_hq")


def _loudness(y: np.ndarray, steps: int) -> np.ndarray:
    """Level (dB) at every step."""
    y = np.pad(y[:steps * HOP], (0, max(0, steps * HOP - len(y))))
    return 20 * np.log10(np.sqrt(np.mean(y.reshape(steps, HOP) ** 2, axis=1) + 1e-12))


def listen_for_singing(
    mix: np.ndarray, sr: int, vocals: Optional[np.ndarray] = None
) -> Tuple[List[Tuple[int, int]], np.ndarray]:
    """
    Listens for singing in [mix] (mono, at [sr] Hz). Much more reliable with the separated [vocals] of the recording.

    Returns when someone sings, as [start, end] ranges in milliseconds, and how loud the voice is at every 50 ms step:
    from 0 (not heard) to 9 (as loud as this singer gets), 3 dB apart. The ranges span whole phrases, the levels also
    show the short pauses between words. Without [vocals] the levels only say how likely there is a voice.
    """
    mix = _prepare(mix, sr)
    steps = len(mix) // HOP
    silent = [], np.zeros(steps, dtype=int)
    if steps < 8:
        return silent
    level = np.percentile(_loudness(mix, steps), 95)
    if level < -70: # silence
        return silent
    spectra = [_spectrum(mix, steps)]
    if vocals is not None:
        vocals = _prepare(vocals, sr)[:len(mix)]
        spectra.insert(0, _spectrum(vocals, steps))
    x = np.clip((np.stack(spectra) - level + 30) / 20, -3, 2.5).astype(np.float32)
    likely = _run_network("mix" if vocals is None else "voice", x)

    singing = _to_ranges(likely)
    if not singing:
        return silent
    if vocals is None:
        return singing, np.rint(likely * 9).astype(int)
    loudness = _loudness(vocals, steps)
    step_ms = STEP_SEC * 1000
    sung = np.concatenate([loudness[int(a / step_ms):int(b / step_ms)] for a, b in singing])
    return singing, np.clip(np.rint((loudness - np.percentile(sung, 90)) / 3) + 9, 0, 9).astype(int)


def sung_ms(singing: List[Tuple[int, int]], start_ms: int, end_ms: int) -> int:
    """How much of the time between [start_ms] and [end_ms] someone sings."""
    return sum(max(0, min(b, end_ms) - max(a, start_ms)) for a, b in singing)


def levels_between(levels: np.ndarray, start_ms: int, end_ms: int) -> str:
    """The levels of all steps that begin between [start_ms] and [end_ms], as one digit each."""
    step_ms = int(round(STEP_SEC * 1000))
    return "".join(str(v) for v in levels[-(-start_ms // step_ms):-(-end_ms // step_ms)])
