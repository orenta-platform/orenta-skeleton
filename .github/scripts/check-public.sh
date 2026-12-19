#!/usr/bin/env bash
# Guard for the public repo (R68): no values of an installation in tracked files or commit authors.
# Usage: bash .github/scripts/check-public.sh [BASE [HEAD]]
#   BASE..HEAD: the commits under review (author and committer mails); default BASE=origin/main, HEAD=HEAD.
# Per-line escape for the domain check only: "public-ok:domain <reason>" (reason required). Nothing else can be
# exempted inline. This script and the two allow/deny files are exempt by path (owned through CODEOWNERS).
# Optional: PUBLIC_EXTRA_DENYLIST=<path> adds private patterns from outside the repo.
set -u
cd "$(git rev-parse --show-toplevel)" || exit 2
exec python3 -I - "${1:-}" "${2:-HEAD}" <<'PY'
import os, re, subprocess, sys

base, head = sys.argv[1], sys.argv[2]
DENY = ".github/public-denylist.txt"
ALLOW_DOMAINS = ".github/public-allow-domains.txt"
findings = []

def git(*a):
    return subprocess.run(["git", *a], capture_output=True, text=True, check=False).stdout

def lines_of(path):
    return [l.strip() for l in open(path, encoding="utf-8") if l.strip() and not l.lstrip().startswith("#")]

ALLOWED_MAIL = re.compile(r"^(noreply@anthropic\.com|[A-Za-z0-9._%+-]+@users\.noreply\.github\.com|[A-Za-z0-9._%+-]+@example\.(com|ch|org))$", re.I)
ALLOWED_COMMITTER = re.compile(r"^noreply@github\.com$", re.I)
MAIL = re.compile(r"(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-]+)@([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*)")
# hosts after "@" that are refs, not hosts: actions/checkout@v4, image@sha256:..., @refs/heads
REFLIKE = re.compile(r"^(sha\d+|refs|v?\d[\w]*|[0-9a-f]{40})$", re.I)
OKHOSTS = {"example", "localhost"}
IPV4 = re.compile(r"(?<![0-9.])(10(?:\.\d{1,3}){3}|172\.(?:1[6-9]|2\d|3[01])(?:\.\d{1,3}){2}|192\.168(?:\.\d{1,3}){2}"
                  r"|100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])(?:\.\d{1,3}){2}|169\.254(?:\.\d{1,3}){2})(?![0-9])")
IPV6 = re.compile(r"(?<![0-9A-Za-z:])(?:f[cd][0-9A-Fa-f]{2}|fe80)(?::[0-9A-Fa-f]{0,4}){2,}")
HOSTPATH = re.compile(r"/opt/project[s]|/User[s]/|/hom[e]/[A-Za-z_]|/mn[t]/|/Volume[s]/|/roo[t]/|/sr[v]/(?!example/)")
GENERIC_TLD = "com net org io dev app cloud info biz xyz online site tech eu us uk co me tv".split()
COUNTRY_TLD = "ch de li at fr it nl be lu es".split()
PRIVATE_TLD = "local lan internal intranet corp home arpa".split()
TLDS = set(GENERIC_TLD + COUNTRY_TLD + PRIVATE_TLD)
SELF = {".github/scripts/check-public.sh", DENY, ALLOW_DOMAINS}
JAVA_ROOTS = {"java", "javax", "jdk", "sun", "org", "com", "ch", "net", "io"}
DOMAIN = re.compile(r"(?<![A-Za-z0-9_.@/-])((?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.)+([A-Za-z]{2,}))(?![A-Za-z0-9_(-])(?!\.[A-Za-z0-9])")
allowed = [d.lower() for d in lines_of(ALLOW_DOMAINS)] if os.path.exists(ALLOW_DOMAINS) else []

def domain_ok(host):
    h = host.lower()
    return any(h == d or h.endswith("." + d) for d in allowed)

def java_text(line):
    """In Java only string literals and comments can hold a host name (member access in code is not a host)."""
    parts = re.findall(r'"(?:[^"\\]|\\.)*"', line)
    m = re.search(r"//.*|/\*.*|^\s*\*.*", line)
    if m:
        parts.append(m.group(0))
    return " ".join(parts)

def check_line(path, n, line):
    where = f"{path}:{n}"
    domain_exempt = False
    if "public-ok:" in line:
        if re.search(r"public-ok:domain\s+\S", line):
            domain_exempt = True
        else:
            findings.append((where, "invalid escape marker (only public-ok:domain <reason> exists)", "public-ok:"))
    for m in MAIL.finditer(line):
        host = m.group(2)
        if "." in host:
            if not ALLOWED_MAIL.match(m.group(0)):
                findings.append((where, "e-mail address", m.group(0)))
        elif host.lower() not in OKHOSTS and not REFLIKE.match(host):
            findings.append((where, "user at host", m.group(0)))
    for rx, kind in ((IPV4, "private IPv4"), (IPV6, "private IPv6"), (HOSTPATH, "host path")):
        for m in rx.finditer(line):
            findings.append((where, kind, m.group(0)))
    if domain_exempt:
        return
    is_java = path.endswith(".java")
    text = java_text(line) if is_java else line
    for m in DOMAIN.finditer(text):
        host, tld = m.group(1), m.group(2).lower()
        if tld not in TLDS or (is_java and host.split(".")[0].lower() in JAVA_ROOTS) or domain_ok(host):
            continue
        # drop the e-mail form, reported above
        if "@" + host in text:
            continue
        findings.append((where, "domain not on the allowlist", host))

files = []
for f in git("ls-files", "-z").split("\0"):
    if f and os.path.isfile(f):
        try:
            data = open(f, "rb").read()
        except OSError:
            continue
        if b"\0" not in data:
            files.append((f, data.decode("utf-8", "replace")))

patterns = []
for src, extra in ((DENY, False), (os.environ.get("PUBLIC_EXTRA_DENYLIST", ""), True)):
    if not src:
        continue
    label = "extra denylist" if extra else src
    try:
        entries = lines_of(src)
    except (OSError, UnicodeDecodeError):
        print(f"check-public: {label} not readable"); sys.exit(2)
    for k, p in enumerate(entries, 1):
        try:
            patterns.append((re.compile(p, re.I), extra))
        except re.error:
            print(f"check-public: {label} has an invalid pattern (entry {k})"); sys.exit(2)

for f, text in files:
    if f in SELF:
        continue
    for n, line in enumerate(text.splitlines(), 1):
        check_line(f, n, line)
        for rx, hide in patterns:
            for m in rx.finditer(line):
                findings.append((f"{f}:{n}", "denylist", "<match hidden>" if hide else m.group(0)))

# commits under review (merge commits are GitHub's own and skipped)
if not base:
    r = subprocess.run(["git", "rev-parse", "-q", "--verify", "origin/main"], capture_output=True, text=True)
    base = "origin/main" if r.returncode == 0 else ""
if base and subprocess.run(["git", "rev-parse", "-q", "--verify", base], capture_output=True).returncode == 0:
    for row in git("log", "--no-merges", "--format=%h %ae %ce", f"{base}..{head}").splitlines():
        sha, ae, ce = row.split(" ")
        if not ALLOWED_MAIL.match(ae):
            findings.append((f"commit {sha}", "author e-mail", ae))
        if not (ALLOWED_MAIL.match(ce) or ALLOWED_COMMITTER.match(ce)):
            findings.append((f"commit {sha}", "committer e-mail", ce))
else:
    print("note: no base ref, commit e-mails not checked")

for where, kind, token in findings:
    print(f"FOUND {where}: {kind}: {token}")
if findings:
    print(f"check-public: FAILED ({len(findings)} findings; values of an installation must not appear in the public repo, R68)")
    sys.exit(1)
print(f"check-public: ok ({len(files)} files)")
PY
