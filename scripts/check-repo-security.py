#!/usr/bin/env python3
"""Repository content and capability security gate.

This is deliberately content-based, not a per-file hash allowlist: a new file or
a new JSON option is accepted automatically as long as its type is allowed and
its content does not cross an execution boundary. The only maintained lists are
the trusted source scopes that may use process execution, root/shell commands,
dynamic code loading, network clients, or Gradle Exec tasks.

Blocked regardless of file:
  * unknown file types/paths, symlinks/submodules, unexpected executable bits
  * download-and-execute patterns, eval/child_process/subprocess-style primitives
  * root/shell command tokens outside the trusted root/shell scopes
  * process execution, dynamic/native loading or network clients outside their
    trusted scopes
  * combining process/dynamic execution with network or Base64 handling

Usage:
  python3 scripts/check-repo-security.py
  python3 scripts/check-repo-security.py --root PATH
"""

from __future__ import annotations

import argparse
import json
import posixpath
import re
import subprocess
import sys
from pathlib import Path

ALLOWLIST_REL = "scripts/repo-security-allowlist.json"
ALLOWLIST_FORMAT = "hyperglow-repo-security-v2"

BINARY_EXTENSIONS = {
    ".gif", ".jar", ".jks", ".jpeg", ".jpg", ".png", ".ttf", ".webp",
}
CAPABILITY_SOURCE_EXTENSIONS = {".kt", ".java", ".aidl", ".kts"}
CODE_SCAN_EXTENSIONS = CAPABILITY_SOURCE_EXTENSIONS | {
    ".js", ".mjs", ".py", ".sh", ".ps1", ".bat", ".yml", ".yaml", ".html",
    ".gradle",
}
C_STYLE_COMMENT_EXTENSIONS = {".kt", ".java", ".aidl", ".kts", ".gradle", ".js", ".mjs"}

ROOT_OR_SHELL_RE = re.compile(
    r"(?<![A-Za-z0-9_\u00c0-\u024f])"
    r"(?:sudo|nsenter|ksu|doas|su)"
    r"(?![A-Za-z0-9_\u00c0-\u024f])"
    r"|/data/adb/"
    r"|/system/(?:x)?bin/su\b"
    r"|/sbin/su\b"
    r"|/debug_ramdisk/su\b"
    r"|/data/adb/ksu\b"
)
PROCESS_EXEC_RE = re.compile(
    r"Runtime\s*\.\s*getRuntime\s*\(\s*\)\s*\.\s*exec\b"
    r"|\bProcessBuilder\s*\("
    r"|\bProcessImpl\b"
    r"|java\.lang\.ProcessBuilder"
)
DYNAMIC_LOAD_RE = re.compile(
    r"\b(?:DexClassLoader|PathClassLoader|InMemoryDexClassLoader|BaseDexClassLoader)\b"
    r"|System\s*\.\s*load(?:Library)?\s*\("
)
NETWORK_CLIENT_RE = re.compile(
    r"\b(?:OkHttpClient|HttpURLConnection|HttpClient|URLConnection|Socket|ServerSocket)\b"
    r"|openConnection\s*\("
    r"|\bjava\.net\.URL\b"
    r"|\bURL\s*\("
)
BASE64_RE = re.compile(
    r"android\.util\.Base64|\bBase64\.decode\b|\bBase64\b"
)
GRADLE_EXEC_RE = re.compile(
    r"\btasks\.register\s*<\s*Exec\s*>"
    r"|\btasks\.register\s*\(\s*Exec\b"
    r"|\bcommandLine\s*\("
    r"|\bproject\.exec\b"
    r"|\bproviders\.exec\b"
    r"|\bexec\s*\{"
)

BLOCKED_REMOTE_EXEC_PATTERNS = [
    (
        re.compile(
            r"(?i)(?:^|[;&|(\s])(?:curl|wget)\b[^\r\n|]{0,500}\|\s*"
            r"(?:sudo\s+)?(?:sh|bash|zsh|dash|ksh|python[0-9.]*|perl|ruby|node|php)\b"
        ),
        "remote download piped into an interpreter",
    ),
    (
        re.compile(
            r"(?i)\bbase64\s+(?:-d|--decode)\b[^\r\n|]{0,300}\|\s*"
            r"(?:sudo\s+)?(?:sh|bash|zsh|python[0-9.]*|perl|ruby|node|php)\b"
        ),
        "base64-decoded payload piped into an interpreter",
    ),
    (
        re.compile(r"(?i)\b(?:sh|bash|zsh)\s+-c\s+[\"']?\$\((?:curl|wget)\b"),
        "shell evaluates a remote download",
    ),
    (
        re.compile(
            r"(?i)\b(?:Invoke-Expression|iex)\b[^\r\n]{0,240}"
            r"(?:DownloadString|DownloadFile|Invoke-WebRequest|Net\.WebClient|\biwr\b|\bcurl\b|\bwget\b)"
        ),
        "PowerShell evaluates a remote download",
    ),
    (
        re.compile(r"(?i)\b(?:DownloadString|DownloadData)\s*\("),
        "PowerShell .NET download API",
    ),
]

JS_DANGER_RE = re.compile(
    r"\bchild_process\b"
    r"|\beval\s*\("
    r"|\bnew\s+Function\s*\("
    r"|\bprocess\.binding\b"
    r"|\bvm\.runIn(?:New|This)?Context\b"
)
PY_DANGER_RE = re.compile(
    r"\b(?:subprocess|os\.system|os\.popen|os\.exec\w*|pty\.spawn|ctypes)\b"
    r"|\beval\s*\("
    r"|\bexec\s*\("
)
PS_DANGER_RE = re.compile(
    r"(?i)\b(?:Invoke-Expression|iex|Start-Process|Add-Type|Net\.WebClient|WebClient"
    r"|DownloadString|DownloadFile|Invoke-WebRequest|iwr)\b"
)
BAT_DANGER_RE = re.compile(
    r"(?i)\b(?:powershell|pwsh|mshta|wscript|cscript|regsvr32|certutil|bitsadmin"
    r"|Invoke-Expression|IEX)\b"
)
SHELL_EVAL_RE = re.compile(r"(?m)(?:^|[;&|(){}]|\$\()\s*eval(?:\s|$)")
CHMOD_GRADLEW_RE = re.compile(r"^chmod \+x \./gradlew$")


def fail_usage(message: str) -> None:
    print(f"[repo-security] {message}", file=sys.stderr)
    raise SystemExit(2)


def load_allowlist(path: Path) -> dict:
    try:
        raw = path.read_text(encoding="utf-8")
    except OSError as exc:
        fail_usage(f"cannot read allowlist {path}: {exc}")
    try:
        data = json.loads(raw)
    except json.JSONDecodeError as exc:
        fail_usage(f"invalid JSON in {path}: {exc}")
    if not isinstance(data, dict) or data.get("format") != ALLOWLIST_FORMAT:
        fail_usage(f"{path} must use format {ALLOWLIST_FORMAT!r}")
    required = [
        "allowedExtensions",
        "allowedExtensionless",
        "allowedExecutablePaths",
        "binaryPathRules",
        "trustedScopes",
    ]
    for key in required:
        if key not in data:
            fail_usage(f"{path} is missing {key!r}")
    scopes = data["trustedScopes"]
    if not isinstance(scopes, dict):
        fail_usage("trustedScopes must be an object")
    for group, patterns in scopes.items():
        if not isinstance(patterns, list) or not all(isinstance(p, str) for p in patterns):
            fail_usage(f"trustedScopes.{group} must be a string list")
    return data


def glob_match(pattern: str, path: str) -> bool:
    """Small glob matcher: * stays inside one segment, ** crosses segments."""
    regex: list[str] = []
    i = 0
    while i < len(pattern):
        if pattern.startswith("**/", i):
            regex.append("(?:.*/)?")
            i += 3
        elif pattern.startswith("**", i):
            regex.append(".*")
            i += 2
        elif pattern[i] == "*":
            regex.append("[^/]*")
            i += 1
        else:
            regex.append(re.escape(pattern[i]))
            i += 1
    return re.fullmatch("".join(regex), path) is not None


def scope_allows(allowlist: dict, group: str, path: str) -> bool:
    return any(
        glob_match(pattern, path)
        for pattern in allowlist["trustedScopes"].get(group, [])
    )


def list_allowlist(allowlist: dict, key: str) -> list[str]:
    values = allowlist.get(key, [])
    if not isinstance(values, list) or not all(isinstance(v, str) for v in values):
        fail_usage(f"{key} must be a string list")
    return values


def git_tracked_entries(root: Path) -> list[tuple[str, str, str]]:
    """Return (mode, path, object_id) for every tracked index entry."""
    try:
        result = subprocess.run(
            ["git", "-C", str(root), "ls-files", "-s", "-z"],
            check=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
    except (OSError, subprocess.CalledProcessError) as exc:
        fail_usage(f"git ls-files failed: {exc}")
    entries: list[tuple[str, str, str]] = []
    seen: set[str] = set()
    for record in result.stdout.split(b"\0"):
        if not record:
            continue
        try:
            meta, raw_path = record.split(b"\t", 1)
            mode, object_id, stage = meta.decode("ascii").split()
            path = raw_path.decode("utf-8")
        except (ValueError, UnicodeDecodeError) as exc:
            raise ValueError(f"cannot parse git ls-files entry: {exc}")
        if stage != "0":
            raise ValueError(f"unmerged index entry: {path}")
        if path in seen:
            raise ValueError(f"duplicate tracked path: {path}")
        seen.add(path)
        entries.append((mode, path, object_id))
    # Local pre-commit runs may not have the two security files in the index yet;
    # always include them so the checker and its allowlist cannot hide untracked.
    for required_path in (ALLOWLIST_REL, "scripts/check-repo-security.py"):
        if required_path in seen:
            continue
        candidate = root / Path(*required_path.split("/"))
        if candidate.is_file() and not candidate.is_symlink():
            entries.append(("100644", required_path, "working-tree"))
            seen.add(required_path)
    if not entries:
        raise ValueError("git index contains no tracked files")
    entries.sort(key=lambda item: item[1])
    return entries


def strip_c_style_comments(text: str) -> str:
    """Remove // and /* */ comments while preserving newlines and string literals."""
    out: list[str] = []
    i = 0
    n = len(text)
    in_line = False
    in_block = False
    quote: str | None = None
    triple = False
    while i < n:
        if in_line:
            if text[i] == "\n":
                in_line = False
                out.append("\n")
            i += 1
            continue
        if in_block:
            if text.startswith("*/", i):
                in_block = False
                i += 2
            else:
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            continue
        if quote is not None:
            if triple:
                if text.startswith(quote * 3, i):
                    out.append(quote * 3)
                    i += 3
                    quote = None
                    triple = False
                else:
                    out.append(text[i])
                    i += 1
                continue
            if text[i] == "\\" and i + 1 < n:
                out.append(text[i : i + 2])
                i += 2
                continue
            if text[i] == quote:
                out.append(text[i])
                quote = None
            elif text[i] == "\n":
                out.append("\n")
                quote = None
            else:
                out.append(text[i])
            i += 1
            continue
        if text.startswith("//", i):
            in_line = True
            i += 2
            continue
        if text.startswith("/*", i):
            in_block = True
            i += 2
            continue
        if text.startswith('"""', i):
            triple = True
            quote = '"'
            out.append('"""')
            i += 3
            continue
        if text[i] in ('"', "'", "`"):
            quote = text[i]
            out.append(text[i])
            i += 1
            continue
        out.append(text[i])
        i += 1
    return "".join(out)


def add_error(errors: list[str], path: str, message: str, line: int | None = None) -> None:
    location = f"{path}:{line}" if line else path
    errors.append(f"{location}: {message}")


def validate_path_rules(
    path: str,
    mode: str,
    allowlist: dict,
    errors: list[str],
) -> None:
    if (
        not path
        or path.startswith("/")
        or "\\" in path
        or "\x00" in path
        or any(ord(ch) < 0x20 for ch in path)
        or ".." in path.split("/")
        or "" in path.split("/")
    ):
        add_error(errors, path, "unsafe or non-canonical repository path")
        return

    allowed_extensions = set(allowlist["allowedExtensions"])
    allowed_extensionless = set(allowlist["allowedExtensionless"])
    allowed_executable_paths = set(allowlist["allowedExecutablePaths"])

    basename = posixpath.basename(path)
    ext = posixpath.splitext(path)[1].lower()

    if mode == "100755":
        if path not in allowed_executable_paths:
            add_error(errors, path, f"executable git mode is not allowlisted (mode {mode})")
    elif mode != "100644":
        add_error(
            errors,
            path,
            f"unsupported git mode {mode} (only regular 100644/100755 files are allowed; "
            "symlinks and submodules are rejected)",
        )
        return

    if path in allowed_executable_paths and mode != "100755":
        add_error(errors, path, "allowlisted executable path is missing git mode 100755")

    if ext:
        if ext not in allowed_extensions:
            add_error(errors, path, f"file extension {ext!r} is not allowlisted")
            return
    elif basename not in allowed_extensionless:
        add_error(errors, path, "extensionless filename is not allowlisted")
        return

    binary_rules = allowlist["binaryPathRules"]
    exact_binary = binary_rules.get("exact", {}).get(ext, [])
    prefix_binary = binary_rules.get("prefix", {}).get(ext, [])
    if ext in {".jar", ".jks"} and path not in exact_binary:
        add_error(errors, path, f"{ext} binary is not in the exact path allowlist")
    if ext == ".ttf" and not any(path.startswith(prefix) for prefix in prefix_binary):
        add_error(errors, path, ".ttf font is outside the allowed font directory")


def validate_content_policy(
    path: str,
    text: str | None,
    allowlist: dict,
    errors: list[str],
) -> None:
    ext = posixpath.splitext(path)[1].lower()

    if text is None or ext not in CODE_SCAN_EXTENSIONS:
        return
    scan_text = strip_c_style_comments(text) if ext in C_STYLE_COMMENT_EXTENSIONS else text

    for pattern, label in BLOCKED_REMOTE_EXEC_PATTERNS:
        match = pattern.search(scan_text)
        if match:
            line = scan_text.count("\n", 0, match.start()) + 1
            add_error(errors, path, f"blocked pattern: {label}", line)

    if ROOT_OR_SHELL_RE.search(scan_text) and not scope_allows(
        allowlist, "rootOrShellCommand", path
    ):
        add_error(errors, path, "root/shell command token outside trusted scope")

    if ext in CAPABILITY_SOURCE_EXTENSIONS:
        has_process = bool(PROCESS_EXEC_RE.search(scan_text))
        has_dynamic = bool(DYNAMIC_LOAD_RE.search(scan_text))
        has_root = bool(ROOT_OR_SHELL_RE.search(scan_text))
        has_network = bool(NETWORK_CLIENT_RE.search(scan_text))
        has_base64 = bool(BASE64_RE.search(scan_text))

        if has_process and not scope_allows(allowlist, "processExecution", path):
            add_error(errors, path, "process execution API outside trusted scope")
        if has_dynamic and not scope_allows(allowlist, "dynamicCodeLoading", path):
            add_error(errors, path, "dynamic/native code loading outside trusted scope")
        if has_network and not scope_allows(allowlist, "networkClient", path):
            add_error(errors, path, "network client API outside trusted scope")

        if (has_process or has_dynamic) and has_network:
            add_error(
                errors,
                path,
                "same file combines process/dynamic-code execution with network client APIs",
            )
        if has_root and has_network:
            add_error(errors, path, "same file combines root/shell command tokens with network client APIs")
        if (has_process or has_dynamic) and has_base64:
            add_error(
                errors,
                path,
                "same file combines process/dynamic-code execution with Base64 handling",
            )

    if ext in {".kts", ".gradle"} and GRADLE_EXEC_RE.search(scan_text):
        if not scope_allows(allowlist, "gradleExec", path):
            add_error(errors, path, "Gradle process execution outside trusted scope")

    if ext in {".js", ".mjs", ".html"}:
        match = JS_DANGER_RE.search(scan_text)
        if match:
            line = scan_text.count("\n", 0, match.start()) + 1
            add_error(errors, path, "blocked JavaScript execution primitive", line)

    if ext == ".py":
        match = PY_DANGER_RE.search(scan_text)
        if match and not scope_allows(allowlist, "pythonDangerous", path):
            line = scan_text.count("\n", 0, match.start()) + 1
            add_error(errors, path, "blocked Python execution primitive", line)

    if ext == ".ps1":
        match = PS_DANGER_RE.search(scan_text)
        if match:
            line = scan_text.count("\n", 0, match.start()) + 1
            add_error(errors, path, "blocked PowerShell download/execution primitive", line)

    if ext == ".bat":
        match = BAT_DANGER_RE.search(scan_text)
        if match:
            line = scan_text.count("\n", 0, match.start()) + 1
            add_error(errors, path, "blocked batch download/execution primitive", line)

    if ext in {".sh", ".yml", ".yaml"}:
        match = SHELL_EVAL_RE.search(scan_text)
        if match:
            line = scan_text.count("\n", 0, match.start()) + 1
            add_error(errors, path, "blocked shell eval", line)

    if ext in {".sh", ".yml", ".yaml", ".ps1", ".bat"}:
        for lineno, line_text in enumerate(text.splitlines(), 1):
            if re.search(r"\bchmod\b", line_text):
                command = line_text.strip()
                if command.startswith("run:"):
                    command = command[len("run:"):].strip()
                if not CHMOD_GRADLEW_RE.match(command):
                    add_error(
                        errors,
                        path,
                        "chmod is only allowlisted for `chmod +x ./gradlew`",
                        lineno,
                    )


def check_repository(root: Path, allowlist: dict) -> int:
    errors: list[str] = []
    entries = git_tracked_entries(root)
    nul_allow = set(list_allowlist(allowlist, "nulByteAllowlist"))

    for mode, path, _ in entries:
        validate_path_rules(path, mode, allowlist, errors)

        file_path = root / Path(*path.split("/"))
        if file_path.is_symlink():
            add_error(errors, path, "working tree file is a symlink")
            continue
        try:
            data = file_path.read_bytes()
        except OSError as exc:
            add_error(errors, path, f"cannot read working tree file: {exc}")
            continue

        text: str | None = None
        ext = posixpath.splitext(path)[1].lower()
        if ext not in BINARY_EXTENSIONS:
            if b"\x00" in data and path not in nul_allow:
                add_error(errors, path, "text file contains NUL byte")
            try:
                text = data.decode("utf-8")
            except UnicodeDecodeError as exc:
                add_error(errors, path, f"text file is not valid UTF-8: {exc}")

        validate_content_policy(path, text, allowlist, errors)

    if errors:
        print(f"Repository security check FAILED ({len(errors)} violation(s)):", file=sys.stderr)
        for item in errors:
            print(f"  - {item}", file=sys.stderr)
        raise SystemExit(1)

    print(
        f"Repository security check passed: {len(entries)} files checked, "
        "trusted capability scopes enforced."
    )
    return len(entries)


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="HyperGlow repository security gate")
    parser.add_argument("--root", default=None, help="repository root (default: script parent)")
    args = parser.parse_args(argv)

    root = Path(args.root).resolve() if args.root else Path(__file__).resolve().parent.parent
    allowlist = load_allowlist(root / ALLOWLIST_REL)
    try:
        check_repository(root, allowlist)
    except (ValueError, OSError) as exc:
        print(f"[repo-security] {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
