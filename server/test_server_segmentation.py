import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from segmentation_engine import (
    estimate_optimal_k_laplacian,
    segment_laplacian_clustering,
    segment_audio_smart
)

class TestServerSegmentation(unittest.TestCase):

    def setUp(self):
        base_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        self.sample_audio = os.path.join(base_dir, "audio_experiments", "downloads", "track_e45a7029.mp3")
        if not os.path.exists(self.sample_audio):
            self.sample_audio = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sample.mp3")

    def test_estimate_optimal_k(self):
        import numpy as np
        # Construct synthetic block affinity matrix for 4 clusters
        block = np.ones((20, 20))
        R = np.kron(np.eye(4), block)
        k = estimate_optimal_k_laplacian(R, min_k=3, max_k=8)
        self.assertGreaterEqual(k, 3)
        self.assertLessEqual(k, 8)
        print(f"Optimal k test passed: k = {k}")

    def test_cpu_tier1_segmentation(self):
        if not os.path.exists(self.sample_audio):
            self.skipTest("Sample audio file not found, skipping integration test.")
            
        print("Testing Tier 1 CPU Laplacian Spectral Clustering on sample...")
        secs, bpm, tier = segment_audio_smart(
            self.sample_audio,
            max_duration_sec=60.0,
            force_deep=False,
            min_segment_sec=10.0
        )
        self.assertEqual(tier, "cpu_laplacian_spectral_v2")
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
        self.assertEqual(tier, "gpu_hdemucs_ecapa_v2")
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
        
        # Verify that GPU tier retains identical segment boundaries to Laplacian CPU tier
        secs_cpu, _, _ = segment_audio_smart(self.sample_audio, max_duration_sec=60.0, force_deep=False, min_segment_sec=10.0)
        self.assertEqual(len(secs), len(secs_cpu))
        for g, c in zip(secs, secs_cpu):
            self.assertEqual(g["start_ms"], c["start_ms"])
            self.assertEqual(g["end_ms"], c["end_ms"])
            self.assertEqual(g["type"], c["type"])
            self.assertEqual(g["label"], c["label"])
        print("Verified: GPU Tier boundaries are 100% identical to Laplacian CPU Tier!")

if __name__ == "__main__":
    unittest.main()
