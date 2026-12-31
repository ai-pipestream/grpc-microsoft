"""Offline tests for core_ref.sh with a stand-in git that exits as told, and with local repositories."""
import json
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

    def pick(self, *commits):
        """The ref picked when chore/x was cut from main and each commit was then made on the branch named."""
        with tempfile.TemporaryDirectory() as tmp:
            work = pathlib.Path(tmp)
            core = work / "ai-pipestream" / "grpc-integration"

            def git(*args):
                subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-C", str(core),
                                *args], check=True, capture_output=True)

            core.mkdir(parents=True)
            git("init", "--initial-branch=main")
            git("commit", "--allow-empty", "-m", "first")
            git("branch", "chore/x")
            for branch in commits:
                git("checkout", branch)
                git("commit", "--allow-empty", "-m", f"next on {branch}")
            output = work / "output"
            env = {"PATH": os.environ["PATH"], "BRANCH": "chore/x", "SERVER": str(work), "TOKEN": TOKEN,
                   "FALLBACK": "main", "GITHUB_OUTPUT": str(output)}
            done = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
            self.assertEqual(done.returncode, 0, done.stderr)
            return output.read_text()

    def test_branch_with_its_own_commits_is_picked(self):
        self.assertEqual(self.pick("chore/x"), "ref=chore/x\n")
        self.assertEqual(self.pick("chore/x", "main"), "ref=chore/x\n")

    def test_branch_already_in_the_fallback_is_not_picked(self):
        self.assertEqual(self.pick(), "ref=main\n")
        self.assertEqual(self.pick("main"), "ref=main\n")

    def test_lookup_starts_no_maintenance_behind_it(self):
        """git fetch starts `git maintenance run --auto`, which git 2.47 and later run in the background,
        so it can still write in the lookup's temporary repository while the exit trap deletes it."""
        with tempfile.TemporaryDirectory() as tmp:
            work = pathlib.Path(tmp)
            core = work / "ai-pipestream" / "grpc-integration"
            core.mkdir(parents=True)
            for args in (["init", "--initial-branch=main"], ["commit", "--allow-empty", "-m", "first"],
                         ["branch", "chore/x"]):
                subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-C", str(core),
                                *args], check=True, capture_output=True)
            trace = work / "trace.json"
            env = {"PATH": os.environ["PATH"], "BRANCH": "chore/x", "SERVER": str(work), "TOKEN": TOKEN,
                   "FALLBACK": "main", "GITHUB_OUTPUT": str(work / "output"), "GIT_TRACE2_EVENT": str(trace)}
            done = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True)
            self.assertEqual(done.returncode, 0, done.stderr)
            events = [json.loads(line) for line in trace.read_text().splitlines()]
            started = [event["argv"] for event in events if event["event"] in ("start", "child_start")]
            self.assertTrue([argv for argv in started if "fetch" in argv], started)
            self.assertEqual([argv for argv in started if "maintenance" in argv or "gc" in argv], [])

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
        done, _, argv, config = self.run_with(2, server="https://forge.example/")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertNotIn(TOKEN, argv)
        self.assertNotIn("Authorization", argv)
        self.assertEqual(argv.splitlines(), ["ls-remote", "--exit-code", "--heads",
                                             "https://forge.example/ai-pipestream/grpc-integration",
                                             "refs/heads/chore/x"])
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
