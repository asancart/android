#!/usr/bin/env python3
"""No secret in a commit (T10.49, REQ-SEC-010): a ci-local and CI step.

    python3 -I .github/scripts/secret_scan.py --range origin/main..HEAD   # what each commit of the range adds
    python3 -I .github/scripts/secret_scan.py --tree                      # every tracked file as it is now

Reads the lines each commit adds and its message, so a secret that a later commit takes out again is found
too: it stays in the history. Finds the platform's own secrets, private keys, the keys of known services,
passwords and keys assigned to a name, and files that only ever hold secrets (.env, *.key, keystores).
Prints where, never the secret. Exit 0 when there is none, 1 when there is, 2 when it can't run.

A value or a file made up for a test or a document: secret_scan_allowed.txt beside this file has its SHA-256
(of a file: of its path), which the finding names, and why it is no secret. Never put a real one there: take it out of the
commit, and change it wherever it is used once the commit has been pushed.
Standard library only.
"""
import argparse
import hashlib
import os
import re
import subprocess
import sys

ALLOWED = os.path.join(os.path.dirname(os.path.abspath(__file__)), "secret_scan_allowed.txt")
OPTION = r"(?<!\S)--(?i:[a-z0-9-]*(?:password|passwd|passphrase|secret|token|credential|key))[ \t]+[\"'`]?"
END = r"(?=[\s\"'`,;)\]}&|<\\]|$)"
PATTERNS = {
    "platform secret": r"(?:ac_live_|ac_test_|ac_ent_|ac_cbs_|dvc_)[A-Za-z0-9_-]{43}(?![A-Za-z0-9_-])",
    # with a line of the key after the header, or its start: the header alone is a name in code and docs
    "private key": r"-----BEGIN (?:[A-Z]+ )*PRIVATE KEY(?: BLOCK)?-----(?:$|\\n|\s*[A-Za-z0-9+/=]{16})",
    "age key": r"AGE-SECRET-KEY-1[0-9A-Z]{50,}",
    "AWS key": r"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b",
    "GitHub token": r"\bgh[pousr]_[A-Za-z0-9]{36}\b|\bgithub_pat_[A-Za-z0-9_]{60,}",
    "Google key": r"\bAIza[0-9A-Za-z_-]{35}\b",
    "Slack token": r"\bxox[baprs]-[0-9A-Za-z-]{20,}",
    "JWT": r"\beyJ[A-Za-z0-9_-]{15,}\.eyJ[A-Za-z0-9_-]{15,}\.[A-Za-z0-9_-]{20,}",
    # its key is part of the address (T11.36)
    "Kavenegar key": r"(?i:kavenegar\.com/v1/)([A-Za-z0-9+/_=%-]{20,}?)(?=/|[\s\"']|$)",
    "password in a URL": r"\b[a-z][a-z0-9+.-]*://[^\s/:@\"'`]*:((?=[^\s/@]*[0-9])(?=[^\s/@]*[A-Za-z])[^\s/@\"'`${}<>]{8,})@",
    # NAME=value, name: "value", --name=value, --name value: only a literal of 20 characters or more with a letter and a
    # digit, that stands alone: what follows is not a ".", "(" or "$" of an expression
    "assigned secret": r"(?:(?i:password|passwd|passphrase|secret|token|credential|api[_-]?key|access[_-]?key|private[_-]?key)"
                       r"(?i:[a-z0-9_-]{0,24})[\"'`]?\s*[:=]\s*[\"'`]?|" + OPTION + r")"
                       r"((?:[a-z0-9]{1,8}:)?(?=[A-Za-z+/_=-]*[0-9])(?=[0-9+/_=-]*[A-Za-z])[A-Za-z0-9+/_=-]{20,})" + END,
    # A password somebody thought of, after a name for passwords or API keys, also "password `value`": 8 characters or more
    # with a small letter, a digit and a capital or a sign; or 12 with a letter and a digit. Not config.value2,
    # and no file name
    "password": r"(?:(?i:password|passwd|passphrase|api[_-]?key)(?i:[a-z0-9_-]{0,24})(?:[\"'`]?\s*[:=]\s*[\"'`]?|[^`:=]{0,20}`)|" + OPTION + r")"
                r"(?![A-Za-z_]\w*\.[A-Za-z]|[\w./-]+\.[a-z]{2,4}(?![\w!]))((?=[^\s\"'`]*[0-9])(?:(?=[^\s\"'`]*[a-z])(?=[^\s\"'`]*[A-Z!@#%^*?+~])|(?=[^\s\"'`]*[A-Za-z])(?=[^\s\"'`]{12}))"
                r"[A-Za-z0-9!@#%^*?+~=_./-]{8,})" + END,
}
PATTERNS = {k: re.compile(v) for k, v in PATTERNS.items()}
SECRET_FILES = re.compile(r"(?:^|/)(?:\.env|\.env\.local|id_(?:rsa|ecdsa|ed25519)|[^/]+\.(?:key|p12|pfx|jks|keystore)|[^/]*private[^/]*\.(?:asc|pem))$")
MAX_LINE = 200_000


def allowed(text):
    """{sha256} of the list: "<sha256>  <why>" lines, # comments."""
    out = set()
    for n, line in enumerate(text.splitlines(), 1):
        line = line.split("#", 1)[0].strip()
        if not line:
            continue
        m = re.fullmatch(r"([0-9a-f]{64})\s+(\S.*)", line)
        if not m:
            raise ValueError(f"line {n}: want a SHA-256 and the reason")
        out.add(m.group(1))
    return out


def scan_line(line, ok):
    """[(kind, sha256)] of the secrets in one line."""
    found = []
    for kind, pattern in PATTERNS.items():
        for m in pattern.finditer(line[:MAX_LINE]):
            digest = hashlib.sha256((m.group(1) if m.groups() else m.group(0)).encode()).hexdigest()
            if digest not in ok and digest not in [d for _, d in found]:
                found.append((kind, digest))
    return found


def scan_name(path, ok):
    """A file that only ever holds secrets; the SHA-256 is of its path."""
    digest = hashlib.sha256(path.encode()).hexdigest()
    return [(path, "file for secrets", digest)] if SECRET_FILES.search(path) and digest not in ok else []


def git(*args):
    r = subprocess.run(["git", *args], capture_output=True)
    if r.returncode:
        raise RuntimeError(f"git {args[0]}: {r.stderr.decode('utf-8', 'replace').strip()}")
    return r.stdout.decode("utf-8", "replace")


def scan_commit(commit, ok):
    """[(where, kind, sha256)] of what one commit adds, against its first parent."""
    out = [("its message", *f) for line in git("show", "-s", "--format=%B", commit).splitlines() for f in scan_line(line, ok)]
    path, n = "", 0
    # -m --first-parent: a merge's own changes too. No renames, no colours, no external diff, whatever the user's config
    diff = git("-c", "core.quotePath=false", "show", "-m", "--first-parent", "--no-renames", "--no-color", "--no-ext-diff",
               "--no-textconv", "--text", "--src-prefix=a/", "--dst-prefix=b/", "--format=", "-U0", commit)
    header = False
    for line in diff.split("\n"):
        if line.startswith("diff --git "):
            header = True
        elif header and line.startswith("+++ "):
            path = line[6:].rstrip("\t") if line.startswith("+++ b/") else ""
            out += scan_name(path, ok)
        elif line.startswith("@@ "):
            header = False
            n = int(re.match(r"@@ -\S+ \+(\d+)", line).group(1)) - 1
        elif line.startswith("+") and not header:
            n += 1
            out += [(f"{path}:{n}", *f) for f in scan_line(line[1:], ok)]
    return out


def scan_tree(ok):
    out = []
    for path in git("ls-files", "-z").split("\0"):
        if not path or not os.path.isfile(path):
            continue
        out += scan_name(path, ok)
        with open(path, encoding="utf-8", errors="replace") as f:
            out += [(f"{path}:{n}", *x) for n, line in enumerate(f, 1) for x in scan_line(line.rstrip("\n"), ok)]
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    what = ap.add_mutually_exclusive_group(required=True)
    what.add_argument("--range", help="commits, e.g. origin/main..HEAD")
    what.add_argument("--tree", action="store_true", help="every tracked file as it is now")
    args = ap.parse_args(argv)
    try:
        with open(ALLOWED, encoding="utf-8") as f:
            ok = allowed(f.read())
        os.chdir(git("rev-parse", "--show-toplevel").strip())
        if args.tree:
            found, scope = scan_tree(ok), "the tracked files"
        else:
            commits = git("rev-list", "--reverse", args.range).split()
            found = [(f"{c[:10]} {where}", *f) for c in commits for where, *f in scan_commit(c, ok)]
            scope = f"{len(commits)} commit(s)"
    except (RuntimeError, ValueError, OSError) as e:
        print(f"secret scan: can't run: {e}", file=sys.stderr)
        return 2
    for where, kind, digest in found:
        print(f"SECRET {where}: {kind} (sha256 {digest})")
    if found:
        print(f"secret scan: {len(found)} finding(s) in {scope}. Take it out of the commit itself, a commit on top leaves it in the"
              f" history; made up for a test: {os.path.basename(ALLOWED)}")
        return 1
    print(f"secret scan passed: {scope}, no secret")
    return 0


if __name__ == "__main__":
    sys.exit(main())
