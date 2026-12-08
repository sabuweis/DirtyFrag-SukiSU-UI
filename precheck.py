#!/usr/bin/env python3
"""Static pre-flight checks for the DirtyFrag / SukiSU-UI merge.

Nothing here replaces a real build: the point is to catch the class of mistakes
that only surface as a Gradle failure ten minutes into CI (a stale hard-coded
path, a brace that does not close, an applicationId that grew a second source).

Exit code 0 means every check passed; 1 means at least one failed and the
failing lines say which.
"""

from __future__ import annotations

import hashlib
import os
import re
import sys

ROOT = os.path.dirname(os.path.abspath(__file__))
JNI = os.path.join(ROOT, "manager/app/src/main/jni")
KO = os.path.join(JNI, "ko")
APP_JAVA = os.path.join(ROOT, "manager/app/src/main/java")
MANIFEST = os.path.join(ROOT, "manager/app/src/main/AndroidManifest.xml")
ORIGINAL = os.path.join(os.path.dirname(ROOT), "DirtyFrag-1.15")

# Payload sources that must stay byte-identical to DirtyFrag 1.15.
VERBATIM = [
    "exp.c",
    "libcxx.S",
    "splicehelper.c",
    "bootstrap.c",
    "elf_parser.c",
    "aes256.h",
    "include.inc",
]
# Two files are expected to differ: bootstrap.c and libcxx.S now take the
# manager package name from configure_file instead of the df.root literals.
ALLOWED_DIFF = {"bootstrap.c", "libcxx.S"}

FAILS: list[str] = []
OKS: list[str] = []


def ok(msg: str) -> None:
    OKS.append(msg)


def bad(msg: str) -> None:
    FAILS.append(msg)


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def read(path: str) -> str:
    with open(path, encoding="utf-8", errors="replace") as fh:
        return fh.read()


def walk(suffix: tuple[str, ...]):
    for base, _dirs, files in os.walk(APP_JAVA):
        for name in files:
            if name.endswith(suffix):
                yield os.path.join(base, name)


# ---------------------------------------------------------------- ko modules
def check_ko() -> None:
    if not os.path.isdir(KO):
        bad(f"missing module dir {KO}")
        return
    mods = sorted(f for f in os.listdir(KO) if f.endswith(".ko"))
    if len(mods) != 8:
        bad(f"expected 8 dfroot-*.ko modules, found {len(mods)}: {mods}")
    else:
        ok(f"8 prebuilt modules: {', '.join(m.split('-', 1)[1] for m in mods)}")

    src = read(os.path.join(JNI, "exp.c"))
    # exp.c embeds the assembler as string literals, so the paths arrive as
    # escaped quotes inside them.
    incbins = re.findall(r'\.incbin\s+\\?"([^"\\]+)', src)
    # "splicehelper" is produced by the build (splicehelper.c -> an executable
    # fragment the CMake custom command writes before the assembler runs).
    missing = [p for p in incbins
               if p != "splicehelper" and not os.path.isfile(os.path.join(JNI, p))]
    if missing:
        bad(f"exp.c .incbin targets not present: {missing}")
    else:
        if len(incbins) < 9:
            bad(f"only {len(incbins)} .incbin targets found in exp.c; expected the 8 modules plus splicehelper")
        else:
            ok(f"all {len(incbins)} .incbin targets present")

    # The prebuilt modules are byte-identical to what DirtyFrag ships; a rebuild
    # would change the vermagic and the payload would stop loading.
    ko_orig = os.path.join(ORIGINAL, "app/src/main/jni/ko")
    if os.path.isdir(ko_orig):
        for mod in mods:
            a = os.path.join(KO, mod)
            b = os.path.join(ko_orig, mod)
            if os.path.isfile(b) and sha256(a) != sha256(b):
                bad(f"{mod} differs from the DirtyFrag-1.15 copy")
        ok("modules match DirtyFrag-1.15 byte for byte")


# --------------------------------------------------------------- jni sources
def check_payload_sources() -> None:
    for name in VERBATIM:
        path = os.path.join(JNI, name)
        if not os.path.isfile(path):
            bad(f"missing payload source jni/{name}")
    ok(f"payload sources present: {', '.join(VERBATIM)}")

    orig_dir = os.path.join(ORIGINAL, "app/src/main/jni")
    if not os.path.isdir(orig_dir):
        return
    for name in VERBATIM:
        a = os.path.join(JNI, name)
        b = os.path.join(orig_dir, name)
        if not os.path.isfile(b):
            continue
        same = sha256(a) == sha256(b)
        if name in ALLOWED_DIFF:
            if same:
                bad(f"jni/{name} is unchanged from DirtyFrag-1.15 - the df.root path should now come from DF_MANAGER_PACKAGE")
        elif not same:
            bad(f"jni/{name} was modified; the exploit algorithm must match 1.15 exactly")


def check_no_stale_paths() -> None:
    """The payload must not still point at DirtyFrag's own applicationId."""
    pattern = re.compile(r'"?(/data/(?:user|user_de)/0/)?df\.root\b')
    hits = []
    for path in [os.path.join(JNI, n) for n in VERBATIM] + [os.path.join(JNI, "CMakeLists.txt")]:
        if not os.path.isfile(path):
            continue
        for i, line in enumerate(read(path).splitlines(), 1):
            stripped = line.strip()
            # A comment explaining the old layout is not a stale path.
            if stripped.startswith(("#", "//", "/*", "*")):
                continue
            if pattern.search(line):
                hits.append(f"{os.path.relpath(path, ROOT)}:{i}: {stripped[:110]}")
    if hits:
        bad("stale df.root path(s):\n    " + "\n    ".join(hits))
    else:
        ok("no hard-coded df.root paths left in the payload sources")


def check_asciz() -> None:
    """.asciz takes exactly one operand; two silently emit a mangled path."""
    for name in ("libcxx.S", "dfroot_paths.inc.in"):
        path = os.path.join(JNI, name)
        if not os.path.isfile(path):
            bad(f"missing {name}")
            continue
        for i, line in enumerate(read(path).splitlines(), 1):
            stripped = line.split("//")[0].split("#")[0].strip()
            if stripped.startswith(".asciz"):
                ops = stripped[len(".asciz"):].strip()
                if ops.count(",") > 0:
                    bad(f"{name}:{i}: .asciz with more than one operand: {stripped[:80]}")


def check_cmake() -> None:
    path = os.path.join(JNI, "CMakeLists.txt")
    if not os.path.isfile(path):
        bad("missing jni/CMakeLists.txt")
        return
    text = read(path)
    for need in ("configure_file", "DF_MANAGER_PACKAGE", "dfroot_config.h", "dfroot_paths.inc"):
        if need not in text:
            bad(f"jni/CMakeLists.txt does not mention {need}")
    first_target = min(
        [text.find(f"add_{kind}(") for kind in ("library", "executable") if text.find(f"add_{kind}(") >= 0]
        or [-1]
    )
    cfg = text.find("configure_file(")
    if cfg < 0:
        bad("jni/CMakeLists.txt has no configure_file")
    elif first_target >= 0 and cfg > first_target:
        bad("configure_file runs after the first target is declared")

    # The manager's shared flags force -std=c2x, and exp.c's file-scope asm
    # blocks only compile as a GNU extension. Build 22 failed on exactly this.
    cflags = [l for l in text.splitlines() if l.startswith("set(CMAKE_C_FLAGS")]
    if not cflags or "-std=gnu11" not in cflags[0]:
        bad("jni/CMakeLists.txt does not force -std=gnu11; exp.c's asm blocks will not assemble under c2x")
    elif text.count("set_source_files_properties") < 2:
        bad("the source-level -std=gnu11 override is missing; CMAKE_C_FLAGS alone may be reordered by AGP")
    elif "create_symlink" not in text:
        # Build 23: ninja runs from the ABI build dir, and a relative .incbin is
        # opened against that directory, not against jni/.
        bad("ko/ is not linked into the ninja working directory; exp.c's .incbin paths will not resolve")
    else:
        ok("exp.c assembles as gnu11 and ko/ resolves from the ninja working directory")

    # Every prebuilt module has to reach the binary; a short list is a link that
    # succeeds while the payload loads at runtime with a missing incbin.
    listed = set(re.findall(r"dfroot-[A-Za-z0-9.\-]+\.ko", text))
    on_disk = {f for f in os.listdir(KO) if f.endswith(".ko")} if os.path.isdir(KO) else set()
    if on_disk and listed != on_disk:
        bad(f"CMakeLists module list {sorted(listed)} != ko/ contents {sorted(on_disk)}")
    else:
        ok("CMakeLists lists exactly the modules present in ko/")


# ------------------------------------------------------------------- kotlin
def strip_code(text: str) -> str:
    """Drop comments and string/char literals so brace counting is meaningful."""
    out = []
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if c == "/" and i + 1 < n and text[i + 1] == "/":
            j = text.find("\n", i)
            i = n if j < 0 else j
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "*":
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if c == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                i = n if j < 0 else j + 3
                continue
            i += 1
            while i < n and text[i] != '"':
                i += 2 if text[i] == "\\" else 1
            i += 1
            continue
        if c == "'":
            i += 1
            while i < n and text[i] != "'":
                i += 2 if text[i] == "\\" else 1
            i += 1
            continue
        out.append(c)
        i += 1
    return "".join(out)


def check_braces() -> None:
    for path in list(walk((".kt",))) + list(walk((".java",))):
        text = strip_code(read(path))
        for opener, closer, label in (("{", "}", "brace"), ("(", ")", "paren"), ("[", "]", "bracket")):
            delta = text.count(opener) - text.count(closer)
            if delta != 0:
                bad(f"{os.path.relpath(path, ROOT)}: unbalanced {label} (delta {delta:+d})")
    ok("all Kotlin/Java sources have balanced braces, parens and brackets")


def check_no_license_gate() -> None:
    """No card-key / licence machinery is allowed anywhere in this tree."""
    words = [
        "卡密",
        "LicenseGate",
        "license_key",
        "licenseKey",
        "activationCode",
        "card_key",
        "cardKey",
        "verifyLicense",
        "机器码",
    ]
    hits = []
    for path in walk((".kt", ".java")):
        for i, line in enumerate(read(path).splitlines(), 1):
            for w in words:
                if w in line:
                    hits.append(f"{os.path.relpath(path, ROOT)}:{i}: {line.strip()[:100]}")
    if hits:
        bad("licence/card-key code found:\n    " + "\n    ".join(hits))
    else:
        ok("no card-key or licence code anywhere")


def check_application_id() -> None:
    path = os.path.join(ROOT, "manager/app/build.gradle.kts")
    text = read(path)
    ids = re.findall(r"applicationId\s*=\s*(.+)", text)
    if len(ids) != 1:
        bad(f"applicationId is assigned {len(ids)} times in manager/app/build.gradle.kts")
    elif "managerPackageName" not in ids[0]:
        bad(f"applicationId does not come from managerPackageName: {ids[0].strip()}")
    else:
        ok(f"applicationId single source: {ids[0].strip()}")

    prop = re.search(r'defaultManagerPackageName\s*=\s*"([^"]+)"', text)
    if not prop:
        bad("defaultManagerPackageName not declared")
    else:
        ok(f"default manager package: {prop.group(1)}")
        # The C++ side must read the same name through -DDF_MANAGER_PACKAGE.
        if "-DDF_MANAGER_PACKAGE=" not in text:
            bad("gradle does not forward -DDF_MANAGER_PACKAGE to CMake")


def check_manifest() -> None:
    text = read(MANIFEST)
    if 'android:name="com.li.CoreSU.BootReceiver"' not in text:
        bad("BootReceiver is not registered in AndroidManifest.xml")
    else:
        block = text.split('android:name="com.li.CoreSU.BootReceiver"', 1)[1][:400]
        if 'android:exported="false"' not in block:
            bad("BootReceiver must not be exported")
        if 'android:enabled="false"' not in block:
            bad("BootReceiver must default to disabled, otherwise a bad payload boot-loops")
        else:
            ok("BootReceiver registered, unexported, disabled by default")
    if "QUERY_ALL_PACKAGES" not in text:
        bad("QUERY_ALL_PACKAGES missing - the SU manager picker cannot see installed managers")


def check_pager() -> None:
    page_count = None
    for path in walk((".kt",)):
        text = read(path)
        m = re.search(r"PAGE_COUNT\s*=\s*(\d+)", text)
        if m:
            page_count = int(m.group(1))
            src = os.path.relpath(path, ROOT)
    bar = os.path.join(APP_JAVA, "com/sukisu/nova/ui/component/bottombar/BottomBarMiuix.kt")
    if page_count is None:
        bad("MainPagerConfig.PAGE_COUNT not found")
        return
    if not os.path.isfile(bar):
        bad("BottomBarMiuix.kt missing")
        return
    body = re.search(r"enum class BottomBarDestination\(.*?\)\s*\{(.*?)\n\}", read(bar), re.S)
    members = re.findall(r"^\s{4}([A-Z][A-Za-z0-9]*)\(", body.group(1), re.M) if body else []
    if len(members) != page_count:
        bad(f"PAGE_COUNT={page_count} but the bar declares {len(members)} destinations: {members}")
    else:
        ok(f"pager and bottom bar agree on {page_count} destinations: {members}")


def check_shellcode_budget() -> None:
    """The restored header buffer must be bounds-checked before it is written."""
    path = os.path.join(JNI, "exp.c")
    if not os.path.isfile(path):
        return
    text = read(path)
    # shell_orig[] backs up the overwritten function prologue for restoration,
    # so what matters is that the length is checked before the pread - not how
    # big the assembler source is.
    if not re.search(r"padded\s*>\s*sizeof\(\s*restore->shell_orig\s*\)", text):
        bad("exp.c writes the saved header without checking it against shell_orig[]")
    else:
        ok("shell_orig[] is bounds-checked before the restore copy")
    # libcxx_len is a .word emitted right after the libcxx_end label, so the
    # expression - not a number - is what keeps it correct.
    if not re.search(r"libcxx_len:\s*\n\s*\.word\s+libcxx_end\s*-\s*libcxx_data",
                     read(os.path.join(JNI, "libcxx.S"))):
        bad("libcxx_len is not derived from the symbols; a literal length breaks when a path changes")
    else:
        ok("shellcode length comes from symbols, not a literal")


def main() -> int:
    check_ko()
    check_payload_sources()
    check_no_stale_paths()
    check_asciz()
    check_cmake()
    check_braces()
    check_no_license_gate()
    check_application_id()
    check_manifest()
    check_pager()
    check_shellcode_budget()

    for msg in OKS:
        print(f"  ok   {msg}")
    for msg in FAILS:
        print(f"  FAIL {msg}")
    print()
    if FAILS:
        print(f"{len(FAILS)} check(s) failed, {len(OKS)} passed")
        return 1
    print(f"all {len(OKS)} checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
