"""Reproducible POCO F5 On-Device Latency & Memory Evaluator (ADB / CSV Parser).

Consumes either:
  1. `research/data/experimental/poco_f5_latency.csv`
     Columns: `mode,run_index,preprocess_ms,inference_ms,postprocess_ms,total_frame_ms,pss_mb`
  2. Raw Android Studio / ADB logcat text (`--logcat path/to/logcat.txt`) extracting
     VisionEye `[PERF]` and `inferenceTimeMs` telemetry lines.

Generates IEEE boxplot/distribution figures ONLY when real device measurements exist.
"""

from __future__ import annotations

import argparse
import re
from pathlib import Path
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd


ROOT = Path(__file__).resolve().parents[2]
EXP_DIR = ROOT / "data" / "experimental"
FIG_PERF = ROOT / "figures" / "performance"


LOG_PATTERN = re.compile(
    r"(?P<tag>NAVIGATE|PATH|CURRENCY|PEOPLE|READ).*?"
    r"pre=(?P<pre>\d+(?:\.\d+)?)\s*ms.*?"
    r"inf=(?P<inf>\d+(?:\.\d+)?)\s*ms.*?"
    r"post=(?P<post>\d+(?:\.\d+)?)\s*ms",
    re.IGNORECASE,
)


def parse_logcat(path: Path) -> pd.DataFrame:
    rows = []
    for idx, line in enumerate(path.read_text(encoding="utf-8", errors="ignore").splitlines()):
        m = LOG_PATTERN.search(line)
        if m:
            pre = float(m.group("pre"))
            inf = float(m.group("inf"))
            post = float(m.group("post"))
            rows.append({
                "mode": m.group("tag").upper(),
                "run_index": idx,
                "preprocess_ms": pre,
                "inference_ms": inf,
                "postprocess_ms": post,
                "total_frame_ms": pre + inf + post,
            })
    return pd.DataFrame(rows)


def main() -> None:
    parser = argparse.ArgumentParser(description="VisionEye Physical Device Latency Evaluator")
    parser.add_argument("--csv", type=Path, default=EXP_DIR / "poco_f5_latency.csv")
    parser.add_argument("--logcat", type=Path, default=None)
    args = parser.parse_args()

    df = pd.DataFrame()
    if args.logcat and args.logcat.exists():
        df = parse_logcat(args.logcat)
    elif args.csv.exists():
        df = pd.read_csv(args.csv)

    if df.empty:
        print(f"[PENDING EVALUATION] No device latency CSV ({args.csv}) or logcat supplied.")
        print("Follow research/EVALUATION_GUIDE.md to collect real POCO F5 ADB measurements.")
        return

    summary_rows = []
    for mode, grp in df.groupby("mode"):
        vals = grp["inference_ms"].dropna().to_numpy()
        tots = grp["total_frame_ms"].dropna().to_numpy()
        summary_rows.append({
            "mode": mode,
            "samples": len(vals),
            "inf_mean_ms": round(float(np.mean(vals)), 2),
            "inf_median_ms": round(float(np.median(vals)), 2),
            "inf_p95_ms": round(float(np.percentile(vals, 95)), 2),
            "inf_p99_ms": round(float(np.percentile(vals, 99)), 2),
            "total_mean_ms": round(float(np.mean(tots)), 2),
            "effective_fps": round(float(1000.0 / np.mean(tots)), 2) if np.mean(tots) > 0 else 0.0,
        })
    sum_df = pd.DataFrame(summary_rows)
    out_csv = EXP_DIR / "poco_f5_latency_summary.csv"
    sum_df.to_csv(out_csv, index=False)
    print(sum_df.to_string(index=False))

    FIG_PERF.mkdir(parents=True, exist_ok=True)
    modes = list(df["mode"].unique())
    data = [df[df["mode"] == m]["total_frame_ms"].dropna().to_numpy() for m in modes]
    fig, ax = plt.subplots(figsize=(4.2, 2.7), dpi=300)
    ax.boxplot(data, labels=modes, showfliers=True, patch_artist=True,
               boxprops=dict(facecolor="#EAF4FC", edgecolor="#0072B2"))
    ax.set_ylabel("End-to-End Frame Time (ms)")
    ax.set_title("POCO F5 Measured Frame Latency Distribution")
    fig.tight_layout()
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(FIG_PERF / f"fig_measured_poco_f5_latency.{ext}", bbox_inches="tight", **kw)
    plt.close(fig)


if __name__ == "__main__":
    main()
