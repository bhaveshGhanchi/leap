# Showcase copy: LEAP

Use these snippets on GitHub, LinkedIn, and your CV so the story stays consistent.

## GitHub repository description (one line)

**Reliable transport over UDP in Java: sliding window, congestion control, benchmarks, end-to-end SHA-256 integrity.**

Suggested **topics** on the repo: `udp`, `java`, `networking`, `tcp`, `reliable-transport`, `congestion-control`, `benchmark`, `systems-programming`.

## LinkedIn: project entry

**Title:** LEAP: reliable file transfer over UDP (Java)

**Description (short):**

LEAP implements TCP-like reliability on top of UDP in Java: selective ACKs, RACK loss detection, pacing, flow control and selectable Reno / Cubic / BBR-style congestion control. End-to-end SHA-256 on every transfer. Benchmarks with documented method and limits. Two-host check (version 1): UDP file transfer macOS ↔ VMware Ubuntu on a private /24, both directions, 1 MiB hash verified on the receiver. Companion blog series on building and debugging the stack.

**Links:** [github.com/bhaveshGhanchi/leap](https://github.com/bhaveshGhanchi/leap) · [Building TCP From Scratch (dev.to)](https://dev.to/bhaveshghanchi/building-tcp-from-scratch-16-why-bother-when-tcp-exists-3aom)

## Resume / CV: bullet points

Pick one or two:

- Implemented reliable transport over UDP in Java (selective ACKs, RACK loss detection, pacing, flow control, Reno/Cubic/BBR-style congestion control) with per-packet CRC32 and end-to-end SHA-256 verification.
- Raised 10 MiB loopback throughput under 10% simulated packet loss from 0.09 to 6.47 MiB/s (single run each, userspace loss proxy) with selective retransmission, RACK and pacing.
- Transferred files over UDP between macOS and a VMware Linux guest (both directions); verified 1 MiB with SHA-256 on the receiver.
- Built CLI and benchmark harness to measure throughput and retransmits under controlled packet loss; documented limitations of kernel vs userspace loss simulation on different platforms.

## Elevator pitch (~15 seconds)

“I implemented a small reliable protocol over UDP (sliding windows, retransmits, congestion control), with a CLI, loss benchmarks, and end-to-end file hashes. I also sent files between a Mac and a Linux VM over real UDP, not only localhost. It’s in Java for clarity; the README and a blog series walk through the design and what broke along the way.”
