#!/usr/bin/env bash
# SSH interop harness — drives the OpenSSH `ssh` CLI against a reference (or lego-flow) server.
#
# Usage:
#   ssh-interop.sh [host] [port] [user] [keyfile]
#   defaults: 127.0.0.1 2222 legoflow /tmp/lego-ssh-interop-key
#
# The same case set is used for every cell of the interop matrix (see
# network/ssh/doc/plans/claude-fixes/PLAN.md §2). Exit code: 0 = all pass.
#
# NOTE: password-auth cases are covered by the MINA/lego cells (CLI needs sshpass).

set -u
HOST=${1:-127.0.0.1}
PORT=${2:-2222}
USER=${3:-legoflow}
KEY=${4:-/tmp/lego-ssh-interop-key}
SSH_OPTS="-i $KEY -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o BatchMode=yes -o ConnectTimeout=10 -p $PORT"
PASS=0; FAIL=0

check() { # $1=name $2=expected $3=actual $4=exit
  if [ "$2" = "$3" ] && [ "${4:-0}" = "0" ]; then
    echo "PASS: $1"; PASS=$((PASS+1))
  else
    echo "FAIL: $1 (exit=${4:-?} expected='$2' actual='$3')"; FAIL=$((FAIL+1))
  fi
}
check_contains() { # $1=name $2=needle $3=haystack $4=exit
  case "$3" in
    *"$2"*) echo "PASS: $1"; PASS=$((PASS+1)) ;;
    *) echo "FAIL: $1 (exit=${4:-?} expected contains '$2' actual='$3')"; FAIL=$((FAIL+1)) ;;
  esac
}

echo "== SSH interop: ssh CLI -> $USER@$HOST:$PORT =="

# 1. Version exchange (banner)
BANNER=$(nc -w 5 $HOST $PORT </dev/null 2>/dev/null | head -1)
check_contains "1.version-exchange" "SSH-2.0-" "$BANNER" 0

# 2. KEX + auth + exec echo
# (filter: with UserKnownHostsFile=/dev/null every run prints a host-key warning)
OUT=$(ssh $SSH_OPTS "$USER@$HOST" "echo hello" 2>&1 | grep -v "^Warning: Permanently added"); RC=${PIPESTATUS[0]}
check "2.exec-echo" "hello" "$OUT" $RC

# 3. Exec exit status
ssh $SSH_OPTS "$USER@$HOST" "exit 42" >/dev/null 2>&1; RC=$?
if [ $RC -eq 42 ]; then echo "PASS: 3.exec-exit-status"; PASS=$((PASS+1)); else echo "FAIL: 3.exec-exit-status (rc=$RC)"; FAIL=$((FAIL+1)); fi

# 4. Large output (10 KB)
OUT=$(ssh $SSH_OPTS "$USER@$HOST" "head -c 10000 /dev/zero | tr '\0' 'X'" 2>/dev/null); RC=$?
LEN=${#OUT}
if [ $RC -eq 0 ] && [ "$LEN" -ge 9990 ]; then echo "PASS: 4.large-output ($LEN bytes)"; PASS=$((PASS+1)); else echo "FAIL: 4.large-output (rc=$RC len=$LEN)"; FAIL=$((FAIL+1)); fi

# 5. Binary data round-trip (sha256 compare)
PAYLOAD_FILE=$(mktemp)
head -c 1000 /dev/urandom > "$PAYLOAD_FILE"
LOCAL_HASH=$( { command -v shasum >/dev/null && shasum -a 256 || sha256sum; } < "$PAYLOAD_FILE" | cut -d' ' -f1)
REMOTE_HASH=$(cat "$PAYLOAD_FILE" | ssh $SSH_OPTS "$USER@$HOST" "cat | { command -v shasum >/dev/null && shasum -a 256 || sha256sum; }" 2>/dev/null | cut -d' ' -f1); RC=$?
check "5.binary-roundtrip" "$LOCAL_HASH" "$REMOTE_HASH" $RC
rm -f "$PAYLOAD_FILE"

# 6. Stdin -> stdout (cat)
OUT=$(printf 'ping-pong-data' | ssh $SSH_OPTS "$USER@$HOST" "cat" 2>/dev/null); RC=$?
check "6.stdin-stdout-cat" "ping-pong-data" "$OUT" $RC

# 7. Multiple concurrent connections (5)
CONC_OK=0
for i in 1 2 3 4 5; do
  ( ssh $SSH_OPTS "$USER@$HOST" "echo conn$i" >/dev/null 2>&1 && echo ok >> /tmp/ssh-conc-$$.tmp ) &
done
wait
CONC_OK=$(cat /tmp/ssh-conc-$$.tmp 2>/dev/null | wc -l | tr -d ' ')
rm -f /tmp/ssh-conc-$$.tmp
if [ "$CONC_OK" = "5" ]; then echo "PASS: 7.concurrent-connections"; PASS=$((PASS+1)); else echo "FAIL: 7.concurrent-connections ($CONC_OK/5)"; FAIL=$((FAIL+1)); fi

# 8. Reconnect (two sequential connections)
R1=$(ssh $SSH_OPTS "$USER@$HOST" "echo first" 2>/dev/null); R1RC=$?
R2=$(ssh $SSH_OPTS "$USER@$HOST" "echo second" 2>/dev/null); R2RC=$?
if [ "$R1" = "first" ] && [ "$R1RC" -eq 0 ] && [ "$R2" = "second" ] && [ "$R2RC" -eq 0 ]; then
  echo "PASS: 8.reconnect"; PASS=$((PASS+1))
else echo "FAIL: 8.reconnect (r1=$R1/$R1RC r2=$R2/$R2RC)"; FAIL=$((FAIL+1)); fi

# 9. Strict KEX on/off: standard connection negotiates strict (both 8.9+); force non-strict via KexAlgorithms override
OUT=$(ssh $SSH_OPTS -o KexAlgorithms=ecdh-sha2-nistp256 "$USER@$HOST" "echo nonstrict" 2>&1 | grep -v "^Warning: Permanently added"); RC=${PIPESTATUS[0]}
check "9a.non-strict-kex" "nonstrict" "$OUT" $RC
KV=$(ssh -vvv $SSH_OPTS "$USER@$HOST" "true" 2>&1 | grep -E "kex: algorithm" | head -1)
echo "INFO: negotiated kex (default): $KV"

# 10. Session env + whoami
OUT=$(ssh $SSH_OPTS "$USER@$HOST" "whoami" 2>/dev/null); RC=$?
check "10.whoami" "$USER" "$OUT" $RC

echo "== RESULT: $PASS passed, $FAIL failed =="
[ $FAIL -eq 0 ]
