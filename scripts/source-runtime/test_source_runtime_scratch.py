import os
import pathlib
import tempfile
import unittest

import source_runtime


class SourceRuntimeScratchTest(unittest.TestCase):
    def test_prepare_task_scratch_is_private_and_owned_by_worker(self):
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            scratch = source_runtime.prepare_task_scratch(task, os.getuid())
            self.assertEqual(scratch, task / "work")
            self.assertEqual(scratch.stat().st_mode & 0o777, 0o700)
            self.assertEqual(scratch.stat().st_uid, os.getuid())

    def test_prepare_task_scratch_rejects_nonempty_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            scratch = task / "work"
            scratch.mkdir()
            (scratch / "stale.bin").write_bytes(b"stale")
            with self.assertRaises(ValueError):
                source_runtime.prepare_task_scratch(task, os.getuid())

    def test_publish_download_removes_intermediates_before_atomic_handoff(self):
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            scratch = source_runtime.prepare_task_scratch(task, os.getuid())
            (scratch / "video.mp4").write_bytes(b"final")
            (scratch / "video.fvideo.mp4").write_bytes(b"intermediate")
            result = source_runtime.publish_download(scratch, "video.mp4", 100, 1000, task)
            self.assertEqual(result, {"ok": True, "file": "video.mp4"})
            self.assertEqual((task / "video.mp4").read_bytes(), b"final")
            self.assertEqual(list(scratch.iterdir()), [])

    def test_publish_download_rejects_symlink_final(self):
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            scratch = source_runtime.prepare_task_scratch(task, os.getuid())
            target = task / "outside.bin"
            target.write_bytes(b"private")
            (scratch / "video.mp4").symlink_to(target)
            with self.assertRaises(ValueError):
                source_runtime.publish_download(scratch, "video.mp4", 100, 1000, task)


if __name__ == "__main__":
    unittest.main()
