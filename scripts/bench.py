#!/usr/bin/env python3
"""Benchmark driver for LEAP (and the TCP baseline). One CSV row per transfer.

  --net proxy   loss/delay/jitter/reorder via com.leap.benchmark.Proxy (any OS)
  --net netem   same via Linux `tc netem` on lo (root; needed for TCP under loss)

Every transfer is checked by comparing the SHA-256 of the received file with the
source. Timeouts and failures are written to the CSV, never dropped.
"""
import argparse, csv, glob, hashlib, os, platform, re, shutil, subprocess, sys, tempfile, time
from typing import Any, Callable, Dict

FIELDS = ["label", "protocol", "net", "size_mib", "loss", "delay_ms", "jitter_ms",
          "reorder", "cc", "streams", "extra", "trial", "status", "time_ms",
          "mib_per_s", "data_chunks", "data_tx", "retransmits", "efficiency_pct",
          "sha256_ok"]

SERVER_PORT, PROXY_PORT = 47100, 47101


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def netem(loss, delay, jitter, reorder):
    subprocess.run(["tc", "qdisc", "del", "dev", "lo", "root"], stderr=subprocess.DEVNULL)
    if not (loss or delay or jitter or reorder):
        return
    cmd = ["tc", "qdisc", "add", "dev", "lo", "root", "netem", "limit", "100000"]
    if delay or jitter or reorder:
        # netem can only reorder a delayed queue
        cmd += ["delay", f"{delay or 2}ms"] + ([f"{jitter}ms"] if jitter else [])
    if loss:
        cmd += ["loss", f"{loss * 100}%"]
    if reorder:
        cmd += ["reorder", f"{reorder * 100}%"]
    subprocess.run(cmd, check=True)


def grab(text: str, pattern: str, cast: Callable[[str], Any] = int, default: Any = "") -> Any:
    m = re.search(pattern, text)
    return cast(m.group(1)) if m else default


def run_once(a, src, src_hash, loss, trial):
    work = tempfile.mkdtemp(prefix="leapbench_")
    procs = []
    row: Dict[str, Any] = dict(label=a.label, protocol=a.protocol, net=a.net,
               size_mib=os.path.getsize(src) // (1 << 20), loss=loss, delay_ms=a.delay,
               jitter_ms=a.jitter, reorder=a.reorder, cc=a.cc, streams=a.streams,
               extra=(a.client_args + " " + a.server_args).strip(), trial=trial,
               status="ok", sha256_ok=0)
    java = ["java", "-cp", os.path.abspath(a.jar)]
    srv_log = open(os.path.join(work, "server.log"), "w+")
    out = os.path.join(work, "out")
    os.makedirs(out)
    try:
        port = SERVER_PORT
        if a.net == "netem":
            netem(loss, a.delay, a.jitter, a.reorder)
        elif a.protocol == "leap" and (loss or a.delay or a.jitter or a.reorder):
            procs.append(subprocess.Popen(
                ["java", "-cp", os.path.abspath(a.proxy_jar), "com.leap.benchmark.Proxy",
                 "--listen", str(PROXY_PORT), "--target-port", str(SERVER_PORT),
                 "--loss", str(loss), "--delay", str(a.delay), "--jitter", str(a.jitter),
                 "--reorder", str(a.reorder), "--seed", str(trial)]))
            port = PROXY_PORT
        if a.protocol == "leap":
            server = java + ["com.leap.server.Server", "--port", str(SERVER_PORT),
                             "--output", out, "--loss", "0"] + a.server_args.split()
            client = java + ["com.leap.client.Client", "--file", src, "--host", "127.0.0.1",
                             "--port", str(port)] + a.client_args.split()
            if a.cc:
                client += ["--cc", a.cc]
            if a.streams > 1:
                client += ["--streams", str(a.streams)]
        else:
            server = java + ["com.leap.benchmark.TcpServer", "--port", str(SERVER_PORT),
                             "--output", os.path.join(out, "tcp.bin"), "--quiet"]
            client = java + ["com.leap.benchmark.TcpClient", "--file", src,
                             "--host", "127.0.0.1", "--port", str(port), "--quiet"]
        s = subprocess.Popen(server, stdout=srv_log, stderr=subprocess.STDOUT, cwd=work)
        procs.append(s)
        time.sleep(0.5)
        c = subprocess.Popen(client, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             cwd=work, text=True, errors="replace")
        procs.append(c)
        try:
            text, _ = c.communicate(timeout=a.timeout)
        except subprocess.TimeoutExpired:
            row["status"] = "timeout"
            return row

        done = (r"integrity verified|checksum mismatch" if a.protocol == "leap"
                else r"\[TCP_SERVER_RESULT\].*")
        deadline = time.time() + 15
        log = ""
        while time.time() < deadline:
            srv_log.seek(0)
            log = srv_log.read()
            if re.search(done, log) or re.search(r"\[ABORT\]", text):
                break
            time.sleep(0.05)

        files = glob.glob(os.path.join(out, "*"))
        row["sha256_ok"] = int(any(sha256(f) == src_hash for f in files))
        if a.protocol == "leap":
            row["time_ms"] = grab(text, r"Transfer time\s*:\s*(\d+) ms")
            row["data_chunks"] = grab(text, r"Packets sent\s*:\s*(\d+)")
            row["data_tx"] = grab(text, r"Total packets\s*:\s*(\d+)")
            row["efficiency_pct"] = grab(text, r"Efficiency\s*:\s*([0-9.]+)%", float)
            if row["data_tx"] != "":
                row["retransmits"] = row["data_tx"] - row["data_chunks"]
        else:
            row["time_ms"] = grab(log, r"elapsed_ms=(\d+)")
        if re.search(r"\[ABORT\]", text) or not row["sha256_ok"] or row["time_ms"] == "":
            row["status"] = "failed"
            sys.stderr.write(text[-800:] + "\n")
        elif row["time_ms"] != "":
            row["mib_per_s"] = round(row["size_mib"] * 1000 / max(row["time_ms"], 1), 2)
        return row
    finally:
        for p in reversed(procs):
            if p.poll() is None:
                p.kill()
                p.wait()
        srv_log.close()
        shutil.rmtree(work, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--jar", default="target/leap.jar")
    ap.add_argument("--proxy-jar", default="target/leap.jar")
    ap.add_argument("--net", choices=["proxy", "netem"], default="proxy")
    ap.add_argument("--protocol", choices=["leap", "tcp"], default="leap")
    ap.add_argument("--data", default="bench_data")
    ap.add_argument("--sizes", default="10", help="MiB, comma separated (test_<n>m.bin)")
    ap.add_argument("--losses", default="0,0.01,0.05,0.1,0.2,0.3")
    ap.add_argument("--delay", type=float, default=0)
    ap.add_argument("--jitter", type=float, default=0)
    ap.add_argument("--reorder", type=float, default=0)
    ap.add_argument("--cc", default="")
    ap.add_argument("--streams", type=int, default=1)
    ap.add_argument("--client-args", default="")
    ap.add_argument("--server-args", default="")
    ap.add_argument("--trials", type=int, default=3)
    ap.add_argument("--first-trial", type=int, default=1, help="for interleaved runs; also the proxy seed")
    ap.add_argument("--timeout", type=int, default=120)
    ap.add_argument("--label", default="leap")
    ap.add_argument("--csv", required=True)
    a = ap.parse_args()
    if a.net == "netem" and platform.system() != "Linux":
        sys.exit("netem needs Linux")
    if a.net == "proxy" and a.protocol == "tcp":
        if any(float(x) for x in a.losses.split(",")) or a.delay or a.jitter or a.reorder:
            sys.exit("TCP cannot be impaired by the userspace proxy; use --net netem")

    new = not os.path.exists(a.csv)
    with open(a.csv, "a", newline="") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS)
        if new:
            w.writeheader()
        for size in a.sizes.split(","):
            src = os.path.abspath(os.path.join(a.data, f"test_{size}m.bin"))
            digest = sha256(src)
            for loss in (float(x) for x in a.losses.split(",")):
                for trial in range(a.first_trial, a.first_trial + a.trials):
                    row = run_once(a, src, digest, loss, trial)
                    w.writerow(row)
                    f.flush()
                    print(f"{a.label:12} {size:>3}MiB loss={loss:<4} t{trial} {row['status']:7} "
                          f"{row.get('mib_per_s', '')} MiB/s eff={row.get('efficiency_pct', '')} "
                          f"sha={row['sha256_ok']}", flush=True)
    if a.net == "netem":
        netem(0, 0, 0, 0)


if __name__ == "__main__":
    main()
