#!/usr/bin/env python3
"""Charts for the CSVs written by bench.py.

  plot_results.py --stages stages.csv --mac mac.csv --netem netem_matrix.csv \
                  --cc netem_cc.csv --out docs/perf

Points are medians of the trials that completed with a matching SHA-256. A cell
where some trials did not complete is annotated "k/n"; a cell with none has no
point, only a "0/n" mark on the axis.
"""
import argparse, csv, os, statistics
from collections import defaultdict

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

BLUE, ORANGE, AQUA, VIOLET = "#257de0", "#f47230", "#00b894", "#6a4ce2"
INK, MUTED = "#191919", "#666666"

plt.rcParams.update({
    "font.size": 10, "text.color": INK, "axes.labelcolor": MUTED, "xtick.color": MUTED,
    "ytick.color": MUTED, "axes.edgecolor": "#cccccc", "axes.spines.top": False,
    "axes.spines.right": False, "axes.grid": True, "grid.color": "#ececec",
    "axes.axisbelow": True, "legend.frameon": False,
})


def load(path):
    with open(path) as f:
        return list(csv.DictReader(f))


def cells(rows, key="mib_per_s"):
    """(size, loss) -> (median or None, completed, attempted)"""
    groups = defaultdict(list)
    for r in rows:
        groups[(int(r["size_mib"]), float(r["loss"]))].append(r)
    result = {}
    for cell, trials in groups.items():
        good = [float(t[key]) for t in trials if t["status"] == "ok" and t[key] != ""]
        result[cell] = (statistics.median(good) if good else None, len(good), len(trials))
    return result


def panel(ax, series, size, losses, log):
    x = range(len(losses))
    for index, (name, color, data) in enumerate(series):
        points = [(i, data[(size, l)][0]) for i, l in enumerate(losses)
                  if (size, l) in data and data[(size, l)][0] is not None]
        if points:
            ax.plot(*zip(*points), color=color, lw=2, marker="o", ms=6, label=name,
                    markeredgecolor="white")
        for i, l in enumerate(losses):
            value, done, tried = data.get((size, l), (None, 0, 0))
            if tried and done < tried:
                ax.annotate(f"{done}/{tried}", (i, value) if value is not None else (i, 0),
                            xycoords="data" if value is not None else ("data", "axes fraction"),
                            textcoords="offset points", xytext=(0, 7 + 9 * index),
                            ha="center", fontsize=8, color=MUTED)
    ax.set_xticks(list(x), [f"{l * 100:g}%" for l in losses])
    ax.set_title(f"{size} MiB file", fontsize=10)
    if log:
        ax.set_yscale("log")


def grid(series, title, ylabel, path, log=True):
    keys = [k for _, _, data in series for k in data]
    sizes = sorted({s for s, _ in keys})
    losses = sorted({l for _, l in keys})
    columns = min(2, len(sizes))
    rows = (len(sizes) + columns - 1) // columns
    fig, axes = plt.subplots(rows, columns, figsize=(5 * columns, 3.2 * rows + 0.8),
                             squeeze=False, sharey=True)
    for i, ax in enumerate(axes.flat):
        if i >= len(sizes):
            ax.axis("off")
            continue
        panel(ax, series, sizes[i], losses, log)
        if i % columns == 0:
            ax.set_ylabel(ylabel)
        if i // columns == rows - 1:
            ax.set_xlabel("packet loss")
    handles, labels = max((a.get_legend_handles_labels() for a in axes.flat),
                          key=lambda h: len(h[0]))
    fig.suptitle(title, x=0.01, ha="left", fontsize=12)
    height = fig.get_figheight()
    fig.legend(handles, labels, loc="upper left", ncols=len(labels),
               bbox_to_anchor=(0, 1 - 0.3 / height))
    fig.tight_layout(rect=(0, 0, 1, 1 - 0.55 / height))
    fig.savefig(path, dpi=160)
    plt.close(fig)
    print("wrote", path)


def stage_chart(rows, path):
    names = ["baseline"] + [f"stage{i}" for i in range(1, 7)]
    labels = ["before", "SACK", "+pacing\n+IW10", "+1400 B\n+buffers", "+RACK\n+TLP",
              "+CC option\n(reno)", "+delayed\nACK"]
    present = [(n, l) for n, l in zip(names, labels) if any(r["label"] == n for r in rows)]
    losses = sorted({float(r["loss"]) for r in rows})
    fig, axes = plt.subplots(len(losses), 1, figsize=(9, 2.3 * len(losses) + 0.6), squeeze=False)
    for ax, loss in zip(axes.flat, losses):
        for i, (name, _) in enumerate(present):
            data = cells([r for r in rows if r["label"] == name])
            value, _, tried = data.get((10, loss), (None, 0, 0))
            if value is not None:
                ax.bar(i, value, width=0.55, color=BLUE)
                ax.annotate(f"{value:.3g}", (i, value), textcoords="offset points",
                            xytext=(0, 3), ha="center", fontsize=8)
            else:
                ax.annotate("not run" if not tried else f"0/{tried} finished", (i, 0),
                            textcoords="offset points", xytext=(0, 3), ha="center",
                            fontsize=8, color=MUTED)
        ax.set_xticks(range(len(present)), [l for _, l in present], fontsize=8)
        ax.set_title(f"{loss * 100:g}% loss", fontsize=10, loc="left")
        ax.set_ylabel("MiB/s")
        ax.margins(y=0.18)
        ax.grid(axis="x", visible=False)
    fig.suptitle("10 MiB transfer, macOS loopback, by stage (median)", x=0.01, ha="left")
    fig.tight_layout()
    fig.savefig(path, dpi=160)
    plt.close(fig)
    print("wrote", path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--stages")
    ap.add_argument("--mac")
    ap.add_argument("--netem")
    ap.add_argument("--cc")
    ap.add_argument("--out", default="docs/perf")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    if a.stages:
        stage_chart(load(a.stages), os.path.join(a.out, "stages.png"))
    if a.mac:
        rows = load(a.mac)
        series = [(name, color, cells([r for r in rows if r["label"] == label]))
                  for name, color, label in (("before", AQUA, "mac-before"),
                                             ("after", BLUE, "mac-after"))
                  if any(r["label"] == label for r in rows)]
        grid(series, "macOS loopback, userspace proxy loss: throughput", "MiB/s (log)",
             os.path.join(a.out, "mac_throughput.png"))
    if a.netem:
        rows = load(a.netem)
        every = (("LEAP (default)", BLUE, "leap"), ("LEAP --cc bbr", VIOLET, "leap-bbr"),
                 ("TCP (Linux cubic)", ORANGE, "tcp"))
        for key, ylabel, name, log in (("mib_per_s", "MiB/s (log)", "throughput", True),
                                       ("efficiency_pct", "efficiency %", "efficiency", False)):
            series = [(title, color, cells([r for r in rows if r["label"] == label], key))
                      for title, color, label in every
                      if key == "mib_per_s" or label != "tcp"]  # TCP reports no efficiency
            grid(series, f"Linux tc netem, MTU 1500: {name}", ylabel,
                 os.path.join(a.out, f"netem_{name}.png"), log)
    if a.cc:
        rows = load(a.cc)
        series = [(title, color, cells([r for r in rows if r["label"] == label]))
                  for title, color, label in (("reno", BLUE, "leap-reno"),
                                              ("cubic", AQUA, "leap-cubic"),
                                              ("bbr-lite", VIOLET, "leap-bbr"),
                                              ("TCP", ORANGE, "tcp"))]
        grid(series, "Congestion control, 40 ms RTT (tc netem)", "MiB/s (log)",
             os.path.join(a.out, "netem_cc.png"))

if __name__ == "__main__":
    main()
