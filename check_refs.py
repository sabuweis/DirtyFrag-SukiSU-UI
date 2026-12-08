#!/usr/bin/env python3
"""Resolve every internal import in the manager against the sources that exist.

A Gradle build spends minutes before it can tell you that an import points at a
symbol that no longer exists. This answers the same question in a second, which
matters when every round trip is a pushed commit plus a CI run.

Handles the shapes Kotlin actually uses at file scope: plain declarations,
extension functions/properties (`fun SearchStatus.SearchBox(...)`), generics,
and the usual modifier pile. Only `com.sukisu.nova.*` and `com.li.CoreSU.*`
imports are resolved; anything else comes from a dependency.
"""

from __future__ import annotations

import os
import re
import sys

ROOT = os.path.dirname(os.path.abspath(__file__))
SRC_ROOTS = [
    os.path.join(ROOT, "manager/app/src/main/java"),
    os.path.join(ROOT, "manager/ai-api/src/main/java"),
    os.path.join(ROOT, "manager/randomizer/src/main/java"),
]

PACKAGE = re.compile(r"^package\s+([\w.]+)", re.M)
IMPORT = re.compile(r"^import\s+(?!static)([\w.]+)", re.M)

MODIFIERS = (
    "public", "internal", "private", "protected", "open", "abstract", "sealed",
    "data", "value", "inline", "suspend", "operator", "annotation", "actual",
    "expect", "external", "lateinit", "const", "tailrec", "infix", "fun",
)

DECL_KEYWORD = re.compile(
    r"(?:^|\s)(fun\s+interface|fun|val|var|class|object|interface|typealias)\s+"
    r"(?:<[^>{}()\n]*>\s*)?"
    r"([A-Za-z_][\w.]*)"
)
# Keywords that may follow a declaration keyword and are not names.
NOT_A_NAME = {
    "interface", "class", "object", "val", "var", "fun", "typealias",
    "where", "by", "get", "set", "constructor", "init",
}


def strip_comments_and_strings(text: str) -> str:
    """Blank out comments and string literals so declaration scanning is honest."""
    out, i, n = [], 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith("//", i):
            j = text.find("\n", i)
            i = n if j < 0 else j
            continue
        if text.startswith("/*", i):
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            i = n if j < 0 else j + 3
            continue
        if c in "\"'":
            quote, i = c, i + 1
            while i < n and text[i] != quote:
                i += 2 if text[i] == "\\" else 1
            i += 1
            continue
        out.append(c)
        i += 1
    return "".join(out)


def declarations_of(text: str) -> set[str]:
    """Names a file contributes to its package (top level only)."""
    names: set[str] = set()
    for raw in strip_comments_and_strings(text).splitlines():
        if not raw or raw[0].isspace():
            continue  # nested members are reached as Outer.Inner, never imported
        line = raw.strip()
        if line.startswith("@"):
            continue
        # Drop generic parameter lists so `fun List<T>.name()` still yields name.
        line = re.sub(r"<[^<>]*(?:<[^<>]*>[^<>]*)*>", "", line)
        for m in DECL_KEYWORD.finditer(" " + line):
            keyword, chain = m.group(1), m.group(2)
            last = chain.rsplit(".", 1)[-1]
            if not last or not (last[0].isalpha() or last[0] == "_"):
                continue
            if last in NOT_A_NAME:
                continue
            if keyword == "fun" and last != chain:
                names.add(last)   # extension function: imported by simple name
                continue
            names.add(last)
        # `enum class Foo` reaches here as class Foo, already covered above.
    return names


def main() -> int:
    by_package: dict[str, set[str]] = {}
    everywhere: set[str] = set()
    files: list[str] = []

    for src in SRC_ROOTS:
        for base, _dirs, names in os.walk(src):
            for name in names:
                if name.endswith((".kt", ".java")):
                    files.append(os.path.join(base, name))

    java_decl = re.compile(r"^\s*(?:public\s|final\s|abstract\s|static\s)*(?:class|interface|enum)\s+([A-Za-z_]\w*)", re.M)
    for path in files:
        with open(path, encoding="utf-8", errors="replace") as fh:
            text = fh.read()
        pkg = PACKAGE.search(text)
        if not pkg:
            continue
        found = declarations_of(text)
        found |= set(java_decl.findall(text))
        by_package.setdefault(pkg.group(1), set()).update(found)
        everywhere |= found

    failures: list[str] = []
    weak: list[str] = []
    checked = 0

    for path in files:
        with open(path, encoding="utf-8", errors="replace") as fh:
            text = fh.read()
        rel = os.path.relpath(path, ROOT)
        for m in IMPORT.finditer(text):
            fqn = m.group(1).strip()
            if not fqn.startswith(("com.sukisu.nova", "com.li.CoreSU")):
                continue
            if fqn.endswith(".*") or fqn.endswith("."):
                continue
            parts = fqn.split(".")
            if parts[-1] in ("R", "BuildConfig"):
                continue
            checked += 1
            owner = ".".join(parts[:-1])
            last = parts[-1]
            line = text[: m.start()].count("\n") + 1
            if last in by_package.get(owner, set()):
                continue
            # Wildcard-free nested import (`Outer.Inner`) resolves through Outer.
            if len(parts) >= 2 and parts[-2] in by_package.get(".".join(parts[:-2]), set()):
                continue
            if last in everywhere:
                weak.append(f"{rel}:{line}: {fqn} (declared in another package)")
                continue
            failures.append(f"{rel}:{line}: cannot resolve {fqn}")

    for msg in failures:
        print("  FAIL", msg)
    for msg in weak:
        print("  WARN", msg)
    print()
    print(f"resolved {checked} internal imports across {len(files)} sources | "
          f"{len(failures)} missing | {len(weak)} cross-package")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
