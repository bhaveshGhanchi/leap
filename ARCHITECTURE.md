# LEAP architecture

High-level map of the codebase for reviewers who want the shape before diving into classes.

## Overview

```
                    ┌─────────────┐                      ┌─────────────┐
                    │   Client    │      UDP datagrams   │   Server    │
                    │  (sender)   │ ◄──────────────────► │ (receiver)  │
                    └─────────────┘                      └─────────────┘
```

- **Sender:** one UDP socket per stream. `--streams n` splits a file into `n` contiguous regions sent in parallel.
- **Receiver:** one thread and one bound socket for every session. Streams of one transfer share the output file and write at their own offsets.

## Wire format (version 2)

Big-endian, **18-byte header** (`Config.HEADER_SIZE`): version, type, sequence number (chunk index within the stream), payload length, timestamp, CRC-32. The CRC covers the rest of the header and the payload.

| Type | Direction | Payload |
|---|---|---|
| SYN | sender → receiver | transfer id, file size, stream offset and length, chunk size, stream count and index |
| SYNACK | receiver → sender | receive window in packets (flow control) |
| DATA | sender → receiver | one chunk |
| ACK | receiver → sender | SACK bitmap; sequence = next expected chunk, timestamp = echo |
| FIN | sender → receiver | SHA-256 of the whole file |
| FINACK | receiver → sender | verified, mismatch, or waiting for other streams |

Version 2 is not wire compatible with version 1: update both ends together.

## Sender (`com.leap.client`)

- **`Client`** parses the CLI, hashes the file and runs one **`Sender`** per stream.
- **`Sender`** reads chunks from memory-mapped segments (`FileRegion`). Per-packet state is a ring of `MAX_WINDOW` entries, so memory does not grow with file size.
- **Loss detection:** SACK plus RACK (a packet is lost once a later-sent one has been delivered and a reordering allowance has passed), a tail loss probe, and a retransmission timeout with exponential backoff as the last resort.
- **Congestion control (`CongestionControl`):** `reno`, `cubic` or `bbr` (a simplified BBRv1 without PROBE_RTT), selected with `--cc`. Initial window 10 packets; loss and timeouts never shrink it below 4.
- **Pacing:** a token bucket spreads each window over the round trip.
- The socket is connected, so datagrams from any other address or port are never delivered.

## Receiver (`com.leap.server.Server`)

- A selector loop drains the socket, validates each **`Packet`** and dispatches by sender address.
- **`InOrderAssembler`** holds out-of-order chunks and writes them in order through **`FileAssembler`**.
- **Delayed ACKs:** every 2nd in-order packet or after 2 ms; at once for gaps, duplicates and gap fills.
- ACKs leave from the bound port, which NATs and firewalls expect.
- After the last stream's FIN, it hashes the file and reports the result in FINACK.

## Benchmark harness (`com.leap.benchmark`)

- **`Benchmark`:** orchestrates sweeps over loss rate, file size, trials, and protocol (LEAP vs TCP baseline).
- **`Proxy`:** userspace UDP forwarder that applies loss, delay, jitter and reordering in both directions (LEAP only).
- **`scripts/bench.py`** and **`scripts/netem_bench.sh`:** the measurements in [PERFORMANCE.md](docs/PERFORMANCE.md).
- **`TcpServer` / `TcpClient`:** TCP baseline for comparison where the harness supports it (see README for proxy vs kernel modes).

## Configuration

Defaults and tuning knobs live in **`com.leap.utils.Config`**; CLI flags on `send` / `receive` / `benchmark` override many of these at runtime.

## Further reading

- **Deep dive + measurements:** [README.md](README.md)  
- **Portfolio blurbs:** [docs/showcase.md](docs/showcase.md)  
- **Shipping jars:** [RELEASING.md](RELEASING.md)
