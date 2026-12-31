#!/usr/bin/env python3
"""Unit tests for scripts/resolve_release_notes.py."""
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_PATH = Path(__file__).resolve().parent / "resolve_release_notes.py"
REPO_ROOT = SCRIPT_PATH.parent.parent
SAMPLE_DIGEST = "A" * 32 + "0123456789abcdef" * 2
SAMPLE_DIGEST_LOWER = SAMPLE_DIGEST.lower()


def run_script(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT_PATH), *args],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )


class ResolveReleaseNotesTests(unittest.TestCase):
    def test_without_apk_sha256_preserves_existing_format(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            output = Path(tmpdir) / "release-body.md"
            result = run_script(
                "--version",
                "1.4.0",
                "--output",
                str(output),
                "--repo",
                "Shangjin-Xiao/FrameEcho",
                "--previous-tag",
                "1.3.0",
            )
            self.assertEqual(result.returncode, 0, msg=result.stderr)
            content = output.read_text(encoding="utf-8")
            self.assertIn("## 1.4.0", content)
            self.assertNotIn("SHA-256", content)
            self.assertNotIn("sha256sum -c", content)
            self.assertNotIn("gh attestation verify", content)
            self.assertTrue(
                content.endswith(
                    "\n\n---\n\n**Full Changelog**: "
                    "https://github.com/Shangjin-Xiao/FrameEcho/compare/1.3.0...1.4.0\n"
                )
            )

    def test_with_apk_sha256_outputs_verification_above_changelog(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            output = Path(tmpdir) / "release-body.md"
            result = run_script(
                "--version",
                "1.4.0",
                "--output",
                str(output),
                "--repo",
                "Shangjin-Xiao/FrameEcho",
                "--previous-tag",
                "1.3.0",
                "--apk-sha256",
                SAMPLE_DIGEST,
            )
            self.assertEqual(result.returncode, 0, msg=result.stderr)
            content = output.read_text(encoding="utf-8")
            self.assertIn(f"- **`app-github-release.apk` SHA-256**: `{SAMPLE_DIGEST_LOWER}`", content)
            self.assertIn("sha256sum -c app-github-release.apk.sha256", content)
            self.assertIn(
                "gh attestation verify app-github-release.apk --repo Shangjin-Xiao/FrameEcho",
                content,
            )
            verify_pos = content.index("sha256sum -c app-github-release.apk.sha256")
            changelog_pos = content.index("**Full Changelog**")
            self.assertLess(verify_pos, changelog_pos)

    def test_fallback_template_with_and_without_sha256(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            out_plain = Path(tmpdir) / "fallback-plain.md"
            res_plain = run_script(
                "--version",
                "9.9.9",
                "--output",
                str(out_plain),
                "--repo",
                "Shangjin-Xiao/FrameEcho",
            )
            self.assertEqual(res_plain.returncode, 0, msg=res_plain.stderr)
            plain_content = out_plain.read_text(encoding="utf-8")
            self.assertIn("Bug 修复与性能优化", plain_content)
            self.assertNotIn("SHA-256", plain_content)

            out_sha = Path(tmpdir) / "fallback-sha.md"
            res_sha = run_script(
                "--version",
                "9.9.9",
                "--output",
                str(out_sha),
                "--repo",
                "Shangjin-Xiao/FrameEcho",
                "--apk-sha256",
                SAMPLE_DIGEST_LOWER,
            )
            self.assertEqual(res_sha.returncode, 0, msg=res_sha.stderr)
            sha_content = out_sha.read_text(encoding="utf-8")
            self.assertIn("Bug 修复与性能优化", sha_content)
            self.assertIn(SAMPLE_DIGEST_LOWER, sha_content)
            self.assertIn("sha256sum -c app-github-release.apk.sha256", sha_content)
            self.assertLess(
                sha_content.index("sha256sum -c app-github-release.apk.sha256"),
                sha_content.index("**Full Changelog**"),
            )

    def test_custom_asset_name_and_missing_repo(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            output = Path(tmpdir) / "custom.md"
            result = run_script(
                "--version",
                "1.4.0",
                "--output",
                str(output),
                "--apk-sha256",
                SAMPLE_DIGEST_LOWER,
                "--asset-name",
                "custom-release.apk",
            )
            self.assertEqual(result.returncode, 0, msg=result.stderr)
            content = output.read_text(encoding="utf-8")
            self.assertIn("- **`custom-release.apk` SHA-256**:", content)
            self.assertIn("sha256sum -c custom-release.apk.sha256", content)
            self.assertIn("gh attestation verify custom-release.apk\n```", content)

    def test_invalid_sha256_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            output = Path(tmpdir) / "invalid.md"
            for bad_digest in ("deadbeef", "g" * 64, "a" * 63, "a" * 65):
                with self.subTest(bad_digest=bad_digest):
                    result = run_script(
                        "--version",
                        "1.4.0",
                        "--output",
                        str(output),
                        "--apk-sha256",
                        bad_digest,
                    )
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("Invalid --apk-sha256", result.stderr)

    def test_invalid_asset_name_fails_when_sha256_provided(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            output = Path(tmpdir) / "invalid-asset.md"
            result = run_script(
                "--version",
                "1.4.0",
                "--output",
                str(output),
                "--apk-sha256",
                SAMPLE_DIGEST_LOWER,
                "--asset-name",
                "../evil.apk",
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Invalid --asset-name", result.stderr)


if __name__ == "__main__":
    unittest.main()
