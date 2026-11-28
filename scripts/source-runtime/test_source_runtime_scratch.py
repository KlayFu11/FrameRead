import os
import pathlib
import subprocess
import sys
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

    def test_prepare_task_scratch_clears_existing_files_for_inspect_then_download(self):
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            scratch = task / "work"
            scratch.mkdir()
            (scratch / "stale.bin").write_bytes(b"stale")
            prepared = source_runtime.prepare_task_scratch(task, os.getuid())
            self.assertEqual(prepared, scratch)
            self.assertEqual(list(scratch.iterdir()), [])

    def test_task_root_temporarily_allows_traversal_then_restores_mode(self):
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            task.chmod(0o700)
            original = source_runtime.allow_task_traversal(task)
            self.assertEqual(original, 0o700)
            self.assertEqual(task.stat().st_mode & 0o777, 0o711)
            source_runtime.restore_task_mode(task, original)
            self.assertEqual(task.stat().st_mode & 0o777, 0o700)

    def test_worker_cannot_write_task_root_and_uid1000_can_clean_restored_scratch(self):
        if os.geteuid() != 0:
            self.skipTest("requires root to model the container worker ownership")
        with tempfile.TemporaryDirectory() as directory:
            base = pathlib.Path(directory)
            os.chown(base, 1000, 1000)
            base.chmod(0o711)
            task = base / "task"
            task.mkdir()
            os.chown(task, 1000, 1000)
            task.chmod(0o700)
            original_mode = source_runtime.allow_task_traversal(task)
            scratch = source_runtime.prepare_task_scratch(task)
            nested = scratch / "nested"
            nested.mkdir()
            payload = nested / "payload.bin"
            payload.write_bytes(b"payload")
            outside = base / "outside.bin"
            outside.write_bytes(b"outside")
            link = scratch / "outside-link"
            link.symlink_to(outside)
            os.chown(nested, 65534, 65534)
            os.chown(payload, 65534, 65534)
            os.lchown(link, 65534, 65534)

            allowed = subprocess.run(
                ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", sys.executable,
                 "-c", "import pathlib, sys; pathlib.Path(sys.argv[1]).write_bytes(b'worker')", str(scratch / "worker.bin")],
                capture_output=True, text=True, check=False)
            self.assertEqual(allowed.returncode, 0, allowed.stderr)
            self.assertEqual((scratch / "worker.bin").read_bytes(), b"worker")
            denied = subprocess.run(
                ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", sys.executable,
                 "-c", "import pathlib, sys; pathlib.Path(sys.argv[1]).write_bytes(b'x')", str(task / "blocked")],
                capture_output=True, text=True, check=False)
            self.assertNotEqual(denied.returncode, 0)

            source_runtime.restore_task_scratch(scratch, 1000, 1000)
            self.assertEqual((scratch.stat().st_uid, scratch.stat().st_gid), (1000, 1000))
            self.assertEqual(scratch.stat().st_mode & 0o777, 0o700)
            self.assertEqual((nested.stat().st_uid, nested.stat().st_gid), (1000, 1000))
            self.assertEqual(nested.stat().st_mode & 0o777, 0o700)
            self.assertEqual((payload.stat().st_uid, payload.stat().st_gid), (1000, 1000))
            self.assertEqual(payload.stat().st_mode & 0o777, 0o600)
            self.assertEqual((os.lstat(link).st_uid, os.lstat(link).st_gid), (1000, 1000))
            self.assertEqual(outside.read_bytes(), b"outside")

            source_runtime.restore_task_mode(task, original_mode)
            self.assertEqual(task.stat().st_mode & 0o777, 0o700)
            cleanup_script = (
                "import os, pathlib, sys\n"
                "root=pathlib.Path(sys.argv[1])\n"
                "for base, dirs, files in os.walk(root, topdown=False, followlinks=False):\n"
                "    for name in files:\n"
                "        pathlib.Path(base, name).unlink()\n"
                "    for name in dirs:\n"
                "        child=pathlib.Path(base, name)\n"
                "        child.unlink() if child.is_symlink() else child.rmdir()\n"
                "root.rmdir()\n"
            )
            cleanup = subprocess.run(
                ["setpriv", "--reuid=1000", "--regid=1000", "--clear-groups", sys.executable,
                 "-c", cleanup_script, str(task)], capture_output=True, text=True, check=False)
            self.assertEqual(cleanup.returncode, 0, cleanup.stderr)
            self.assertFalse(task.exists())
            self.assertEqual(outside.read_bytes(), b"outside")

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

    def test_publish_download_restores_published_file_to_task_owner(self):
        if os.geteuid() != 0:
            self.skipTest("requires root to model the container worker ownership")
        with tempfile.TemporaryDirectory() as directory:
            task = pathlib.Path(directory)
            scratch = source_runtime.prepare_task_scratch(task, 65534)
            (scratch / "video.mp4").write_bytes(b"final")
            result = source_runtime.publish_download(scratch, "video.mp4", 100, 1000, task)
            self.assertEqual(result, {"ok": True, "file": "video.mp4"})
            target = task / "video.mp4"
            self.assertEqual((target.stat().st_uid, target.stat().st_gid), (os.getuid(), os.getgid()))
            self.assertEqual(target.stat().st_mode & 0o777, 0o600)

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
