#!/usr/bin/env bash
# Prints the app version derived from git history (needs full history: fetch-depth 0).
# Output (GitHub Actions $GITHUB_OUTPUT format):
#   version_name=0.1.7
#   version_code=42
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

prop() { grep -E "^$1=" version.properties | cut -d= -f2 | tr -d '[:space:]'; }
major="$(prop major)"
minor="$(prop minor)"

base="$(git log -n 1 --format=%H -- version.properties)"
if [[ -n "$base" ]]; then
  patch="$(git rev-list --count "${base}..HEAD")"
else
  patch="$(git rev-list --count HEAD)"
fi
code="$(git rev-list --count HEAD)"

echo "version_name=${major}.${minor}.${patch}"
echo "version_code=${code}"
