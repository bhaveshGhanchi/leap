#!/usr/bin/env bash
# LEAP vs TCP under Linux `tc netem`, inside a throwaway privileged container so
# the host's network settings are never touched. Needs Docker and target/leap.jar.
#
#   ./scripts/netem_bench.sh <smoke|cc|impair|matrix> [out_dir]
#
# lo gets MTU 1500 with segmentation offloads off. Otherwise TCP sends ~64 KiB
# super-segments on loopback and "1% loss" means something quite different for
# TCP than for a protocol sending 1400-byte datagrams.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PART="${1:?usage: netem_bench.sh <smoke|cc|impair|matrix> [out_dir]}"
OUT="$(mkdir -p "${2:-$ROOT/docs/perf}" && cd "${2:-$ROOT/docs/perf}" && pwd)"
TRIALS="${TRIALS:-3}"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir "$WORK/data"
cp "$ROOT/target/leap.jar" "$ROOT/scripts/bench.py" "$WORK/"
for mib in 1 10 50 100; do
  dd if=/dev/urandom of="$WORK/data/test_${mib}m.bin" bs=1048576 count="$mib" status=none
done

cat > "$WORK/run.sh" <<'INNER'
#!/usr/bin/env bash
set -euo pipefail
PART="$1"
ip link set lo mtu 1500
ethtool -K lo tso off gso off gro off >/dev/null
cd /w
{ echo "kernel=$(uname -r) cpus=$(nproc) tcp_cc=$(cat /proc/sys/net/ipv4/tcp_congestion_control)"
  echo "rmem_max=$(cat /proc/sys/net/core/rmem_max) lo_mtu=1500 offloads=off"
  java -version 2>&1 | head -1; } > "/out/netem_env.txt"

run() { # label protocol sizes losses extra-args...
  local label=$1 protocol=$2 sizes=$3 losses=$4; shift 4
  python3 bench.py --jar leap.jar --net netem --data data --protocol "$protocol" \
    --sizes "$sizes" --losses "$losses" --label "$label" --trials 1 --timeout 180 \
    --csv "/out/netem_$PART.csv" "$@"
}

for t in $(seq 1 "$TRIALS"); do
  case "$PART" in
    smoke) # quick check that both protocols run under netem
      run leap leap 1 0,0.1 --first-trial "$t"
      run tcp tcp 1 0,0.1 --first-trial "$t" ;;
    cc) # congestion control comparison, 40 ms round trip
      for cc in reno cubic bbr; do
        run "leap-$cc" leap 10 0,0.01,0.05,0.1 --first-trial "$t" --delay 20 --cc "$cc"
      done
      run tcp tcp 10 0,0.01,0.05,0.1 --first-trial "$t" --delay 20 ;;
    impair) # jitter and reordering on a 40 ms round trip
      for p in leap tcp; do
        run "$p" "$p" 10 0,0.05 --first-trial "$t" --delay 20 --jitter 5
        run "$p" "$p" 10 0,0.05 --first-trial "$t" --delay 20 --reorder 0.05
      done ;;
    matrix) # size x loss, no added delay
      run leap leap 1,10,50,100 0,0.01,0.05,0.1,0.2,0.3 --first-trial "$t"
      run leap-bbr leap 1,10,50,100 0,0.01,0.05,0.1,0.2,0.3 --first-trial "$t" --cc bbr
      run tcp tcp 1,10,50,100 0,0.01,0.05,0.1,0.2,0.3 --first-trial "$t" ;;
    *) echo "unknown part $PART" >&2; exit 2 ;;
  esac
done
INNER
chmod +x "$WORK/run.sh"

docker build -q -t leap-netem - < "$ROOT/scripts/netem.Dockerfile" >/dev/null
rm -f "$OUT/netem_$PART.csv"
docker run --rm --privileged -e TRIALS="$TRIALS" -v "$WORK:/w" -v "$OUT:/out" leap-netem /w/run.sh "$PART"
