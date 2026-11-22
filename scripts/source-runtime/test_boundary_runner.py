import importlib.util
import json
import pathlib
import subprocess
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("boundary_runner", pathlib.Path(__file__).with_name("verify-boundary.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class BoundaryRunnerTest(unittest.TestCase):
    def exercise_cleanup(self, listing_available):
        def docker(*arguments, **kwargs):
            if arguments[0] == "inspect" and not kwargs.get("check", True):
                return subprocess.CompletedProcess(arguments, 1, "", "daemon unavailable")
            if arguments[0] == "inspect":
                return subprocess.CompletedProcess(arguments, 0, json.dumps([
                    {"Image": "controlled-image", "State": {"Running": False, "ExitCode": 0}}
                ]), "")
            if arguments[0] == "rm":
                return subprocess.CompletedProcess(arguments, 1, "", "delete acknowledgement unavailable")
            if arguments[:2] == ("container", "ls"):
                return subprocess.CompletedProcess(arguments, 0 if listing_available else 1, "", "")
            return subprocess.CompletedProcess(arguments, 0, "", "")

        with tempfile.TemporaryDirectory() as directory, patch.object(runner, "docker", side_effect=docker):
            return runner.run_container("controlled-image", pathlib.Path(directory), [])

    def test_daemon_failure_cannot_confirm_owned_container_cleanup(self):
        with self.assertRaisesRegex(RuntimeError, "frameread-boundary-"):
            self.exercise_cleanup(False)

    def test_successful_empty_listing_confirms_cleanup_after_lost_delete_acknowledgement(self):
        self.assertEqual(0, self.exercise_cleanup(True)["exitCode"])
