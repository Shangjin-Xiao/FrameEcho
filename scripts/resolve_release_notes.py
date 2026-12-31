#!/usr/bin/env python3
"""Resolve release body from RELEASE_NOTES.md with fallback.

Usage:
    python3 scripts/resolve_release_notes.py --version 1.2.1 --output /tmp/release-body.md

Rules (per user request):
- If RELEASE_NOTES.md contains a section for the version, use it (supports
  both `## 1.2.1` and `## v1.2.1` headers, and concatenates duplicate blocks
  for the same version, e.g. Chinese + English notes).
- Otherwise write a short fallback ("Bug 修复与性能优化").
- Always append a Full Changelog compare link below the body.
  No GitHub auto What's Changed list is used.
"""
from __future__ import annotations

import argparse
import re
from pathlib import Path

HEADER_RE = re.compile(r"^##\s+v?(?P<ver>\S+)\s*$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
DEFAULT_ASSET_NAME = "app-github-release.apk"

FALLBACK_TEMPLATE = """> 定格你所爱的每一帧 · Freeze Every Frame You Love

### 变更

- Bug 修复与性能优化
"""


def normalize(version: str) -> str:
    return version.strip().lstrip("vV")


def validate_sha256(value: str) -> str:
    digest = value.strip().lower()
    if not SHA256_RE.fullmatch(digest):
        raise ValueError(
            f"Invalid --apk-sha256 value: expected 64 hexadecimal characters, got {value!r}."
        )
    return digest


def validate_asset_name(value: str) -> str:
    asset_name = value.strip()
    if not asset_name or "/" in asset_name or "\\" in asset_name or any(ch.isspace() for ch in asset_name):
        raise ValueError(
            f"Invalid --asset-name value: expected a plain filename without path separators or whitespace, got {value!r}."
        )
    return asset_name


def format_verification_section(asset_name: str, apk_sha256: str, repo: str = "") -> str:
    attest_cmd = (
        f"gh attestation verify {asset_name} --repo {repo}"
        if repo
        else f"gh attestation verify {asset_name}"
    )
    return (
        "### 校验与构建溯源 / Verification & Provenance\n\n"
        f"- **`{asset_name}` SHA-256**: `{apk_sha256}`\n\n"
        "```bash\n"
        f"sha256sum -c {asset_name}.sha256\n"
        f"{attest_cmd}\n"
        "```"
    )


def extract(notes_path: Path, version: str) -> str:
    target = normalize(version)
    chunks: list[str] = []
    capturing = False
    found = False
    for line in notes_path.read_text(encoding="utf-8").splitlines(keepends=True):
        m = HEADER_RE.match(line.strip())
        if m:
            header_ver = normalize(m.group("ver"))
            if header_ver == target:
                # Keep only one title header; turn subsequent duplicate
                # same-version headers into separators.
                if not found:
                    chunks.append(f"## {target}\n")
                else:
                    chunks.append("\n---\n\n")
                found = True
                capturing = True
                continue
            if capturing:
                # Reached the next different version section.
                break
            capturing = False
            continue
        if capturing:
            chunks.append(line)
    body = "".join(chunks).strip()
    # Drop trailing `---` separators that come from the source file layout.
    body = re.sub(r"(?:\n?---\n?)+\s*$", "", body).strip()
    return body


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--version", required=True, help="Release version, e.g. 1.2.1")
    parser.add_argument(
        "--notes",
        default="RELEASE_NOTES.md",
        help="Path to release notes source",
    )
    parser.add_argument("--output", required=True, help="Where to write release body")
    parser.add_argument("--repo", default="", help="GitHub repo, e.g. owner/name")
    parser.add_argument("--previous-tag", default="", help="Previous tag for compare link")
    parser.add_argument(
        "--apk-sha256",
        default="",
        help="Optional 64-character hex SHA-256 digest of the release APK",
    )
    parser.add_argument(
        "--asset-name",
        default=DEFAULT_ASSET_NAME,
        help="Release asset filename (default: app-github-release.apk)",
    )
    args = parser.parse_args()

    apk_sha256 = ""
    asset_name = DEFAULT_ASSET_NAME
    if args.apk_sha256:
        try:
            apk_sha256 = validate_sha256(args.apk_sha256)
            asset_name = validate_asset_name(args.asset_name)
        except ValueError as exc:
            parser.error(str(exc))

    version = normalize(args.version)
    notes_path = Path(args.notes)
    body = extract(notes_path, version) if notes_path.is_file() else ""
    if not body:
        body = FALLBACK_TEMPLATE.strip()
        print(f"No section for version {args.version} in {notes_path}, using fallback.")
    else:
        print(f"Using RELEASE_NOTES.md section for version {args.version}.")

    if apk_sha256:
        body += f"\n\n---\n\n{format_verification_section(asset_name, apk_sha256, args.repo)}"

    prev = normalize(args.previous_tag) if args.previous_tag else ""
    if args.repo and prev and prev != version:
        body += (
            f"\n\n---\n\n**Full Changelog**: "
            f"https://github.com/{args.repo}/compare/{prev}...{version}\n"
        )
    elif args.repo:
        body += f"\n\n---\n\n**Full Changelog**: https://github.com/{args.repo}/releases\n"

    Path(args.output).write_text(body, encoding="utf-8")


if __name__ == "__main__":
    main()
