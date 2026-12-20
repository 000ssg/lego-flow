#!/usr/bin/env bash
# P2-10: A/B drift ratchet (opt_2, doc/PERFORMANCE_IMPROVEMENTS_2.md §3).
#
# The transport-eval classes are CI-excluded by default (D-36) — they are
# the local evidence base. The `ab-drift-redis` CI job (push to
# master/productize) runs the small hot subset (redis OLTP, the same
# 5-run median shape) and calls this script: it compares each
# service-branch p50 median against the PER-PLATFORM baseline and
# fails when the median leaves the ratchet band (the band is per
# platform — runner variance would otherwise drown the drift signal);
# on a pass with a meaningful improvement (≥ 2 % better) it ratchets
# the baseline DOWN and rewrites the JSON. A missing baseline entry
# bootstraps (first run on a platform: record and pass).
#
# Usage: ab-drift-ratchet.sh <platform> <test-results-xml> <baseline-json>
# Exit:  0 = within band (or bootstrap/ratchet), 1 = drift outside the
#        band, 2 = usage/environment error, 3 = no EVAL data found.
set -euo pipefail

if [ "$#" -ne 3 ]; then
  echo "usage: $0 <platform> <test-results-xml> <baseline-json>" >&2
  exit 2
fi
platform="$1"
xml="$2"
baseline="$3"

if ! command -v jq >/dev/null 2>&1; then
  echo "ERROR: jq is required" >&2
  exit 2
fi
if [ ! -f "$xml" ]; then
  echo "ERROR: test-results XML not found: $xml" >&2
  exit 2
fi

# The EVAL lines land in the XML system-out (newlines escaped); each
# per-run value is one greppable token regardless of the escaping.
median_of() {
  local prefix="$1"
  grep -o "EVAL redis ${prefix} p50_r[0-9]* [0-9.]*" "$xml" \
    | awk '{print $NF}' \
    | sort -n \
    | awk '{a[NR]=$1} END {if (NR==0) exit 3; print a[int((NR+1)/2)]}'
}

fail=0
ratcheted=0
current=$(cat "$baseline")

for entry in "serviceClientP50Ms service-client" "serviceServerP50Ms service-server"; do
  key="${entry%% *}"
  prefix="${entry#* }"
  if ! median=$(median_of "$prefix"); then
    echo "ERROR: no EVAL redis ${prefix} p50 values in $(basename "$xml")" >&2
    exit 3
  fi
  base=$(jq -r --arg p "$platform" --arg k "$key" '.[$p].redis[$k] // "null"' <<<"$current")
  band=$(jq -r --arg p "$platform" '.[$p].redis.bandPct // 25' <<<"$current")
  if [ "$base" = "null" ] || [ -z "$base" ]; then
    echo "BOOTSTRAP: no ${platform}/redis/${key} baseline — recording median ${median} ms"
    current=$(jq --arg p "$platform" --arg k "$key" --argjson v "$median" '.[$p].redis[$k] = $v' <<<"$current")
    ratcheted=1
    continue
  fi
  limit=$(jq -n --argjson b "$base" --argjson p "$band" '$b * (1 + $p / 100)')
  over=$(jq -n --argjson m "$median" --argjson l "$limit" '$m > $l')
  if [ "$over" = "true" ]; then
    echo "DRIFT: redis ${prefix} p50 median ${median} ms exceeds the ratchet limit ${limit} ms (baseline ${base} ms + ${band} % band) on ${platform}" >&2
    fail=1
    continue
  fi
  better=$(jq -n --argjson m "$median" --argjson b "$base" '$m < $b * 0.98')
  if [ "$better" = "true" ]; then
    echo "RATCHET: redis ${prefix} p50 baseline ${base} ms -> ${median} ms (improvement)"
    current=$(jq --arg p "$platform" --arg k "$key" --argjson v "$median" '.[$p].redis[$k] = $v' <<<"$current")
    ratcheted=1
  else
    echo "OK: redis ${prefix} p50 median ${median} ms within ${band} % of baseline ${base} ms (limit ${limit} ms)"
  fi
done

if [ "$ratcheted" -eq 1 ]; then
  current=$(jq --arg p "$platform" --arg d "$(date -u +%F)" '.[$p].redis.updatedAt = $d' <<<"$current")
  printf '%s\n' "$current" > "$baseline"
  echo "BASELINE UPDATED: $baseline"
fi

exit "$fail"
