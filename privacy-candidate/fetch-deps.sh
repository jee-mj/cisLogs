#!/usr/bin/env bash
set -euo pipefail
: "${1:?Destination for verified dependencies}"
umask 077
deps=$1
mkdir -p "$deps"
manifest="$(dirname "$0")/dependencies.json"
# All consumers (manual build, host tests, pinned Nix derivations) share this lock.
list=$(python3 - "$manifest" <<'PY'
import json,re,sys
deps=json.load(open(sys.argv[1]))
seen=set()
for d in deps:
    name,url,sha=d["name"],d["url"],d["sha256"]
    if not re.fullmatch(r"[A-Za-z0-9_.-]+[.]jar",name) or name in seen or not re.fullmatch(r"[0-9a-f]{64}",sha):
        raise ValueError("invalid dependency lock")
    if not url.startswith(("https://repo.maven.apache.org/maven2/","https://dl.google.com/dl/android/maven2/")) or not url.endswith("/"+name):
        raise ValueError("invalid verified repository URL")
    seen.add(name)
    print(name,url,sha,sep="\t")
PY
)
while IFS=$'\t' read -r name url sha; do
    file="$deps/$name"
    if [[ ! -f "$file" ]]; then
        pending=$(mktemp "$deps/.download.XXXXXXXX")
        if ! curl --fail --silent --show-error --location --max-time 60 "$url" -o "$pending" ||
            ! echo "$sha  $pending" | sha256sum --check --status; then
            rm -f -- "$pending"; exit 1
        fi
        mv -- "$pending" "$file"
    fi
    echo "$sha  $file" | sha256sum --check --status
done <<< "$list"
