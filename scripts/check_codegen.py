#!/usr/bin/env python3
"""Codegen acceptance over tests/official/codegen.

Runs ./scripts/rxc --stage codegen -o <tmp>/program.s <source> for every
accepted manifest entry, then assembles the .s with llvm-mc
(`-triple=riscv32 -mattr=+m`) to check the emitted RV32IM syntax.

  accept case: rxc exit 0, non-empty .s, llvm-mc exit 0  -> pass
  reject case: rxc exit 1                                 -> pass

Runtime IO is not checked here (needs REIMU / the online judge).

Build first:  make compiler
Usage:        scripts/check_codegen.py [SUBSTR ...] [-v]
              SUBSTR filters cases by source-path substring;
              -v prints one line per executed case.
Exit status:  0 = everything matched, 1 = mismatches, 2 = setup problem.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RXC = ROOT / "scripts" / "rxc"
CASE_DIR = ROOT / "tests" / "official" / "codegen"
MAX_LISTED = 60


def find_llvm_mc() -> str | None:
    env = os.environ.get("LLVM_MC")
    if env:
        return env
    for name in ("llvm-mc", "llvm-mc-22"):
        found = shutil.which(name)
        if found:
            return found
    for candidate in (
        Path.home() / "tools" / "llvm-22" / "usr" / "bin" / "llvm-mc-22",
        Path.home() / ".local" / "bin" / "llvm-mc",
    ):
        if candidate.is_file():
            return str(candidate)
    return None


def run(cmd: list[str], timeout: int = 60) -> subprocess.CompletedProcess | None:
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return None


def one_line(text: str) -> str:
    text = text.strip()
    return text.splitlines()[0] if text else "(no message)"


def load_cases() -> list[dict]:
    cases = []
    for manifest in sorted(CASE_DIR.rglob("manifest.json")):
        directory = manifest.parent.relative_to(CASE_DIR).parts
        for entry in json.loads(manifest.read_text(encoding="utf-8")):
            if entry.get("stage") != "codegen":
                continue
            label = "/".join((*directory, entry["source"]))
            cases.append({
                "dir": directory[0] if directory else ".",
                "source": manifest.parent / entry["source"],
                "label": label,
                "success": bool(entry["compilation_success"]),
            })
    return sorted(cases, key=lambda c: c["label"])


def select(cases: list[dict], filters: list[str]) -> list[dict]:
    if not filters:
        return cases
    return [c for c in cases if any(f in str(c["source"]) for f in filters)]


def main() -> int:
    if not (ROOT / "build" / "kotlin-classes").is_dir() or not os.access(RXC, os.X_OK):
        print("build missing — run `make compiler` first.")
        return 2
    llvm_mc = find_llvm_mc()
    if llvm_mc is None:
        print("llvm-mc not found: put it on PATH or set LLVM_MC=/path/to/llvm-mc")
        return 2

    filters: list[str] = []
    verbose = False
    for arg in sys.argv[1:]:
        if arg in ("-v", "--verbose"):
            verbose = True
        elif arg.startswith("-"):
            print(f"unknown option: {arg}")
            print("usage: check_codegen.py [SUBSTR ...] [-v]")
            return 2
        else:
            filters.append(arg)

    cases = select(load_cases(), filters)
    if not cases:
        print(f"no cases matched: {' '.join(filters)}")
        return 2

    print(f"== codegen: {CASE_DIR.relative_to(ROOT)} ({len(cases)} cases{', filtered' if filters else ''}) ==")
    start = time.time()
    stats: dict[str, list[int]] = {}
    failures: list[str] = []
    passed = 0

    with tempfile.TemporaryDirectory(prefix="rx-cg-") as tmp:
        for i, case in enumerate(cases, 1):
            output = Path(tmp) / "program.s"
            output.unlink(missing_ok=True)
            s = stats.setdefault(case["dir"], [0, 0])
            s[1] += 1
            ok = False
            detail = ""
            if not case["success"]:
                proc = run([str(RXC), "--stage", "codegen", "-o", str(output), str(case["source"])])
                rc = None if proc is None else proc.returncode
                ok = rc == 1
                if not ok:
                    detail = "timeout" if proc is None else f"expected reject, rc={rc}: {one_line(proc.stderr)}"
            else:
                proc = run([str(RXC), "--stage", "codegen", "-o", str(output), str(case["source"])])
                rc = None if proc is None else proc.returncode
                if proc is None:
                    detail = "timeout"
                elif rc != 0:
                    detail = f"rxc rc={rc}: {one_line(proc.stderr)}"
                elif not output.is_file() or output.stat().st_size == 0:
                    detail = "rxc succeeded but produced no/non-empty .s"
                else:
                    check = run([
                        llvm_mc, "-triple=riscv32", "-mattr=+m",
                        "-filetype=obj", str(output), "-o", os.devnull,
                    ])
                    if check is None:
                        detail = "llvm-mc timeout"
                    elif check.returncode != 0:
                        detail = f"llvm-mc: {one_line(check.stderr)}"
                    else:
                        ok = True
            if ok:
                passed += 1
                s[0] += 1
            else:
                failures.append(f"{case['label']}: {detail}")
            if verbose:
                print(f"  [{'PASS' if ok else 'FAIL'}] {case['label']}")
                if not ok:
                    print(f"    {detail}")
            if not filters and i % 20 == 0:
                print(f"  ... {i}/{len(cases)}")

    elapsed = time.time() - start
    print()
    print("  per-directory progress (passed/total):")
    for name, (ok_count, total) in sorted(stats.items(), key=lambda kv: (kv[1][0] - kv[1][1], kv[0])):
        mark = "" if ok_count == total else "   <- failing"
        print(f"    {name:46s} {ok_count}/{total}{mark}")
    print()
    print(f"  codegen: {passed}/{len(cases)} passed")
    if failures:
        print(f"  mismatches ({len(failures)}):")
        for item in failures[:MAX_LISTED]:
            print(f"    {item}")
        if len(failures) > MAX_LISTED:
            print(f"    ... {len(failures) - MAX_LISTED} more")
    print(f"  ({elapsed:.1f}s)")
    print("SUMMARY:", "OK" if not failures else "FAIL")
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
