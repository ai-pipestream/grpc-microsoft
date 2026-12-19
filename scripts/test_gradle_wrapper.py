"""Offline checks of gradle/wrapper/gradle-wrapper.properties.

Every container build starts with an empty Gradle home, so the wrapper
downloads the distribution on each run. With retries=0 one refused request
failed the build: Container smoke on main at 5d336c0 (run 49538221775) got
HTTP 403 for gradle-9.6.1-bin.zip on its only attempt. The wrapper retries
with a doubling back off, so retries=4 from 2000 ms waits 2, 4, 8 and 16 s
before it gives up. The distribution is also pinned by its checksum.
"""
import pathlib
import string
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
PROPERTIES = ROOT / "gradle" / "wrapper" / "gradle-wrapper.properties"
DISTRIBUTIONS = "https://services.gradle.org/distributions/gradle-"
BIN_ZIP = "-bin.zip"
WRAPPER = "./gradlew"
GRADLE_NAMES = frozenset({"gradle", "gradlew"})
# Quotes and shell punctuation only separate words here, so a call is seen
# however it is nested: sh -c "...", exec form, backticks or $(...).
SEPARATORS = str.maketrans(dict.fromkeys("\"'`()[]{};|&<>,=$", " "))


def read_properties(path):
    values = {}
    for line in path.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep:
            raise ValueError(f"{path}: not a key=value line: {line!r}")
        values[key.strip()] = value.strip().replace("\\:", ":")
    return values


def dockerfile_instructions(text):
    """Yield each instruction with its backslash continuations joined.

    Like Docker, drop comment lines and blank lines, also inside a continuation.
    """
    pending = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if stripped.endswith("\\"):
            pending.append(stripped[:-1])
            continue
        pending.append(stripped)
        yield " ".join(pending)
        pending = []
    if pending:
        raise ValueError(f"instruction ends in a line continuation: {pending[0]!r}")


def is_gradle(token):
    return pathlib.PurePosixPath(token).name in GRADLE_NAMES


def gradle_runs(text):
    """Return the words of each RUN instruction that calls Gradle."""
    runs = []
    for instruction in dockerfile_instructions(text):
        words = instruction.split()
        if words[0].upper() == "ONBUILD":
            words = words[1:]
        if not words or words[0].upper() != "RUN":
            continue
        if any(word.startswith("<<") for word in words[1:]):
            raise ValueError(f"heredocs are not supported: {instruction!r}")
        tokens = " ".join(words[1:]).translate(SEPARATORS).split()
        if any(is_gradle(token) for token in tokens):
            runs.append(tokens)
    return runs


def bare_calls(tokens):
    """Return the Gradle calls among the words that bypass the wrapper."""
    return [token for token in tokens if is_gradle(token) and token != WRAPPER]


def is_version(text):
    parts = text.split(".")
    return len(parts) in (2, 3) and all(part and part.isdigit() for part in parts)


def bare_calls_in(text):
    return [token for tokens in gradle_runs(text) for token in bare_calls(tokens)]


class DockerfileParsingTest(unittest.TestCase):

    def test_a_continued_run_is_read_as_one_instruction(self):
        text = ("RUN --mount=type=cache,target=/root/.gradle \\\n"
                "    ./gradlew --no-daemon build && \\\n"
                "    true\n")
        self.assertEqual(gradle_runs(text),
                         [["--mount", "type", "cache", "target", "/root/.gradle",
                           WRAPPER, "--no-daemon", "build", "true"]])

    def test_a_bare_gradle_call_is_found(self):
        runs = gradle_runs("RUN --mount=type=cache,target=/root/.gradle \\\n    gradle build\n")
        self.assertEqual(len(runs), 1)
        self.assertNotIn(WRAPPER, runs[0])

    def test_a_cache_path_alone_is_not_a_gradle_call(self):
        self.assertEqual(gradle_runs("RUN mkdir -p /root/.gradle\n"), [])

    def test_comment_and_blank_lines_do_not_end_a_continued_run(self):
        text = ("RUN --mount=type=cache,target=/root/.gradle \\\n"
                "    # build and test\n"
                "\n"
                "    gradle build\n")
        self.assertEqual(bare_calls_in(text), ["gradle"])

    def test_a_call_joined_to_a_shell_operator_is_found(self):
        self.assertEqual(bare_calls_in("RUN ./gradlew build&&gradle publish\n"), ["gradle"])
        self.assertEqual(bare_calls_in("RUN ./gradlew build;(gradle publish)\n"), ["gradle"])

    def test_a_gradle_call_by_path_is_found(self):
        self.assertEqual(bare_calls_in("RUN /opt/gradle/bin/gradle build\n"), ["/opt/gradle/bin/gradle"])

    def test_an_exec_form_call_is_found(self):
        self.assertEqual(bare_calls_in('RUN ["gradle", "build"]\n'), ["gradle"])
        self.assertEqual(bare_calls_in('RUN --network=none ["gradle","build"]\n'), ["gradle"])

    def test_a_lower_case_instruction_is_found(self):
        self.assertEqual(bare_calls_in("run gradle build\n"), ["gradle"])

    def test_a_call_inside_a_quoted_shell_command_is_found(self):
        for command in ('sh -c "gradle publish"', "bash -lc 'gradle publish'",
                        'eval "gradle publish"', "`gradle publish`"):
            self.assertEqual(bare_calls_in(f"RUN {command}\n"), ["gradle"], command)

    def test_a_wrapper_inside_a_quoted_shell_command_is_a_gradle_run(self):
        self.assertEqual(len(gradle_runs('RUN sh -c "./gradlew build"\n')), 1)

    def test_an_exec_form_with_spaces_is_found(self):
        self.assertEqual(bare_calls_in('RUN [ "gradle", "publish" ]\n'), ["gradle"])

    def test_an_onbuild_run_is_found(self):
        self.assertEqual(bare_calls_in("ONBUILD RUN gradle publish\n"), ["gradle"])

    def test_a_tab_after_run_is_found(self):
        self.assertEqual(bare_calls_in("RUN\tgradle publish\n"), ["gradle"])

    def test_a_heredoc_fails(self):
        for marker in ("<<EOF", '<<"EOF"', "<<-EOF"):
            with self.assertRaises(ValueError, msg=marker):
                gradle_runs(f"RUN {marker}\ngradle publish\nEOF\n")

    def test_a_dangling_continuation_fails(self):
        with self.assertRaises(ValueError):
            list(dockerfile_instructions("RUN ./gradlew build \\\n"))


class GradleWrapperTest(unittest.TestCase):

    def setUp(self):
        self.props = read_properties(PROPERTIES)

    def test_the_download_is_retried_with_a_back_off(self):
        self.assertGreaterEqual(int(self.props["retries"]), 4)
        self.assertGreaterEqual(int(self.props["retryBackOffMs"]), 2000)

    def test_the_distribution_is_pinned_by_its_checksum(self):
        checksum = self.props["distributionSha256Sum"]
        self.assertEqual(len(checksum), 64)
        self.assertTrue(set(checksum) <= set(string.hexdigits.lower()), checksum)

    def test_the_distribution_comes_from_gradle_over_https(self):
        url = self.props["distributionUrl"]
        self.assertTrue(url.startswith(DISTRIBUTIONS), url)
        self.assertTrue(url.endswith(BIN_ZIP), url)
        self.assertTrue(is_version(url[len(DISTRIBUTIONS):-len(BIN_ZIP)]), url)

    def test_every_dockerfile_builds_with_the_wrapper(self):
        dockerfiles = sorted(ROOT.glob("Dockerfile*"))
        self.assertTrue(dockerfiles, "no Dockerfile at the repository root")
        for dockerfile in dockerfiles:
            runs = gradle_runs(dockerfile.read_text())
            self.assertTrue(runs, f"{dockerfile.name} has no Gradle build")
            for tokens in runs:
                self.assertIn(WRAPPER, tokens, f"{dockerfile.name} runs Gradle without the wrapper")
                self.assertEqual(bare_calls(tokens), [],
                                 f"{dockerfile.name} runs Gradle without the wrapper")


if __name__ == "__main__":
    unittest.main()
