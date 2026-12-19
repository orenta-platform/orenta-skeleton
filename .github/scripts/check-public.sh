#!/usr/bin/env bash
# Guard for the public repo (R68): no values of an installation in tracked files or commit authors.
# Usage: bash .github/scripts/check-public.sh [BASE_REF]
#   BASE_REF: commits BASE_REF..HEAD are checked for author e-mails (default: origin/main if present).
set -u
cd "$(git rev-parse --show-toplevel)" || exit 2

DENYLIST=".github/public-denylist.txt"
fail=0
report() { echo "FOUND ($1): $2"; fail=1; }

# Allowed e-mail addresses (ERE, anchored, case-insensitive).
ALLOWED_MAIL='^(noreply@anthropic\.com|[A-Za-z0-9._%+-]+@users\.noreply\.github\.com|[A-Za-z0-9._%+-]+@example\.(com|ch|org))$'
MAIL_RE='[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}'
# Private IPv4 ranges: 10/8, 172.16/12, 192.168/16.
IP_RE='(^|[^0-9.])(10(\.[0-9]{1,3}){3}|172\.(1[6-9]|2[0-9]|3[01])(\.[0-9]{1,3}){2}|192\.168(\.[0-9]{1,3}){2})($|[^0-9])'
# Host paths (brackets keep this script from matching itself).
PATH_RE='/opt/project[s]|/User[s]/|/hom[e]/[A-Za-z_]'

files=()
while IFS= read -r -d '' f; do
  [ -f "$f" ] && grep -Iq . "$f" 2>/dev/null && files+=("$f")
done < <(git ls-files -z)

for f in "${files[@]}"; do
  while IFS= read -r m; do
    [ -n "$m" ] || continue
    printf '%s' "$m" | grep -qiE "$ALLOWED_MAIL" || report "e-mail" "$f: $m"
  done < <(grep -ohE "$MAIL_RE" "$f" | sort -u)
  grep -nE "$IP_RE" "$f" | while IFS= read -r l; do echo "FOUND (private IPv4): $f:$l"; done | grep . && fail=1
  grep -nE "$PATH_RE" "$f" | while IFS= read -r l; do echo "FOUND (host path): $f:$l"; done | grep . && fail=1
done

# Denylist: generic ERE patterns, one per line, '#' starts a comment. Matches of example.* are tolerated.
if [ -f "$DENYLIST" ]; then
  while IFS= read -r pat; do
    case "$pat" in ''|'#'*) continue ;; esac
    for f in "${files[@]}"; do
      [ "$f" = "$DENYLIST" ] && continue
      grep -ohiE "$pat" "$f" | sed -E 's/[^a-zA-Z0-9]$//' | grep -viE '(^|\.)example\.[a-z]+$' | sort -u | while IFS= read -r m; do
        echo "FOUND (denylist): $f: $m"
      done | grep . && fail=1
    done
  done < "$DENYLIST"
fi

# Commit authors and committers of the commits under review.
BASE="${1:-}"
[ -z "$BASE" ] && git rev-parse -q --verify origin/main >/dev/null && BASE=origin/main
if [ -n "$BASE" ] && git rev-parse -q --verify "$BASE" >/dev/null; then
  while IFS= read -r a; do
    [ -n "$a" ] || continue
    printf '%s' "$a" | grep -qiE "$ALLOWED_MAIL" || report "commit e-mail" "$a"
  done < <(git log "$BASE..HEAD" --format='%ae%n%ce' | sort -u)
else
  echo "note: no base ref, commit e-mails not checked"
fi

if [ "$fail" -ne 0 ]; then
  echo "check-public: FAILED (values of an installation must not appear in the public repo, R68)"
  exit 1
fi
echo "check-public: ok (${#files[@]} files)"
