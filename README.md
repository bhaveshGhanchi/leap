# LEAP: Loss-aware End-to-end Acknowledged Protocol

Reliable file transfer over UDP — TCP-style reliability rebuilt from scratch in Java, with end-to-end SHA-256 verification.

[Java](https://openjdk.org/) · [Build](https://maven.apache.org/) · [Blog](https://dev.to/bhaveshghanchi/building-tcp-from-scratch-16-why-bother-when-tcp-exists-3aom)

![LEAP architecture](docs/assets/architecture.svg)

## What it does

- **What:** Reliable file transfer over **UDP** with TCP-like behavior (sliding window, selective ACKs, RACK loss detection, pacing, selectable congestion control, flow control) and **end-to-end SHA-256** verification.
- **Stack:** Java 11+, Maven; runnable as `./bin/leap` or `java -jar target/leap.jar` after `mvn package`.
- **Proof:** Measurements and their limits in [`docs/PERFORMANCE.md`](docs/PERFORMANCE.md); **two-host UDP** (macOS ↔ VMware Linux) below.
- **For reviewers:** [Architecture overview](ARCHITECTURE.md) · [Portfolio blurbs (LinkedIn/CV)](docs/showcase.md) · [Publishing a GitHub Release](RELEASING.md)

> **Companion blog series:** [Building TCP From Scratch (1/6) on dev.to](https://dev.to/bhaveshghanchi/building-tcp-from-scratch-16-why-bother-when-tcp-exists-3aom). A 6-part walkthrough of this code, with measurements and the bugs and dead ends included.

A TCP-style reliable transport protocol implemented from scratch on top of UDP, with a CLI, an end-to-end SHA-256 integrity check, and a benchmarking harness that measures its behavior under controlled packet loss alongside a TCP baseline.

> **LEAP** stands for **L**oss-aware **E**nd-to-end **A**cknowledged **P**rotocol, a single jump across a lossy network with retransmits, congestion control, and verified delivery.

LEAP is **TCP rebuilt in user space**: sequence numbers, selective ACKs, sliding window, fast retransmit, slow start, congestion avoidance, adaptive RTO, all running over Java `DatagramChannel`s. The point isn't to be faster than TCP; it's to:

1. Show what every box in the TCP state machine actually does, with real code.
2. Measure its behavior honestly under packet loss, with real numbers and a documented methodology (including what the test environment does and doesn't let us measure; see "Kernel mode on macOS" below).
3. Move real UDP datagrams between **two hosts** (macOS and a Linux VM), not only `localhost`, and verify the file with SHA-256 on the far side.

The repository ships with a CLI (`leap send` / `leap receive`), a benchmark orchestrator that sweeps loss × file-size × trial, three different loss-simulation modes, and a plotting script that turns the CSV output into a chart.

## How it works

### Packet format (version 2)

```
| version (1B) | type (1B) | seqNum (4B) | payloadLen (4B) | timestamp (4B) | crc32 (4B) | payload |
```

Six packet types: `SYN`, `SYNACK`, `DATA`, `ACK`, `FIN`, `FINACK`. The CRC32 covers the header and payload. The `FIN` carries the file's SHA-256, and `FINACK` reports whether the receiver's digest matched. Version 2 does not interoperate with version 1, so update both ends.

### Reliability mechanisms

- **Selective ACKs:** each ACK carries the next expected chunk plus a bitmap of later chunks already received.
- **RACK loss detection:** a packet is lost once a later-sent one has been delivered and a reordering allowance has passed. It also catches lost retransmissions.
- **Tail loss probe**, then a retransmission timeout (20 ms to 1 s, exponential backoff).
- **Flow control:** the receiver advertises how many packets its socket buffer can hold.
- **Delayed ACKs:** every 2nd packet or 2 ms; at once for gaps and duplicates.
- **Idle timeout:** the sender gives up after 30 s with nothing delivered.

### Congestion control

`--cc reno` (default), `cubic`, or `bbr` (a simplified BBRv1 without PROBE_RTT). The initial window is 10 packets, loss and timeouts never shrink it below 4, and sends are paced across the round trip.

### Integrity (CRC32 / SHA-256)

Per-packet CRC32 catches in-flight corruption. The receiver checks the whole file against the sender's SHA-256 and logs:

```
[OK]  received/received_1.dat - integrity verified (sha256=58acd477...)
```

If the digests disagree, it logs `[FAIL]` with both digests, the file is left on disk, and the sender exits with status 1.

## Benchmarks / results

### macOS loopback, 10 MiB (2026-12-31, one run per cell)

| Loss | Version 1 (MiB/s) | Version 2 (MiB/s) | Version 2 efficiency |
| --- | --- | --- | --- |
| 0% | 18.66 | 45.45 | 100.0% |
| 5% | 0.27 | 11.99 | 95.1% |
| 10% | 0.09 | 6.47 | 89.7% |

Measured with a userspace loss proxy, in Low Power Mode on a busy laptop. The size and loss matrix up to 100 MiB and 30% loss, delay and reordering results, a small TCP check and known weaknesses are in [`docs/PERFORMANCE.md`](docs/PERFORMANCE.md).

![Throughput before and after](docs/perf/mac_throughput.png)

The version 1 sweep of 2026-08-30 is kept in `docs/benchmark_results.csv`.

### Two-host test (macOS ↔ VMware Linux, 2026-09-03)

Localhost and the proxy-mode sweep measure the protocol. A second machine measures whether UDP actually leaves the box. On 2026-09-03 this was run between a macOS host and a VMware Ubuntu guest on a host-only / VMnet segment:

| Role | Address |
| --- | --- |
| macOS (this repo) | `172.16.7.1` |
| Ubuntu VM | `172.16.7.132` |
| Port | UDP `4040` |

| Transfer | Result |
| --- | --- |
| Mac → Linux, 16-byte text | delivered |
| Mac → Linux, 1 MiB | delivered; SHA-256 `ecaf0ccaaa989b1afbbd0fcef7a972ef85022feb65d90f0b2d351cd22a365f6e` |
| Mac → Linux, 10 MiB | delivered (~651 s, ~15.7 KB/s, ~70% efficiency) |
| Linux → Mac, 17-byte text | delivered (`hello from linux`) |

**These numbers are from version 1 and are not representative.** Throughput stayed around 16 KB/s with ~70% efficiency. At the time this was put down to the virtual NIC, but version 1's receiver dropped 30% of data packets by default (`Config.LOSS_PROBABILITY = 0.3`) unless `--loss` was passed, which this run did not do. Version 2 defaults to 0. The two-host test has not been repeated yet.

<details>
<summary>Two-host runbook and what this run showed</summary>

Use the IPs on **that** subnet. Addresses in `100.64.0.0/10` (CGNAT / often Tailscale) are a different interface; sending there from the VM produced 0% progress and no ACKs.

**Receiver first** (Ubuntu example; copy `target/leap.jar` or clone and `mvn package`):

```bash
sudo ufw allow 4040/udp   # if a firewall is on
java -jar leap.jar receive --port 4040 --output received/
```

**Then send** from macOS (no `--loss` on receive; that is fake app-layer drop):

```bash
./bin/leap send /tmp/leap-1m.bin --to 172.16.7.132:4040
```

Reverse: receive on the Mac (`--output /tmp/leap-in`), send from Linux to `172.16.7.1:4040`. Confirm with `sha256sum` on the receiver against the sender's printed SHA-256 line (or `shasum -a 256` of the original file).

This is **not** a TCP-vs-LEAP-under-loss table, and it is **not** a `tc netem` kernel sweep. Those still need `scripts/linux_kernel_sweep.sh` on Linux (the guest can run it later; it was not part of this check).

</details>

<details>
<summary>Component status</summary>

| Component | State |
| --- | --- |
| Reliable transport (SACK, RACK, pacing, flow control, congestion control) | done, tested up to 30% loss on localhost |
| End-to-end SHA-256 integrity | done, verified on every transfer |
| CLI (`leap send` / `leap receive` / `leap benchmark`) | done |
| TCP baseline (`TcpServer` / `TcpClient`) | done |
| Loss-simulation modes (`app`, `proxy`, `kernel`) | all three implemented; only `proxy` produces honest measurements on macOS (see "Kernel mode on macOS" below) |
| Benchmark orchestrator + CSV writer | done |
| Plotting scripts | `plot_benchmark.py` (harness CSV), `scripts/plot_results.py` (`bench.py` CSV) |
| Measured sweep | version 2 basic checks, 2026-12-31 (`docs/PERFORMANCE.md`); multi-trial sweep not done |
| `kernel`-mode (pfctl) measurements | macOS `lo0` still does not drop (see below). Linux `tc netem`: `scripts/netem_bench.sh` (Docker); only the 1 MiB smoke set has been run. |
| Tests | packet wire/CRC, SHA-256, file regions, reassembly, ACK source port, peer filtering, end to end under loss (`mvn test`) |
| Two-host transfer (macOS ↔ VMware Linux) | done, 2026-09-03; both directions; 1 MiB SHA-256 verified (see above) |

</details>

## Run it

```bash
# Build (Java 11+, Maven 3.6+)
mvn package

# Send a file
./bin/leap send <file> --to <host:port>

# Receive (in another terminal)
./bin/leap receive --port 4040 --output received/

# Or pass --help to either command for full flag list
./bin/leap send --help
./bin/leap receive --help
```

Example end-to-end transfer:

```bash
./bin/leap receive --port 4040 --output /tmp/in &
./bin/leap send bench_data/test_1m.bin --to localhost:4040
# → prints time, retransmissions, efficiency, SHA-256 and "Integrity : verified by receiver"
```

Useful flags: `--cc reno|cubic|bbr`, `--streams <n>`, `--window <n>`, `--chunk <bytes>`, `--pacing off`, `--log trace.csv`; on the receiver, `--ack-every <n>`.

### Public-internet readiness

LEAP can be run on a public Linux VM with UDP port `4040` allowed from the sender's IP. The receiver replies from the same bound port that receives data, and the sender's socket is connected to that endpoint, which suits NAT and firewall state tracking. It has **not** been validated over the public internet. It also has no authentication or encryption: use non-sensitive payloads, restrict the firewall source, and shut the receiver down after testing.

### Building and running from the IDE

```bash
mvn package -DskipTests        # → target/leap.jar
java -jar target/leap.jar send <file> --to localhost:4040
java -jar target/leap.jar receive --port 4040 --output received/
java -jar target/leap.jar benchmark --help
```

The `bin/leap` launcher is a thin wrapper that resolves the jar relative to its own location, so you can put `bin/` on `PATH` and call `leap` from anywhere.

<details>
<summary>Benchmarking commands and loss-simulation methodology</summary>

The benchmark sweeps `(loss_rate × file_size × trial)`, runs each cell with both protocols, and writes one CSV row per transfer.

```bash
# Generate test files (writes to bench_data/, gitignored)
./scripts/gen_bench_data.sh

# Run the default sweep (10 MiB, 5 loss rates, 3 trials, proxy mode)
./bin/leap benchmark --loss-mode proxy --sizes 10m --trials 3 \
    --loss-rates 0,0.01,0.05,0.1,0.2 --protocols leap,tcp

# Plot
python3 plot_benchmark.py
# → writes docs/benchmark.png

# Per-run CSV with delay, jitter and reordering; LEAP vs TCP under tc netem
python3 scripts/bench.py --sizes 1,10 --delay 20 --reorder 0.05 --csv results.csv
./scripts/netem_bench.sh matrix
```

Honest simulation of packet loss is harder than it looks, so the harness supports three independent modes and the README is upfront about what each mode actually models, and which one was actually used to produce the numbers above.

| Mode | How loss is applied | Valid for | Requires |
| --- | --- | --- | --- |
| `app` | Server drops bytes/datagrams at the application layer | LEAP only | nothing |
| `proxy` | Userspace UDP forwarder drops datagrams at rate `p` | LEAP only (see below) | nothing |
| `kernel` | OS-level packet drop (`pfctl`+`dummynet` on macOS, `tc netem` on Linux) | LEAP **and** TCP | `sudo` |

**Why** `proxy` **doesn't measure TCP under loss.** An app-layer proxy can't faithfully drop TCP bytes mid-stream; the kernel has already ACK'd them by the time userspace sees them, so dropping leaves the connection wedged. The proxy mode is therefore LEAP-only by design; running TCP through it just measures TCP at 0% loss with one extra hop.

</details>

<details>
<summary>Kernel mode on macOS (what we tried and why it didn't ship)</summary>

The orchestrator and helper scripts for kernel-mode loss are committed and runnable:

```
scripts/loss_up.sh        # pfctl + dummynet pipe on lo0 with plr=p
scripts/loss_down.sh      # tear it all down (also runs on EXIT trap)
scripts/kernel_sweep.sh   # full sudo-wrapped sweep, writes docs/benchmark_kernel.csv
```

A full sweep was attempted on macOS 14 (10 MiB × {0, 1%, 5%, 10%} × 3 trials × LEAP+TCP). Every run reported the dummynet pipe configured correctly (`dnctl pipe show` → `plr 0.050000` etc.) and pf enabled, but the resulting LEAP numbers showed **0 retransmits and 100% efficiency at every loss rate** (full-speed transfers, no drops actually occurring). `sudo pfctl -si` reported `Counters: match 0` while traffic was flowing.

This is a known macOS-Sonoma/Sequoia behavior: the kernel's loopback fast-path bypasses the pf hook on `lo0`, so dummynet rules attached there load successfully but match nothing. The failure-mode CSV is preserved at `docs/benchmark_kernel_macos14_no_drops.csv` as evidence: every LEAP row in that file has `retransmits=0,efficiency_pct=100.00`, identical to the 0% row, confirming no real drops occurred.

**To produce real TCP-vs-LEAP-under-loss numbers, run on Linux**, where `tc netem` shapes loopback reliably. Driver script (root, or Docker with `--cap-add=NET_ADMIN`):

```bash
./scripts/linux_kernel_sweep.sh
# or: ./scripts/linux_kernel_sweep.sh "0,0.05,0.1" 2 10m
```

Manual equivalent:

```bash
sudo tc qdisc add dev lo root netem loss 5%
printf '\n' | ./bin/leap benchmark --loss-mode kernel --sizes 10m --trials 3 \
    --loss-rates 0.05 --protocols leap,tcp --csv docs/benchmark_kernel.csv
sudo tc qdisc del dev lo root
```

`scripts/netem_bench.sh` runs the same comparison in a throwaway Docker container, with loopback MTU 1500 and segmentation offloads off.

</details>

## Design decisions / tradeoffs

- **Honest measurement over headline numbers:** `proxy` mode is LEAP-only by design (see methodology above), and there is no TCP-vs-LEAP head-to-head table until kernel-level drops can be measured honestly on Linux.
- **Bounded wait:** the sender aborts after 30 s with nothing delivered, so a broken path can't hang forever.
- **Congestion floor:** the window never drops below 4 packets, even after a timeout. That recovers faster than TCP's collapse to 1, and is less polite on a congested link.
- **Transport, not routing:** LEAP is **transport layer (L4)** over UDP: sequence numbers, ACKs, retransmission, windows, congestion control. Packets in the two-host test left one OS, crossed a VMware virtual Ethernet segment (`172.16.7.0/24`), and were reassembled on another OS. Reachability used ICMP and a real UDP listener on port 4040; the wrong interface (`100.64.0.0/10`) produced no ACKs until the VMnet addresses were used.

It is **not** a Network Production Engineer portfolio by itself:

- No BGP, OSPF, IS-IS, MPLS, GRE, or IPsec. Those are routing/WAN tools. This repo does not implement them and will not list them.
- No switching/VLAN/underlay design. The VM already had L2/L3 from VMware; LEAP sat on top.
- No Cisco / Juniper / Arista configs, no CCNA, no on-call or backbone ops.

The honest claim is: user-space reliable transport, measured under loss, and demonstrated between two machines. The localhost `proxy` sweep is still the controlled loss experiment; two-host is the “datagrams actually moved” experiment.

<details>
<summary>Configuration knobs</summary>

`src/main/java/com/leap/utils/Config.java`:

```java
PORT              = 4040    // default UDP port
CHUNK_SIZE        = 1400    // payload bytes per packet
WINDOW_SIZE       = 1024    // max packets in flight, all streams together
INITIAL_CWND      = 10      // initial congestion window
MIN_CWND          = 4       // floor after loss or timeout
CONGESTION_CONTROL= "reno"  // reno | cubic | bbr
MIN_RTO_MS        = 20      // INITIAL_RTO_MS = 200, MAX_RTO_MS = 1000
ACK_EVERY         = 2       // delayed ACK, or after ACK_DELAY_MS = 2
IDLE_TIMEOUT_MS   = 30000   // abort after this long without progress
SOCKET_BUFFER     = 4 MiB   // requested; the OS may grant less
```

CLI flags override the defaults at runtime.

</details>

## Limitations / future work

- **Loss plus a long round trip is slow.** At 40 ms and 5% loss, a 10 MiB transfer ran at 0.17 MiB/s with `reno`.
- **Reordering** is still partly mistaken for loss.
- **One file per transfer**, no resume.
- **No encryption, no auth, no NAT traversal.** Tested on localhost and a macOS ↔ VMware Linux host-only LAN, not over the public internet. The Linux side was a VM on the same Mac, not two physical NICs in a datacenter.
- **Transport, not routing.** LEAP does not speak BGP, OSPF, IS-IS, or MPLS and is not a substitute for network operations experience.
- **No conclusive TCP comparison yet.** Only a 1 MiB smoke set has been run under `tc netem`.

### Roadmap

- [x] Reliable transfer with retransmission, sliding window, congestion control
- [x] Adaptive RTO (RFC 6298 style)
- [x] End-to-end SHA-256 integrity
- [x] CLI (`send` / `receive` / `benchmark`)
- [x] Selective ACK, RACK and tail loss probe
- [x] Pacing and flow control
- [x] Reno / Cubic / BBR-style congestion control behind `--cc`
- [x] Delayed ACKs and parallel streams
- [x] Two-host transfer, macOS ↔ VMware Ubuntu (version 1, 2026-09-03)
- [ ] Repeat the two-host test with version 2
- [ ] Full multi-trial `tc netem` sweep against TCP
- [ ] Resume support
- [ ] Encryption (libsodium / Noise) for non-loopback use

## Repo layout

```
src/main/java/com/leap/
  packet/        Packet wire format and (de)serialization
  file/          FileRegion (sender), InOrderAssembler and FileAssembler (receiver)
  client/        Client (CLI), Sender (transport), CongestionControl
  server/        Server.java (multi-session receiver)
  benchmark/     TcpServer / TcpClient / Proxy / Benchmark harness
  utils/         Config constants and ChecksumUtils (SHA-256, CRC32)

ARCHITECTURE.md         High-level map of modules and data flow
RELEASING.md            Checklist + template notes for GitHub Releases
docs/showcase.md        One-liners for GitHub / LinkedIn / resume
docs/PERFORMANCE.md     Measurements, method and known weaknesses

bin/leap                Shell launcher for the shaded jar
scripts/
  gen_bench_data.sh     Generate 1 / 10 / 100 MiB test files
  loss_up.sh            macOS pfctl/dummynet packet-loss installer
  loss_down.sh          Tear down kernel-level loss
  kernel_sweep.sh       Drive a full kernel-mode sweep (sudo wrapper, macOS pf)
  linux_kernel_sweep.sh Linux `tc netem` sweep (root / Docker NET_ADMIN)
  bench.py              One CSV row per transfer, SHA-256 checked
  netem_bench.sh        LEAP vs TCP under tc netem in Docker
  plot_results.py       Charts from bench.py CSVs
plot_benchmark.py       Render docs/benchmark.png from the CSV
plot_leap.py            Per-transfer cwnd / ssthresh charts (`--csv`, `--out-dir`)
```
