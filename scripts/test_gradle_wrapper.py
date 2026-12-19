"""Offline checks of gradle/wrapper/gradle-wrapper.properties.

Every container build starts with an empty Gradle home, so the wrapper
downloads the distribution on each run. With retries=0 one refused request
failed the build: Container smoke on main at 5d336c0 (run 49538221775) got
HTTP 403 for gradle-9.6.1-bin.zip on its only attempt. The wrapper retries
with a doubling back off, so retries=4 from 2000 ms waits 2, 4, 8 and 16 s
before it gives up. The distribution is also pinned by its checksum.
"""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
PROPERTIES = ROOT / "gradle" / "wrapper" / "gradle-wrapper.properties"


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


class GradleWrapperTest(unittest.TestCase):

    def setUp(self):
        self.props = read_properties(PROPERTIES)

    def test_the_download_is_retried_with_a_back_off(self):
        self.assertGreaterEqual(int(self.props["retries"]), 4)
        self.assertGreaterEqual(int(self.props["retryBackOffMs"]), 2000)

    def test_the_distribution_is_pinned_by_its_checksum(self):
        self.assertRegex(self.props["distributionSha256Sum"], r"^[0-9a-f]{64}$")

    def test_the_distribution_comes_from_gradle_over_https(self):
        self.assertRegex(
            self.props["distributionUrl"],
            r"^https://services\.gradle\.org/distributions/gradle-\d+\.\d+(\.\d+)?-bin\.zip$",
        )

    def test_every_dockerfile_builds_with_the_wrapper(self):
        dockerfiles = sorted(ROOT.glob("Dockerfile*"))
        self.assertTrue(dockerfiles, "no Dockerfile at the repository root")
        for dockerfile in dockerfiles:
            runs = [line for line in dockerfile.read_text().splitlines()
                    if re.search(r"\bgradle(w)?\b", line) and line.lstrip().startswith("RUN")]
            for run in runs:
                self.assertIn("./gradlew", run, f"{dockerfile.name} runs Gradle without the wrapper")


if __name__ == "__main__":
    unittest.main()
