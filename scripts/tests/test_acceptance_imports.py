import subprocess
import sys
import unittest
from pathlib import Path


class AcceptanceImportsTest(unittest.TestCase):
    def test_acceptance_entrypoints_do_not_shadow_standard_platform(self):
        directory = Path(__file__).resolve().parents[1] / 'acceptance'
        result = subprocess.run(
            [sys.executable, '-c',
             'import platform; from pathlib import Path; '
             'assert callable(platform.system); '
             'assert not Path(platform.__file__).resolve().is_relative_to(Path.cwd())'],
            cwd=directory, capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == '__main__':
    unittest.main()
