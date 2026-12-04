import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[1] / "acceptance" / "prepare_env.py"
SPEC = importlib.util.spec_from_file_location("prepare_env", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class PrepareEnvironmentTest(unittest.TestCase):
    def test_legacy_only_configuration_preserves_absent_independent_keys(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            provider = root / "providers.env"
            provider.write_text("SILICONFLOW_API_KEY=legacy-test\nSILICONFLOW_BASE_URL=https://provider.example/v1\n", encoding="utf-8")
            output = root / ".env"
            result = subprocess.run([sys.executable, str(SCRIPT), str(provider), str(output),
                                     "--denied-networks", "172.27.192.1/32"],
                                    env={**os.environ, "WSL_DISTRO_NAME": "FrameRead-S12"}, capture_output=True)
            self.assertEqual(result.returncode, 0)
            values = MODULE.read_config(output)
            self.assertEqual(values["SILICONFLOW_API_KEY"], "legacy-test")
            self.assertEqual(values["SILICONFLOW_BASE_URL"], "https://provider.example/v1")
            for key in ["LLM_API_KEY", "ASR_API_KEY", "LLM_BASE_URL", "LLM_MODEL", "ASR_URL", "ASR_MODEL"]:
                self.assertNotIn(key, values)

    def test_hash_inside_value_is_preserved_and_trailing_comments_are_ignored(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "providers.env"
            source.write_text("LLM_API_KEY=sample#suffix # don't parse comment quotes\nASR_API_KEY='#quoted value'\nASR_MODEL= # comment\n", encoding="utf-8")
            self.assertEqual(MODULE.read_config(source), {
                "LLM_API_KEY": "sample#suffix", "ASR_API_KEY": "#quoted value", "ASR_MODEL": "",
            })

    def test_provider_values_are_preserved_and_infrastructure_secrets_are_fresh(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            provider = root / "providers.env"
            provider.write_text("LLM_API_KEY='test-$(touch never-run)'\nDB_PASSWORD=old-infrastructure\n", encoding="utf-8")
            output = root / ".env"
            result = subprocess.run([sys.executable, str(SCRIPT), str(provider), str(output),
                                     "--denied-networks", "172.27.192.1/32"],
                                    env={**os.environ, "WSL_DISTRO_NAME": "FrameRead-S12"}, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            values = MODULE.read_config(output)
            self.assertEqual(values["LLM_API_KEY"], "test-$(touch never-run)")
            self.assertNotEqual(values["DB_PASSWORD"], "old-infrastructure")
            self.assertGreaterEqual(len(values["DB_PASSWORD"]), 30)
            self.assertEqual(values["MINIO_ENDPOINT"], "http://127.0.0.1:19000")
            self.assertEqual(values["SOURCE_DENIED_NETWORKS"], "172.27.192.1/32")
            self.assertNotIn("test-", result.stdout + result.stderr)
            self.assertFalse((root / "never-run").exists())
            if os.name != "nt":
                self.assertEqual(output.stat().st_mode & 0o777, 0o600)

    def test_existing_environment_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            provider = root / "providers.env"
            provider.write_text("LLM_API_KEY=test\n", encoding="utf-8")
            output = root / ".env"
            output.write_text("preserve existing local configuration", encoding="utf-8")
            result = subprocess.run([sys.executable, str(SCRIPT), str(provider), str(output),
                                     "--denied-networks", "172.27.192.1/32"],
                                    env={**os.environ, "WSL_DISTRO_NAME": "FrameRead-S12"}, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(output.read_text(encoding="utf-8"), "preserve existing local configuration")


if __name__ == "__main__":
    unittest.main()
