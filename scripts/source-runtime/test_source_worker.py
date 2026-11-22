import pathlib
import subprocess
import tempfile
import time
import unittest

from source_worker import validate_video


class DownloadedVideoTest(unittest.TestCase):
    def test_actual_video_stream_is_required_even_with_an_mp4_suffix(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "video.mp4"
            path.write_bytes(b"this is not a video")
            self.assertFalse(validate_video(path, time.time() + 10))
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "anullsrc", "-t", "0.1", "-y", str(path)],
                           check=True, timeout=10, capture_output=True)
            self.assertFalse(validate_video(path, time.time() + 10))
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=16x16:d=0.1", "-y", str(path)],
                           check=True, timeout=10, capture_output=True)
            self.assertTrue(validate_video(path, time.time() + 10))


if __name__ == "__main__":
    unittest.main()
