#!/usr/bin/env bash
# Network faults between the bridge host and the broker host, for the network fault test (see
# docs/testing/network-fault-test.md). Run it as root on the host of the bridge, for example in the
# Rocky Linux 9 VM.
#
# Each link is a TCP port on the broker host. The helper gives each link its own netem queue in
# both directions. Outgoing packets go through the network card, incoming packets through an IFB
# device. A cut or a reject is an nftables rule in the chain of the link. Other traffic, for example
# SSH, does not change.
#
# Usage:
#   omb-netfault.sh setup                                 make the queues, the IFB device and the table
#   omb-netfault.sh apply <link|all> <fault> <seconds> [<name>=<value> ...]
#   omb-netfault.sh clear <link|all>                      remove the fault of the link
#   omb-netfault.sh check                                 exit code 1 when the kernel has no netem
#   omb-netfault.sh status                                show the active faults and the queues
#   omb-netfault.sh teardown                              remove all faults, queues and the table
#
# Faults and values:
#   delay   delay=250ms [jitter=50ms]    slower outgoing packets (the round trip gets this delay)
#   loss    loss=5%                      lost packets in each direction
#   rate    rate=512kbit                 narrow link in each direction (kbit or mbit)
#   flap    down=10s up=30s              the link goes down and up in turns
#   cut     (no values)                  drop all packets, as a broken cable does
#   reject  (no values)                  refuse all packets with a TCP reset, as a firewall does
# A fault can have more values. For example, "delay" with loss=2% gives delay and loss.
#
# Each fault ends after its length plus OMB_NETFAULT_GRACE seconds (default 60). Thus a stopped
# test does not leave the link broken. A new fault on a link replaces the old fault.
#
# Settings come from /etc/omb-netfault.conf (shell syntax) or from environment variables:
#   OMB_NETFAULT_HOST    address of the broker host (default 192.168.64.1, the Mac in UTM)
#   OMB_NETFAULT_LINKS   links as <name>:<port> (default "ibmmq:1414 rabbitmq:5672 servicebus:5673 samba:1445")
#   OMB_NETFAULT_IFACE   network card (default: the card of the route to the host)
#   OMB_NETFAULT_IFB     IFB device for incoming packets (default ombifb0)
# For the tests, OMB_NETFAULT_DRY_RUN=1 shows the commands and does not run them.
set -euo pipefail

SELF=$(readlink -f "$0")
CONF=${OMB_NETFAULT_CONF:-/etc/omb-netfault.conf}
if [ -r "$CONF" ]; then
  # Environment variables have priority over the file.
  saved=""
  for name in ${!OMB_NETFAULT_@}; do saved+="$(declare -p "$name")"$'\n'; done
  # shellcheck disable=SC1090
  . "$CONF"
  eval "$saved"
fi
HOST=${OMB_NETFAULT_HOST:-192.168.64.1}
LINKS=${OMB_NETFAULT_LINKS:-"ibmmq:1414 rabbitmq:5672 servicebus:5673 samba:1445"}
IFB=${OMB_NETFAULT_IFB:-ombifb0}
GRACE=${OMB_NETFAULT_GRACE:-60}
STATE=${OMB_NETFAULT_STATE:-/run/omb-netfault}
DRY=${OMB_NETFAULT_DRY_RUN:-0}
TABLE="inet omb_netfault"

usage() {
  echo "usage: omb-netfault.sh setup | check | apply <link|all> <fault> <seconds> [<name>=<value> ...] | clear <link|all> | status | teardown" >&2
  echo "links: $LINKS" >&2
  exit 2
}
die() { echo "omb-netfault: $*" >&2; exit 2; }

# Runs a command, or shows it in a dry run.
x() {
  if [ "$DRY" = 1 ]; then echo "+ $*"; else "$@"; fi
}
# Same as x, but an error does not stop the script (for example, a queue that does not exist).
x_try() {
  if [ "$DRY" = 1 ]; then echo "+ $*"; else "$@" 2>/dev/null || true; fi
}

iface() {
  if [ -n "${OMB_NETFAULT_IFACE:-}" ]; then
    echo "$OMB_NETFAULT_IFACE"
  elif [ "$DRY" = 1 ]; then
    echo eth0
  else
    ip -o route get "$HOST" | sed -n 's/.* dev \([^ ]*\).*/\1/p'
  fi
}

# The index (1 to 9) and the port of a link.
link_index() {
  local i=0 item
  for item in $LINKS; do
    i=$((i + 1))
    if [ "${item%%:*}" = "$1" ]; then echo "$i"; return; fi
  done
  die "unknown link '$1' (links: $LINKS)"
}
link_port() {
  local item
  for item in $LINKS; do
    if [ "${item%%:*}" = "$1" ]; then echo "${item##*:}"; return; fi
  done
  die "unknown link '$1' (links: $LINKS)"
}
link_names() {
  local item
  for item in $LINKS; do echo "${item%%:*}"; done
}

# Starts the helper itself in the background after a delay in seconds (0 starts it at the same
# time). The job has a name, thus unspawn can stop it. With systemd, the job is a transient unit.
# Thus it continues when the SSH session of the test ends. A unit does not get the environment of
# the caller, thus it gets each OMB_NETFAULT_* setting. Bash starts the script, because SELinux
# can stop systemd from running a script in a home directory.
spawn() {
  local name=$1 delay=$2
  shift 2
  local use_systemd=0
  if [ "${OMB_NETFAULT_SYSTEMD:-auto}" = 1 ]; then
    use_systemd=1
  elif [ "${OMB_NETFAULT_SYSTEMD:-auto}" = auto ] && [ -d /run/systemd/system ] && command -v systemd-run >/dev/null; then
    use_systemd=1
  fi
  local unit=(systemd-run --quiet --collect --unit="$name")
  if [ "$delay" -gt 0 ]; then
    unit+=(--on-active="${delay}s" --timer-property=AccuracySec=1s)
  fi
  unit+=(--setenv=OMB_NETFAULT_STATE="$STATE")
  local var
  for var in ${!OMB_NETFAULT_@}; do
    case $var in
      OMB_NETFAULT_STATE | OMB_NETFAULT_DRY_RUN | OMB_NETFAULT_SYSTEMD) ;;
      *) unit+=(--setenv="$var=${!var}") ;;
    esac
  done
  unit+=(/bin/bash "$@")
  if [ "$DRY" = 1 ]; then
    echo "+ spawn $name $delay $*"
    if [ "$use_systemd" = 1 ]; then echo "+ ${unit[*]}"; fi
    return
  fi
  unspawn_quiet "$name"
  if [ "$use_systemd" = 1 ]; then
    "${unit[@]}"
  else
    mkdir -p "$STATE"
    setsid bash -c 'sleep "$0"; exec "$@"' "$delay" /bin/bash "$@" </dev/null >/dev/null 2>&1 &
    echo $! > "${STATE:?}/${name:?}.pid"
  fi
}
unspawn_quiet() {
  local name=$1
  if [ -d /run/systemd/system ] && command -v systemctl >/dev/null; then
    systemctl stop --no-block "$name.timer" "$name.service" 2>/dev/null || true
  fi
  if [ -f "${STATE:?}/${name:?}.pid" ]; then
    kill -- -"$(cat "${STATE:?}/${name:?}.pid")" 2>/dev/null || true
    rm -f "${STATE:?}/${name:?}.pid"
  fi
}
unspawn() {
  if [ "$DRY" = 1 ]; then echo "+ unspawn $1"; return; fi
  unspawn_quiet "$1"
}

setup() {
  mkdir -p "$STATE"
  [ -f "$STATE/setup" ] && return 0
  local nic
  nic=$(iface)
  [ -n "$nic" ] || die "no network card for the route to $HOST (set OMB_NETFAULT_IFACE)"
  x_try modprobe ifb numifbs=0
  x_try modprobe sch_netem
  if [ "$DRY" = 1 ] || ! ip link show "$IFB" >/dev/null 2>&1; then
    x ip link add "$IFB" type ifb
  fi
  x ip link set "$IFB" up
  if ! netem_available; then
    echo "omb-netfault: WARNING: the kernel has no netem (sch_netem). The faults delay, loss and rate do not work." >&2
    echo "omb-netfault: On Rocky Linux 9: dnf install kernel-modules-extra, then reboot. Cut, reject and flap work." >&2
    touch "$STATE/no-netem"
  else
    tc_setup "$nic"
  fi
  nft_setup
  touch "$STATE/setup"
}

# Tests if the kernel can make a netem queue (the dry run says yes).
netem_available() {
  [ "$DRY" = 1 ] && return 0
  tc qdisc add dev "$IFB" root handle 9: netem 2>/dev/null || return 1
  tc qdisc del dev "$IFB" root 2>/dev/null || true
}

tc_setup() {
  local nic=$1 dev i name port
  for dev in "$nic" "$IFB"; do
    x tc qdisc replace dev "$dev" root handle 1: htb default 1
    x tc class add dev "$dev" parent 1: classid 1:1 htb rate 10gbit quantum 60000
    for name in $(link_names); do
      i=$(link_index "$name")
      x tc class add dev "$dev" parent 1: classid "1:1$i" htb rate 10gbit quantum 60000
      x tc qdisc add dev "$dev" parent "1:1$i" handle "1${i}0:" netem
    done
  done
  x_try tc qdisc del dev "$nic" ingress
  x tc qdisc add dev "$nic" handle ffff: ingress
  x tc filter add dev "$nic" parent ffff: protocol ip prio 1 u32 match ip src "$HOST/32" action mirred egress redirect dev "$IFB"
  for name in $(link_names); do
    i=$(link_index "$name")
    port=$(link_port "$name")
    x tc filter add dev "$nic" parent 1: protocol ip prio 1 u32 match ip dst "$HOST/32" match ip dport "$port" 0xffff flowid "1:1$i"
    x tc filter add dev "$IFB" parent 1: protocol ip prio 1 u32 match ip src "$HOST/32" match ip sport "$port" 0xffff flowid "1:1$i"
  done
}

nft_setup() {
  # The bridge in a Podman container sends its packets through the forward hook, not the output hook.
  local rules="" jumps="" table name hook
  for name in $(link_names); do
    rules+="  chain link_$name {"$'\n'"  }"$'\n'
    jumps+="    jump link_$name"$'\n'
  done
  table="table $TABLE {"$'\n'"$rules"
  for hook in input output forward; do
    table+="  chain $hook {"$'\n'"    type filter hook $hook priority -5; policy accept;"$'\n'"$jumps  }"$'\n'
  done
  table+="}"
  x_try nft delete table $TABLE
  if [ "$DRY" = 1 ]; then
    echo "+ nft -f - <<EOF"; echo "$table"; echo "EOF"
  else
    echo "$table" | nft -f -
  fi
}

# Checks the values of a fault and makes the netem arguments for the two directions.
OUT_ARGS="" IN_ARGS="" FLAP_DOWN="" FLAP_UP=""
parse_values() {
  local fault=$1 kv key value
  shift
  local delay="" jitter="" loss="" rate=""
  for kv in "$@"; do
    key=${kv%%=*} value=${kv#*=}
    case $key in
      delay|jitter)
        [[ $value =~ ^[0-9]+ms$ ]] || die "$key must be milliseconds, for example 250ms"
        printf -v "$key" '%s' "$value" ;;
      loss)
        [[ $value =~ ^([0-9]+(\.[0-9]+)?)%$ ]] && awk "BEGIN{exit !(${BASH_REMATCH[1]} <= 100)}" \
          || die "loss must be a percentage from 0% to 100%"
        loss=$value ;;
      rate)
        [[ $value =~ ^[0-9]+(kbit|mbit)$ ]] || die "rate must be kbit or mbit, for example 512kbit"
        rate=$value ;;
      down|up)
        { [[ $value =~ ^([0-9]+)s$ ]] && [ "${BASH_REMATCH[1]}" -gt 0 ]; } || die "$key must be seconds above 0, for example 10s"
        if [ "$key" = down ]; then FLAP_DOWN=${BASH_REMATCH[1]}; else FLAP_UP=${BASH_REMATCH[1]}; fi ;;
      *) die "unknown value '$kv'" ;;
    esac
  done
  case $fault in
    delay) [ -n "$delay" ] || die "delay needs delay=<n>ms" ;;
    loss) [ -n "$loss" ] || die "loss needs loss=<n>%" ;;
    rate) [ -n "$rate" ] || die "rate needs rate=<n>kbit or rate=<n>mbit" ;;
    flap) { [ -n "$FLAP_DOWN" ] && [ -n "$FLAP_UP" ]; } || die "flap needs down=<n>s and up=<n>s" ;;
    cut|reject) ;;
    *) die "unknown fault '$fault' (delay, loss, rate, flap, cut, reject)" ;;
  esac
  OUT_ARGS="" IN_ARGS=""
  if [ -n "$delay" ]; then OUT_ARGS+=" delay $delay${jitter:+ $jitter}"; fi
  if [ -n "$loss" ]; then OUT_ARGS+=" loss $loss"; IN_ARGS+=" loss $loss"; fi
  if [ -n "$rate" ]; then OUT_ARGS+=" rate $rate"; IN_ARGS+=" rate $rate"; fi
}

nft_block() {
  local name=$1 verdict=$2 port skip_rst=""
  port=$(link_port "$name")
  # The reset that a reject makes has the address of the broker host. The rule for the packets
  # from the broker host must not stop it.
  [ "$verdict" = drop ] || skip_rst="tcp flags & rst == 0"
  # shellcheck disable=SC2086
  x nft add rule $TABLE "link_$name" ip daddr "$HOST" tcp dport "$port" $verdict
  # shellcheck disable=SC2086
  x nft add rule $TABLE "link_$name" ip saddr "$HOST" tcp sport "$port" $skip_rst $verdict
}

reset_link() {
  local name=$1 i nic
  i=$(link_index "$name")
  nic=$(iface)
  unspawn "omb-netfault-flap-$name"
  x nft flush chain $TABLE "link_$name"
  if [ ! -f "$STATE/no-netem" ]; then
    x tc qdisc change dev "$nic" parent "1:1$i" handle "1${i}0:" netem
    x tc qdisc change dev "$IFB" parent "1:1$i" handle "1${i}0:" netem
  fi
  rm -f "${STATE:?}/fault-${name:?}"
}

apply_one() {
  local name=$1 fault=$2 seconds=$3 i nic
  shift 3
  i=$(link_index "$name")
  nic=$(iface)
  reset_link "$name"
  case $fault in
    cut) nft_block "$name" drop ;;
    reject) nft_block "$name" "reject with tcp reset" ;;
    flap) spawn "omb-netfault-flap-$name" 0 "$SELF" _flap "$name" "$FLAP_DOWN" "$FLAP_UP" ;;
  esac
  if [ -n "$OUT_ARGS$IN_ARGS" ]; then
    [ ! -f "$STATE/no-netem" ] || die "the kernel has no netem: the fault $fault does not work (see setup)"
    # shellcheck disable=SC2086
    x tc qdisc change dev "$nic" parent "1:1$i" handle "1${i}0:" netem $OUT_ARGS
    # shellcheck disable=SC2086
    x tc qdisc change dev "$IFB" parent "1:1$i" handle "1${i}0:" netem $IN_ARGS
  fi
  echo "$fault $seconds s${*:+ $*} (until $(date -d "+$seconds seconds" '+%H:%M:%S' 2>/dev/null || echo "?"))" > "$STATE/fault-$name"
  spawn "omb-netfault-clear-$name" "$((seconds + GRACE))" "$SELF" clear "$name"
}

targets() {
  if [ "$1" = all ]; then link_names; else link_index "$1" >/dev/null; echo "$1"; fi
}

cmd=${1:-}
[ -n "$cmd" ] || usage
shift
case $cmd in
  setup)
    setup ;;
  apply)
    [ $# -ge 3 ] || usage
    target=$1 fault=$2 seconds=$3
    shift 3
    { [[ $seconds =~ ^[0-9]+$ ]] && [ "$seconds" -gt 0 ]; } || die "the length must be whole seconds above 0, not '$seconds'"
    names=$(targets "$target")
    parse_values "$fault" "$@"
    setup
    for name in $names; do apply_one "$name" "$fault" "$seconds" "$@"; done ;;
  clear)
    [ $# -eq 1 ] || usage
    names=$(targets "$1")
    mkdir -p "$STATE"
    if [ -f "$STATE/setup" ] || [ "$DRY" = 1 ]; then
      for name in $names; do reset_link "$name"; done
    fi
    # The clear timer can be the caller of this command. Thus it stops as the last step.
    for name in $names; do unspawn "omb-netfault-clear-$name"; done ;;
  check)
    # Exit code 0 when all faults work, 1 when the kernel has no netem.
    setup
    if [ -f "$STATE/no-netem" ]; then echo "netem: missing (only cut, reject and flap work)"; exit 1; fi
    echo "netem: ok" ;;
  status)
    [ ! -f "$STATE/no-netem" ] || echo "netem: missing (only cut, reject and flap work)"
    echo "Active faults (broker host $HOST):"
    found=0
    for name in $(link_names); do
      if [ -f "$STATE/fault-$name" ]; then echo "  $name: $(cat "$STATE/fault-$name")"; found=1; fi
    done
    [ $found = 1 ] || echo "  none"
    if [ "$DRY" != 1 ] && [ -f "$STATE/setup" ]; then
      tc qdisc show dev "$(iface)" | grep netem || true
      tc qdisc show dev "$IFB" | grep netem || true
      nft list table $TABLE || true
    fi ;;
  teardown)
    nic=$(iface)
    for name in $(link_names); do
      unspawn "omb-netfault-flap-$name"
      unspawn "omb-netfault-clear-$name"
      rm -f "${STATE:?}/fault-${name:?}"
    done
    x_try tc qdisc del dev "$nic" root
    x_try tc qdisc del dev "$nic" ingress
    x_try ip link del "$IFB"
    x_try nft delete table $TABLE
    rm -f "${STATE:?}/setup" "${STATE:?}/no-netem" ;;
  _flap)
    # Internal: the loop of a flapping link. It runs until clear stops it.
    name=$1 down=$2 up=$3
    while true; do
      nft_block "$name" drop
      sleep "$down"
      x nft flush chain $TABLE "link_$name"
      sleep "$up"
    done ;;
  *)
    usage ;;
esac
