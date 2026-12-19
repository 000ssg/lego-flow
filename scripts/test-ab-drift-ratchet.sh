#!/usr/bin/env bash
# P2-10 negative test (the doc's verification): a deliberate ~10 %
# regression must be caught by the ratchet; in-band values must pass;
# a meaningful improvement must ratchet the baseline down; a missing
# baseline must bootstrap; missing EVAL data must be a hard error.
set -euo pipefail
cd "$(dirname "$0")"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

make_xml() { # $1 = service-client p50 value, $2 = service-server p50 value
  local a="$1" b="$2" r
  for r in 1 2 3 4 5; do
    {
      echo "EVAL redis service-client p50_r${r} ${a} ms"
      echo "EVAL redis service-server p50_r${r} ${b} ms"
    }
  done > "$tmp/eval.xml"
}

write_baseline() { # $1 = client p50, $2 = server p50 (null = bootstrap)
  cat > "$tmp/baseline.json" <<EOF
{
  "ubuntu": {
    "redis": {
      "bandPct": 8,
      "serviceClientP50Ms": $1,
      "serviceServerP50Ms": $2,
      "updatedAt": "2026-12-15"
    }
  }
}
EOF
}

pass=0
fail=0

run() { # runs the ratchet, echoes the exit code
  local code=0
  bash ab-drift-ratchet.sh ubuntu "$tmp/eval.xml" "$tmp/baseline.json" > "$tmp/out" 2>&1 || code=$?
  echo "$code"
}

expect() { # $1 = description, $2 = expected exit code
  local desc="$1" expected="$2" actual
  actual=$(run)
  if [ "$actual" -eq "$expected" ]; then
    echo "PASS: $desc (exit $actual)"
    pass=$((pass + 1))
  else
    echo "FAIL: $desc — expected exit $expected, got $actual" >&2
    sed 's/^/    /' "$tmp/out" >&2
    fail=$((fail + 1))
  fi
}

# 1. In-band: median == baseline → pass, no baseline change.
make_xml 0.06 0.06
write_baseline 0.06 0.06
before=$(cat "$tmp/baseline.json")
expect "in-band median passes" 0
after=$(cat "$tmp/baseline.json")
if [ "$before" = "$after" ]; then
  echo "PASS: in-band run leaves the baseline untouched"
  pass=$((pass + 1))
else
  echo "FAIL: in-band run modified the baseline" >&2
  fail=$((fail + 1))
fi

# 2. THE NEGATIVE TEST: a deliberate ~10 % regression (0.066 vs the
#    0.06 baseline) must be caught — the 8 % band leaves room for runner
#    variance but not for a 10 % regression.
make_xml 0.066 0.06
write_baseline 0.06 0.06
expect "10 % regression is caught (the doc's negative test)" 1

# 3. Improvement: ≥ 2 % better ratchets the baseline down.
make_xml 0.05 0.06
write_baseline 0.06 0.06
expect "improvement passes" 0
new=$(jq -r '.ubuntu.redis.serviceClientP50Ms' "$tmp/baseline.json")
if [ "$new" = "0.05" ]; then
  echo "PASS: ratchet moved the baseline 0.06 -> 0.05"
  pass=$((pass + 1))
else
  echo "FAIL: ratchet did not move the baseline (got $new)" >&2
  fail=$((fail + 1))
fi

# 4. Bootstrap: a null baseline records the median and passes.
make_xml 0.09 0.07
write_baseline null null
expect "bootstrap run passes" 0
newc=$(jq -r '.ubuntu.redis.serviceClientP50Ms' "$tmp/baseline.json")
if [ "$newc" = "0.09" ]; then
  echo "PASS: bootstrap recorded the median (0.09)"
  pass=$((pass + 1))
else
  echo "FAIL: bootstrap did not record the median (got $newc)" >&2
  fail=$((fail + 1))
fi

# 5. Missing EVAL data: hard error (exit 3), never a green pass.
: > "$tmp/eval.xml"
write_baseline 0.06 0.06
expect "missing EVAL data is a hard error" 3

echo "----------------------------------------"
echo "$pass passed, $fail failed"
[ "$fail" -eq 0 ]
