"""Plot successful throughput and response-time results from a full benchmark matrix."""

import argparse
import csv
from collections import defaultdict
from pathlib import Path
from statistics import median

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.ticker import FuncFormatter, NullLocator

from run_benchmarks import PROFILES


INK = "#18253a"
COLORS = ["#145c96", "#ab4d17", "#10766a", "#824885"]
MARKERS = ["o", "s", "^", "D"]
EXPERIMENTS = [
    ("01-concurrency", "Concurrency sweep", "50-worker pool, in-memory cache on, new TCP connection per request",
     [("pool50_close", "50-worker pool")]),
    ("02-cache", "In-memory cache on versus off", "50-worker pool, new TCP connection per request",
     [("pool50_close", "Cache on"), ("pool50_cache_off", "Cache off")]),
    ("03-keep-alive", "Keep-alive versus a new connection", "50-worker pool, in-memory cache on",
     [("pool50_keep_alive", "Keep-alive"), ("pool50_close", "New connection")]),
    ("04-threading", "Fixed pools versus thread-per-connection", "In-memory cache on, new TCP connection per request",
     [("pool10_close", "10 workers"), ("pool50_close", "50 workers"),
      ("pool100_close", "100 workers"), ("per_connection_close", "Thread per connection")]),
]


def add_series(ax, data, profile, label, field, levels, style):
    color, marker, line = style
    points = []
    for clients in levels:
        if (profile, clients) not in data:
            raise ValueError(f"No benchmark rows for {profile} at {clients} clients")
        values = [float(row[field]) for row in data[profile, clients] if row[field]]
        if values:
            points.append((clients, median(values), min(values), max(values)))
    if points:
        x, y, low, high = zip(*points)
        ax.errorbar(x, y, yerr=([m - lo for m, lo in zip(y, low)], [hi - m for hi, m in zip(high, y)]),
                    color=color, marker=marker, linestyle=line, linewidth=1.75, markersize=5,
                    capsize=3, elinewidth=0.9, label=label)
    return [value for _, _, low, high in points for value in (low, high)]


def draw(data, output, name, title, subtitle, profiles):
    fig, axes = plt.subplots(1, 2, figsize=(10.8, 4.1), facecolor="white")
    fig.subplots_adjust(left=0.089, right=0.975, bottom=0.30, top=0.71, wspace=0.31)
    fig.text(0.085, 0.918, title, fontsize=20, weight="bold", color=INK)
    fig.text(0.085, 0.837, subtitle, fontsize=10.5, color="#4b5969")
    levels = sorted(set.intersection(*(set(PROFILES[profile][4]) for profile, _ in profiles)))
    for ax, field, heading, unit in zip(
        axes, ["goodput_rps", "p95_ms"], ["Successful throughput", "95th-percentile response time"],
        ["HTTP 200 responses/s", "Milliseconds"],
    ):
        plotted = []
        for index, (profile, label) in enumerate(profiles):
            plotted.extend(add_series(ax, data, profile, label, field, levels,
                                      (COLORS[index], MARKERS[index], "-")))
        if name == "01-concurrency" and field == "p95_ms":
            heading = "Response time (p50 and p95)"
            plotted.extend(add_series(ax, data, profiles[0][0], "Median response time", "p50_ms", levels,
                                      (COLORS[2], MARKERS[1], "--")))
            handles, _ = ax.get_legend_handles_labels()
            ax.legend(handles, ["p95", "p50"], loc="upper left", frameon=False, ncol=2, fontsize=9)
        ax.set_xscale("log")
        ax.set_xlim(levels[0] / 1.3, levels[-1] * 1.3)
        ax.set_xticks(levels, [str(value) for value in levels])
        ax.xaxis.set_minor_locator(NullLocator())
        ax.set_title(heading, loc="left", color=INK, fontweight="semibold", pad=10)
        ax.set_xlabel("Concurrent clients (log scale)", labelpad=5)
        ax.set_ylabel(unit, labelpad=5)
        if field == "p95_ms" and plotted and min(plotted) > 0 and max(plotted) / min(plotted) >= 30:
            ax.set_yscale("log")
            ax.yaxis.set_minor_locator(NullLocator())
            ax.set_ylabel(f"{unit} (log scale)", labelpad=5)
        else:
            ax.set_ylim(bottom=0)
        ax.yaxis.set_major_formatter(FuncFormatter(lambda value, _: f"{value:,.3g}" if value < 1 else f"{value:,.0f}"))
        ax.set_axisbelow(True)
        ax.grid(axis="y", color="#dce4ed", linewidth=0.8)
        ax.spines[["top", "right"]].set_visible(False)
        ax.spines[["left", "bottom"]].set_color("#9aa7b6")
        ax.tick_params(colors=INK, labelsize=10)
    if len(profiles) > 1:
        handles, labels = axes[0].get_legend_handles_labels()
        fig.legend(handles, labels, loc="lower center", bbox_to_anchor=(0.53, 0.084),
                   ncol=len(labels), frameon=False, fontsize=10)
    fig.text(0.085, 0.046, "Points show trial medians. Whiskers span the trials. Latency describes successful requests.",
             fontsize=9, color="#4b5969")
    fig.savefig(output / f"{name}.png", dpi=240)
    plt.close(fig)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    data = defaultdict(list)
    with args.csv.open(newline="") as source:
        for row in csv.DictReader(source):
            data[row["profile"], int(row["clients"])].append(row)
    args.out.mkdir(parents=True, exist_ok=True)
    for experiment in EXPERIMENTS:
        draw(data, args.out, *experiment)


if __name__ == "__main__":
    main()
