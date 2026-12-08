"""Offline tests for core_ref.sh with a stand-in git that exits as told."""
import os
import pathlib
import subprocess
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().with_name("core_ref.sh")
TOKEN = "secret-token-value"

FAKE_GIT = """#!/usr/bin/env bash
printf '%s\\n' "$@" > "$FAKE_DIR/argv"
printf '%s\\n' "${GIT_CONFIG_COUNT:-}" "${GIT_CONFIG_KEY_0:-}" "${GIT_CONFIG_VALUE_0:-}" > "$FAKE_DIR/config"
exit "$FAKE_RC"
"""


class CoreRefTest(unittest.TestCase):

    def run_with(self, rc, server="https://forge.example"):
        with tempfile.TemporaryDirectory() as tmp:
            work = pathlib.Path(tmp)
            fake_git = work / "git"
            fake_git.write_text(FAKE_GIT)
            fake_git.chmod(0o755)
            output = work / "output"
            output.write_text("")
            env = {
                "PATH": f"{work}:{os.environ['PATH']}",
                "FAKE_DIR": str(work),
                "FAKE_RC": str(rc),
                "BRANCH": "chore/x",
                "SERVER": server,
                "TOKEN": TOKEN,
                "FALLBACK": "main",
                "GITHUB_OUTPUT": str(output),
            }
            done = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
            argv = (work / "argv").read_text() if (work / "argv").exists() else ""
            config = (work / "config").read_text() if (work / "config").exists() else ""
            return done, output.read_text(), argv, config

    def test_existing_branch_is_picked(self):
        done, output, _, _ = self.run_with(0)
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(output, "ref=chore/x\n")

    def test_absent_branch_falls_back(self):
        done, output, _, _ = self.run_with(2)
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(output, "ref=main\n")

    def test_failed_lookup_fails_the_job(self):
        for rc in (1, 128):
            done, output, _, _ = self.run_with(rc)
            self.assertEqual(done.returncode, 1, rc)
            self.assertEqual(output, "", rc)
            self.assertIn(f"git ls-remote exit {rc}", done.stderr)

    def test_token_stays_off_the_command_line(self):
        done, _, argv, config = self.run_with(0, server="https://forge.example/")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertNotIn(TOKEN, argv)
        self.assertNotIn("Authorization", argv)
        self.assertEqual(argv.splitlines(), ["ls-remote", "--exit-code", "--heads",
                                             "https://forge.example/ai-pipestream/grpc-integration",
                                             "chore/x"])
        count, key, value = config.splitlines()
        self.assertEqual((count, key), ("1", "http.extraHeader"))
        self.assertTrue(value.startswith("Authorization: Basic "))

    def test_missing_input_is_named(self):
        env = {"PATH": os.environ["PATH"], "BRANCH": "b", "SERVER": "s", "FALLBACK": "main",
               "GITHUB_OUTPUT": "/dev/null"}
        done = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
        self.assertNotEqual(done.returncode, 0)
        self.assertIn("TOKEN is required", done.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
