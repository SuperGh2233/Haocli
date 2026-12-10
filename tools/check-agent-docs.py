#!/usr/bin/env python3
from pathlib import Path

root = Path(__file__).resolve().parents[1]
shared = (root / "AGENTS.md").read_bytes()
chars = len(shared.decode("utf-8"))
print(f"AGENTS.md: {len(shared)} bytes, {chars} characters")
errors = []
if len(shared) > 30_000:
    errors.append("AGENTS.md exceeds 30,000 bytes")
if chars > 19_000:
    errors.append("AGENTS.md exceeds 19,000 characters")
for name in ("CLAUDE.md", "HAO.md"):
    lines = (root / name).read_text(encoding="utf-8").splitlines()
    if lines.count("@AGENTS.md") != 1:
        errors.append(f"{name} must contain exactly one standalone @AGENTS.md import")
if errors:
    raise SystemExit("\n".join(errors))
