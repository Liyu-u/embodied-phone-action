"""Optional report figure. Run after compare_filters.py --out (requires Matplotlib)."""

import argparse
import csv
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

from compare_filters import Params, distance, load_all, replay


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("data", type=Path)
    parser.add_argument("results", type=Path)
    args = parser.parse_args()
    with (args.results / "grid.csv").open(encoding="utf-8") as f:
        best = max((r for r in csv.DictReader(f) if r["eligible"] == "True"),
                   key=lambda r: float(r["hold_gain_pct"]))
    params = Params(*(float(best[k]) for k in ("min_hz", "beta", "speed_hz")))
    with (args.results / "trials.csv").open(encoding="utf-8") as f:
        rows = [r for r in csv.DictReader(f) if r["condition"] != "static"]
    s = next(s for s in load_all(args.data) if s.name == "X-" and s.trial == 3)
    plt.rcParams.update({"font.family": ["Microsoft YaHei", "DejaVu Sans"],
                         "font.size": 11, "axes.unicode_minus": False,
                         "text.color": "#152d43", "axes.labelcolor": "#365168",
                         "xtick.color": "#365168", "ytick.color": "#365168"})
    fig, (trace, lag) = plt.subplots(1, 2, figsize=(12, 4.6))
    fig.subplots_adjust(left=.074, right=.98, top=.78, bottom=.18, wspace=.23)
    for ax in (trace, lag):
        ax.spines[:].set_visible(False)
        ax.grid(axis="y", color="#dfe7ec")
        ax.tick_params(length=0, pad=7)
        ax.set_axisbelow(True)
    for method, label, color, settings in [
            ("raw", "原始姿态", "#62778c", None),
            ("fixed_2", "固定 2 Hz", "#b55c14", Params(2, 0, 1)),
            ("fixed_3.5", "固定 3.5 Hz", "#6459ad", Params(3.5, 0, 1)),
            ("one_euro", "One Euro", "#00796b", params)]:
        if method in ("raw", "one_euro"):
            q = replay(s, settings)
            idx = range(s.confirm - 40, s.confirm + 1)
            trace.plot([(s.ns[i] - s.ns[s.confirm]) / 1e6 for i in idx],
                       [distance(s.raw[0], q[i]) for i in idx], color=color, label=label,
                       marker="." if method == "raw" else None, lw=2.4 if settings else 1.5)
        if settings:
            values = sorted(float(row[k]) for row in rows if row["method"] == method
                            for k in ("out25_ms", "out50_ms", "out75_ms", "back25_ms",
                                      "back50_ms", "back75_ms"))
            lag.step(values, [100 * (i + 1) / len(values) for i in range(len(values))],
                     where="post", color=color, label=label, lw=2.4 if method == "one_euro" else 1.6)
    trace.set_title("确认前的相对转角（°）", loc="left", fontsize=14, weight="bold", pad=34)
    trace.set(xlim=(-800, 0), xticks=range(-800, 1, 200), xlabel="距确认时刻（ms）")
    lag.set_title("滞后不超过横轴值的测点占比（%）", loc="left", fontsize=14, weight="bold", pad=34)
    lag.set(xlim=(0, 140), ylim=(0, 103), xlabel="相对原始姿态的附加滞后（ms）")
    lag.axvline(50, color="#738393", ls="--", lw=1)
    lag.text(52, 5, "50 ms", fontsize=10, color="#536578")
    for ax in (trace, lag):
        ax.legend(loc="lower left", bbox_to_anchor=(0, 1), ncol=3, frameon=False,
                  borderaxespad=0, borderpad=0, handlelength=1.6, columnspacing=1.2)
    fig.savefig(args.results / "comparison.png", dpi=150)


if __name__ == "__main__":
    main()
