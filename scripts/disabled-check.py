#!/usr/bin/env python3
"""Every unconditional @Disabled test says what it waits for.

    scripts/disabled-check.py [ROOT] [--list]

The reason must name a ticket (`#123`), or start with `design:` (off on purpose) or `manual:` (run by hand). Read offline from the tracked
*.java files; whether the ticket is still open is not checked. @DisabledOnOs and the other conditional annotations are not looked at, and
neither is an annotation inside a comment or a string.

scripts/disabled-allowlist.txt holds the known exceptions, one `path Class#method` a line (`path Class` for a class annotation, nested
classes as `Outer$Inner`). An entry that no longer matches an offending annotation fails too, so the list only shrinks.
Exit status 1 on any finding, or when the tree holds no @Disabled at all (then the scan itself is broken)."""
import os
import re
import subprocess
import sys

ALLOWLIST = "scripts/disabled-allowlist.txt"
REASON = re.compile(r"#\d+|^(design|manual):")
TOKEN = re.compile(r'//[^\n]*|/\*.*?\*/|"""(?:\\.|[^\\])*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'|@?[\w$]+(?:\s*\.\s*[\w$]+)*|\S', re.S)
TYPES = ("class", "interface", "enum", "record", "@interface")


def tokens(text):
    return [(m.group(0), m.start()) for m in TOKEN.finditer(text) if not m.group(0).startswith(("//", "/*"))]


def close(toks, i):
    """Index after the parenthesis group that opens at i."""
    depth = 0
    while i < len(toks):
        depth += {"(": 1, ")": -1}.get(toks[i][0], 0)
        i += 1
        if depth == 0:
            break
    return i


def literal(tok):
    return tok[3:-3].strip() if tok.startswith('"""') else tok[1:-1]


def target(toks, i):
    """The class or method name that the annotations and modifiers from i on belong to, and whether it is a type."""
    while i < len(toks):
        t = toks[i][0]
        if t in TYPES:
            return toks[i + 1][0], True
        if t.startswith("@"):
            i += 1
            if i < len(toks) and toks[i][0] == "(":
                i = close(toks, i)
            continue
        if i + 1 < len(toks) and toks[i + 1][0] == "(":
            return t, False
        i += 1
    return "?", False


def annotations(text):
    """(line, `Outer$Inner#method`, reason) of every unconditional @Disabled in one source."""
    toks = tokens(text)
    constants = {}
    for i, (t, _) in enumerate(toks[:-2]):
        if re.fullmatch(r"\w+", t) and toks[i + 1][0] == "=" and toks[i + 2][0].startswith('"'):
            constants[t] = reason_of(toks, i + 2, {})
    found, types, depth, pending = [], [], 0, None
    for i, (t, at) in enumerate(toks):
        if t in TYPES and i + 1 < len(toks) and re.fullmatch(r"[A-Za-z_$][\w$]*", toks[i + 1][0]) and toks[i - 1][0] != ".":
            pending = toks[i + 1][0]
        elif t == "{":
            depth += 1
            if pending:
                types.append((pending, depth))
                pending = None
        elif t == "}":
            if types and types[-1][1] == depth:
                types.pop()
            depth -= 1
        elif t == ";":
            pending = None
        elif re.fullmatch(r"@(org\s*\.\s*junit\s*\.\s*jupiter\s*\.\s*api\s*\.\s*)?Disabled", t):
            has_args = i + 1 < len(toks) and toks[i + 1][0] == "("
            reason = reason_of(toks, i + 2, constants) if has_args else ""
            name, is_type = target(toks, close(toks, i + 1) if has_args else i + 1)
            owner = "$".join(n for n, _ in types)
            where = (owner + "$" + name if owner else name) if is_type else owner + "#" + name
            found.append((text.count("\n", 0, at) + 1, where, reason))
    return found


def reason_of(toks, i, constants):
    """The string expression from token i up to the closing parenthesis or semicolon, constants of the same file resolved."""
    out = []
    while i < len(toks) and toks[i][0] not in (")", ";"):
        t = toks[i][0]
        if t.startswith('"'):
            out.append(literal(t))
        elif t.split(".")[-1].strip() in constants:
            out.append(constants[t.split(".")[-1].strip()])
        i += 1
    return "".join(out)


def scan(root):
    files = subprocess.run(["git", "ls-files", "-z", "*.java"], cwd=root, capture_output=True, text=True, check=True).stdout.split("\0")
    found = []
    for f in filter(None, files):
        p = os.path.join(root, f)
        if not os.path.isfile(p):
            continue
        with open(p, encoding="utf-8", errors="replace") as source:
            text = source.read()
        if "Disabled" in text:
            found += [(f, *a) for a in annotations(text)]
    return found


def allowlist(root):
    p = os.path.join(root, ALLOWLIST)
    if not os.path.isfile(p):
        return []
    with open(p, encoding="utf-8") as source:
        return [line.strip() for line in source if line.strip() and not line.startswith("#")]


def check(root):
    """(number of annotations, findings)."""
    found = scan(root)
    offending = {f"{f} {where}": f"{f}:{line}" for f, line, where, reason in found if not REASON.search(reason)}
    allowed = allowlist(root)
    findings = [f"{offending[k]}: {k.split(' ', 1)[1]}: the @Disabled reason names no ticket (#123) and has no design: or manual: prefix"
                for k in offending if k not in allowed]
    findings += [f"{ALLOWLIST}: `{k}` matches no @Disabled without a ticket any more: remove the line" for k in allowed if k not in offending]
    if not found:
        findings.append("no @Disabled found in the tracked *.java files: wrong directory or a broken scan")
    return len(found), findings


def main(argv):
    root = os.path.abspath(next((a for a in argv if not a.startswith("--")), "."))
    if "--list" in argv:
        for f, line, where, reason in scan(root):
            print(f"{f}:{line}: {where}: {reason}")
        return 0
    count, findings = check(root)
    for finding in findings:
        print(finding)
    print(f"{count} @Disabled annotations, {len(allowlist(root))} allowlisted, {len(findings)} findings")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
