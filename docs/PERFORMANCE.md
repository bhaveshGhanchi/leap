# LEAP v2 performance

Measured 2026-12-31 on the code in this commit. These are **basic checks**, not a
full benchmark: most cells are a single run. Treat differences of less than
about 2x as noise.

## Environment

- MacBook (Apple M4, 10 cores, 16 GB), OpenJDK 21, loopback.
- **Low Power Mode on, on battery, other applications running.** Absolute MiB/s
  is below what the machine can do, and background load moved results by more
  than 5x during one session.
- macOS loss, delay and reordering come from `com.leap.benchmark.Proxy`, applied
  in both directions (data and ACKs).
- Times run from the first handshake packet to the last data ACK (version 1:
  first data packet to the FIN ACK). JVM start-up and the receiver's final hash
  check are excluded.
- Every run below produced a received file with the same SHA-256 as the source.
- MiB/s is 1,048,576 bytes per second. The CLI prints the same unit as "MB/s".
- Efficiency is unique chunks divided by data packets sent. With loss `p` it
  cannot exceed about `1 - p`.

## Before and after

10 MiB file, one run each, alternating in the same session.
Raw data: [`perf/before_after.csv`](perf/before_after.csv).

| Loss | Before (MiB/s) | After (MiB/s) | Before efficiency | After efficiency |
|---|---|---|---|---|
| 0% | 18.66 | 45.45 | 100.0% | 100.0% |
| 5% | 0.27 | 11.99 | 94.3% | 95.1% |
| 10% | 0.09 | 6.47 | 88.6% | 89.7% |

"Before" is version 1 with `--window 20`. The gain is in **speed**: efficiency
was already close to the ceiling.

![Throughput before and after](perf/mac_throughput.png)

## Size and loss matrix

One run per cell, default settings (`reno`, 1400-byte chunks, one stream).
Raw data: [`perf/basic.csv`](perf/basic.csv).

| Size | Loss | Time (ms) | MiB/s | Retransmissions | Efficiency |
|---|---|---|---|---|---|
| 1 MiB | 0% | 73 | 13.70 | 0 | 100.0% |
| 1 MiB | 1% | 95 | 10.53 | 10 | 98.7% |
| 1 MiB | 5% | 133 | 7.52 | 35 | 95.5% |
| 1 MiB | 10% | 216 | 4.63 | 86 | 89.7% |
| 1 MiB | 20% | 387 | 2.58 | 202 | 78.8% |
| 1 MiB | 30% | 1090 | 0.92 | 398 | 65.3% |
| 10 MiB | 0% | 206 | 48.54 | 0 | 100.0% |
| 10 MiB | 1% | 408 | 24.51 | 63 | 99.2% |
| 10 MiB | 5% | 887 | 11.27 | 409 | 94.8% |
| 10 MiB | 10% | 1514 | 6.61 | 846 | 89.9% |
| 10 MiB | 20% | 4301 | 2.33 | 2077 | 78.3% |
| 10 MiB | 30% | 12018 | 0.83 | 3819 | 66.2% |
| 50 MiB | 0% | 767 | 65.19 | 0 | 100.0% |
| 50 MiB | 10% | 7553 | 6.62 | 4287 | 89.7% |
| 100 MiB | 0% | 1449 | 69.01 | 0 | 100.0% |
| 100 MiB | 10% | 15276 | 6.55 | 8601 | 89.7% |

**Not run:** 50 and 100 MiB at 1, 5, 20 and 30% loss.

## Delay, jitter, reordering

10 MiB, 20 ms one-way delay (about 40 ms round trip), one run each.

| Impairment | MiB/s | Efficiency |
|---|---|---|
| ±5 ms jitter and 5% loss | 0.17 | 94.4% |
| 5% reordering, no loss | 0.26 | 96.3% |

Both are slow, see below.

## Against TCP, under Linux `tc netem`

1 MiB, 3 runs, in a container with loopback MTU 1500 and segmentation offloads
off. Raw data: [`perf/netem_smoke.csv`](perf/netem_smoke.csv), environment:
[`perf/netem_env.txt`](perf/netem_env.txt).

| Loss | LEAP MiB/s (3 runs) | TCP cubic MiB/s (3 runs) |
|---|---|---|
| 0% | 18.87, 18.87, 20.83 | 24.39, 22.22, 21.74 |
| 10% | 6.02, 2.65, 2.66 | 14.08, 4.26, 1.53 |

This is a check that the comparison runs, **not** a conclusion. A 1 MiB
transfer lasts well under a second and the spread is as large as the difference.
TCP's median is higher in both rows.

## Known weaknesses

- **Long round trips plus loss.** `reno` halves its window on every loss, random
  or not. `--cc cubic` and `--cc bbr` exist but have not been compared under
  delay, so the default is unchanged from the Reno family.
- **Reordering** is still partly mistaken for loss: about 4% of packets were
  resent with no loss at all.
- A receiver hashes the finished file on its only thread, so other transfers
  pause while it does.
- A stock Linux receiver grants a small socket buffer, which limits the window
  to about 175 packets. Raise `net.core.rmem_max` for long, fast paths.
- Java has no `sendmmsg`, so there is one system call per datagram.

## Reproduce

```bash
./scripts/gen_bench_data.sh
dd if=/dev/urandom of=bench_data/test_50m.bin bs=1048576 count=50
mvn package

# any OS: LEAP through the userspace proxy
python3 scripts/bench.py --sizes 1,10,50,100 --csv results.csv

# Docker: LEAP against TCP under tc netem (cc | impair | matrix take a long time)
./scripts/netem_bench.sh matrix
python3 scripts/plot_results.py --netem docs/perf/netem_matrix.csv
```
