#!/usr/bin/env python3
"""Repository entry point for the shared Satori link v1 contract checks."""
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parents[1]
contract = root / "contracts/satori-link/v1"
validate = [sys.executable, str(contract / "validate.py")]
smoke = [sys.executable, str(contract / "smoke.py")]
if subprocess.run(validate + ["--all-repos"], cwd=root).returncode:
    raise SystemExit(1)
completed = subprocess.run(smoke, cwd=root)
raise SystemExit(completed.returncode)
