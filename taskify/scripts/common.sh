# Shared by the scenario scripts. Each script stops with an error if it does not see the expected result.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

KILLED=()
SHOPPER="demo$(date +%s)"   # A new shopper each time, so old carts do not matter.
KEY="cart:$SHOPPER"

step() { printf '\n== %s\n' "$*"; }
pass() { printf '\nPASS  %s\n' "$*"; }
fail() { printf '\nFAIL  %s\n' "$*" >&2; exit 1; }

kill_nodes() { KILLED+=("$@"); ./dynamo node kill "$@"; }
start_node() { ./dynamo node start "$1"; }

# Whatever happens, leave a healthy and whole cluster behind.
restore() {
  local status=$?
  trap - EXIT
  for node in ${KILLED[@]+"${KILLED[@]}"}; do ./dynamo node start "$node" >/dev/null 2>&1 || true; done
  ./dynamo heal >/dev/null 2>&1 || true
  exit "$status"
}
trap restore EXIT

# wait_for <seconds> <description> <command...>
wait_for() {
  local end=$((SECONDS + $1)) what=$2 begin=$SECONDS
  shift 2
  until "$@" >/dev/null 2>&1; do
    ((SECONDS < end)) || fail "Not seen in time: $what"
    sleep 0.5
  done
  echo "After $((SECONDS - begin)) s: $what"
}

# The home nodes of a key, first one first.
home_nodes() { ./dynamo key "$1" | sed -n 's/^home nodes: //p' | tr -d ','; }

has_items() {
  local cart; cart=$(./dynamo cart show "$SHOPPER")
  for name in "$@"; do grep -q "$name" <<<"$cart" || return 1; done
}

# Hints waiting for one node, added up over all nodes that answer.
hints_for() {
  ./dynamo status | grep -o 'hints {[^}]*}' | grep -oE "\"$1\":[0-9]+" | cut -d: -f2 | awk '{n += $1} END {print n + 0}'
}
hints_waiting() { (($(hints_for "$1") > 0)); }
no_hints() { (($(hints_for "$1") == 0)); }

# Every live node sees this node as alive.
seen_alive() { local s; s=$(./dynamo status) && grep -q "$1=ALIVE" <<<"$s" && ! grep -qE "$1=(SUSPECT|UNREACHABLE|RECOVERING)" <<<"$s"; }
