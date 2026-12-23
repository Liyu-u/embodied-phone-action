"""Plot the axis snap trial table and one real rapid compound recording."""

import argparse
import csv
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

from compare_axis_snap import IDENTITY, distance, load_fast, naive


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("data", type=Path)
    parser.add_argument("results", type=Path)
    args = parser.parse_args()
    with (args.results / "trials.csv").open(encoding="utf-8") as f:
        rows = [r for r in csv.DictReader(f) if r["confirm_state"]]
    session, poses, _ = load_fast(args.data, "204630")
    plt.rcParams.update({"font.family": ["Microsoft YaHei", "DejaVu Sans"],
                         "font.size": 11, "axes.unicode_minus": False,
                         "text.color": "#152d43", "axes.labelcolor": "#365168",
                         "xtick.color": "#365168", "ytick.color": "#365168"})
    fig, (single, fast) = plt.subplots(1, 2, figsize=(12, 4.6))
    fig.subplots_adjust(left=.055, right=.98, top=.78, bottom=.18, wspace=.18)
    for ax in (single, fast):
        ax.spines[:].set_visible(False)
        ax.grid(axis="y", color="#dfe7ec")
        ax.tick_params(length=0, pad=7)
        ax.set_axisbelow(True)
    x = list(range(len(rows)))
    before = [float(r["swing_before_deg"]) for r in rows]
    after = [float(r["swing_after_deg"]) for r in rows]
    single.vlines(x, after, before, color="#b6c9d2", linewidth=2)
    single.scatter(x, before, s=56, color="#486788", label="One Euro", zorder=3)
    single.scatter(x, after, s=60, color="#00856f", marker="x", linewidths=2,
                   label="开启智能轴吸附", zorder=4)
    single.set(xlim=(-1, 18), ylim=(-.16, 4), yticks=range(5), xlabel="各方向从左至右为第 1、2、3 次")
    single.set_xticks(range(1, 18, 3), [r["condition"] for r in rows[1::3]])
    single.set_title("单轴确认时的偏轴角（°）", loc="left", fontsize=14, weight="bold", pad=34)
    for i, r in enumerate(rows):
        if r["confirm_state"] == "free":
            single.text(i - .55, before[i], "保持自由", va="center", ha="right", color="#486788")
    t = [(v - session.ns[0]) / 1e9 for v in session.ns]
    angles = [distance(IDENTITY, q) for q in poses]
    candidates = [i for i, q in enumerate(poses) if naive(q)]
    fast.plot(t, angles, color="#00856f", linewidth=1.3, label="防抖轨迹与最终输出重合")
    fast.scatter([t[i] for i in candidates], [angles[i] for i in candidates],
                 color="#c45b13", s=18, label=f"单帧规则命中 {len(candidates)} 帧", zorder=3)
    fast.set(xlim=(0, t[-1]), ylim=(0, 104), xlabel="距校准时间（s）")
    fast.set_title("快速复合运动的相对转角（°）", loc="left", fontsize=14, weight="bold", pad=34)
    for ax in (single, fast):
        ax.legend(loc="lower left", bbox_to_anchor=(0, 1), ncol=2, frameon=False,
                  borderaxespad=0, borderpad=0, handlelength=1.4, columnspacing=1.2)
    fig.savefig(args.results / "comparison.png", dpi=150)


if __name__ == "__main__":
    main()
