import os
import sys
import unittest

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from segmentation_engine import (
    TIER_CPU,
    TIER_GPU,
    add_singing,
    group_voiceprints,
    segment_audio_smart,
    segment_song_structure
)
from vocal_activity import _to_ranges, listen_for_singing

SAMPLE_RATE = 22050

def make_part(seconds, chord, volume, bpm=120):
    """A chord with a drum hit on every beat; louder parts are also brighter."""
    t = np.arange(int(seconds * SAMPLE_RATE)) / SAMPLE_RATE
    rng = np.random.default_rng(int(chord[0]))
    y = sum(np.sin(2 * np.pi * f * h * t) / h for f in chord for h in (1, 2, 3)) * 0.05
    y += volume * 0.05 * rng.standard_normal(len(t))
    for beat in np.arange(0, seconds, 60 / bpm):
        a = int(beat * SAMPLE_RATE)
        hit = np.hanning(1000) * np.sin(np.arange(1000) * 0.05)
        y[a:a + 1000] += hit[:len(y) - a]
    return y * volume

class TestServerSegmentation(unittest.TestCase):

    def setUp(self):
        base_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        self.sample_audio = os.path.join(base_dir, "audio_experiments", "downloads", "track_e45a7029.mp3")
        if not os.path.exists(self.sample_audio):
            self.sample_audio = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sample.mp3")

    def test_returning_parts_are_recognised(self):
        import numpy as np
        quiet, loud = (220.0, 261.6, 329.6), (293.7, 370.0, 440.0)
        song = np.concatenate([make_part(20, *part) for part in [(quiet, 0.3), (loud, 1.0)] * 3])
        secs, _ = segment_song_structure(song, SAMPLE_RATE)

        self.assertEqual([s["type"] for s in secs][1:], ["CHORUS", "VERSE", "CHORUS", "VERSE", "CHORUS"])
        self.assertEqual([s["label"] for s in secs if s["type"] == "CHORUS"], ["Chorus 1", "Chorus 2", "Chorus 3"])
        for s, expected_sec in zip(secs, range(0, 120, 20)):
            self.assertAlmostEqual(s["start_ms"] / 1000, expected_sec, delta=0.6) # at most about one beat off

    def test_silent_and_very_short_audio(self):
        import numpy as np
        for seconds in (1, 9, 60):
            for y in (np.zeros(seconds * SAMPLE_RATE), make_part(seconds, (220.0,), 1.0)):
                secs, bpm = segment_song_structure(y, SAMPLE_RATE)
                self.assertEqual(secs[0]["start_ms"], 0)
                self.assertEqual(secs[-1]["end_ms"], seconds * 1000)
                self.assertTrue(all(np.isfinite(s["vocal_energy"]) for s in secs) and np.isfinite(bpm))

    def test_cpu_tier1_segmentation(self):
        if not os.path.exists(self.sample_audio):
            self.skipTest("Sample audio file not found, skipping integration test.")
            
        print("Testing Tier 1 CPU segmentation on sample...")
        secs, bpm, tier = segment_audio_smart(
            self.sample_audio,
            max_duration_sec=60.0,
            force_deep=False,
            min_segment_sec=10.0
        )
        self.assertEqual(tier, TIER_CPU)
        self.assertGreater(bpm, 40.0)
        self.assertGreaterEqual(len(secs), 1)
        
        # Verify schema
        for s in secs:
            self.assertIn("index", s)
            self.assertIn("label", s)
            self.assertIn("type", s)
            self.assertIn("start_ms", s)
            self.assertIn("end_ms", s)
            self.assertGreater(s["end_ms"], s["start_ms"])
        print(f"Tier 1 passed! Found {len(secs)} sections, BPM: {bpm:.1f}")

    def test_singing_is_noted_per_section(self):
        types = ["INTRO", "VERSE", "CHORUS", "VERSE", "OUTRO"]
        sections = [{"type": t, "start_ms": i * 10000, "end_ms": (i + 1) * 10000} for i, t in enumerate(types)]
        sections[1]["end_ms"] = sections[2]["start_ms"] = 20010 # not on a step of 50 ms
        levels = np.arange(1000) % 10
        add_singing(sections, [(9000, 18000), (20500, 29000), (31000, 32000)], levels)
        self.assertEqual("".join(s["voice"] for s in sections), "".join(map(str, levels)), "no step is lost or doubled")
        self.assertEqual([len(s["voice"]) for s in sections], [200, 201, 199, 200, 200])
        self.assertEqual([s["singer_id"] for s in sections], [None, 1, 1, None, None])
        self.assertEqual([s["label"] for s in sections], ["Intro", "Verse 1", "Chorus 1", "Instrumental", "Outro"])

    def test_no_singing_in_music_without_a_voice(self):
        sr = 22050
        t = np.arange(20 * sr) / sr
        beat = np.random.default_rng(0).standard_normal(len(t)) * np.exp(-(t % 0.5) * 60)
        chord = sum(np.sin(2 * np.pi * f * t) for f in (110, 220, 277, 330)) * (0.6 + 0.4 * np.sin(2 * np.pi * t / 4))
        for name, y in {"band": 0.05 * chord + 0.3 * beat, "silence": 0 * t, "very short": beat[:300], "empty": beat[:0]}.items():
            for vocals in (None, 0.001 * y):
                with self.subTest(name, separated=vocals is not None):
                    singing, levels = listen_for_singing(y, sr, vocals)
                    self.assertEqual((singing, int(levels.sum()), len(levels)), ([], 0, len(y) * 20 // sr))

    def test_ranges_survive_short_dips_but_not_pauses(self):
        steps = [0.1] * 10 + [0.9] * 20 + [0.2] * 2 + [0.9] * 20 + [0.1] * 10 + [0.5, 0.9, 0.9, 0.9, 0.9, 0.5] + [0.1] * 5 + [0.9] * 2 + [0.1]
        self.assertEqual(_to_ranges(np.array(steps)), [(500, 2600), (3100, 3400)])

    def test_singers_are_told_apart(self):
        rng = np.random.default_rng(3)
        voices = np.linalg.qr(rng.standard_normal((192, 3)))[0].T
        def sing(who):
            p = np.stack([voices[w] + 0.05 * rng.standard_normal(192) for w in who])
            return p / np.linalg.norm(p, axis=1, keepdims=True)
        self.assertEqual(group_voiceprints(sing([1] * 12)).tolist(), [0] * 12)
        order = [2, 2, 2, 0, 0, 0, 2, 2, 1, 1, 1, 0]
        self.assertEqual(group_voiceprints(sing(order)).tolist(), [{2: 0, 0: 1, 1: 2}[w] for w in order])
        self.assertEqual(group_voiceprints(sing([1] * 11 + [0])).tolist(), [0] * 12, "one odd stretch is not a singer")
        self.assertEqual(group_voiceprints(sing([1])).tolist(), [0])

    def test_gpu_tier2_segmentation(self):
        try:
            import torch
            if not torch.cuda.is_available():
                self.skipTest("CUDA not available, skipping Tier 2 GPU test.")
        except ImportError:
            self.skipTest("PyTorch not installed, skipping Tier 2 GPU test.")

        if not os.path.exists(self.sample_audio):
            self.skipTest("Sample audio file not found, skipping integration test.")

        print("Testing Tier 2 GPU HDEMUCS + ECAPA-TDNN Voiceprints on sample...")
        secs, bpm, tier = segment_audio_smart(
            self.sample_audio,
            max_duration_sec=60.0,
            force_deep=True,
            min_segment_sec=10.0
        )
        self.assertEqual(tier, TIER_GPU)
        self.assertGreater(bpm, 40.0)
        self.assertGreaterEqual(len(secs), 1)
        for s in secs:
            self.assertIn("index", s)
            self.assertIn("label", s)
            self.assertIn("type", s)
            self.assertIn("start_ms", s)
            self.assertIn("end_ms", s)
            self.assertIn("singer_name", s)
        print(f"Tier 2 passed! Found {len(secs)} sections, BPM: {bpm:.1f}")
        
        # Verify that GPU tier retains identical segment boundaries to the CPU tier
        secs_cpu, _, _ = segment_audio_smart(self.sample_audio, max_duration_sec=60.0, force_deep=False, min_segment_sec=10.0)
        self.assertEqual(len(secs), len(secs_cpu))
        for g, c in zip(secs, secs_cpu):
            self.assertEqual(g["start_ms"], c["start_ms"])
            self.assertEqual(g["end_ms"], c["end_ms"])
        print("Verified: GPU Tier boundaries are 100% identical to the CPU Tier!")

if __name__ == "__main__":
    unittest.main()
