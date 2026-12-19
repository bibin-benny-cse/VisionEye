"""Reproducible Face Verification ROC / FAR / FRR / EER Evaluator for VisionEye PEOPLE.

Evaluates MobileFaceNet 192-d L2-normalized cosine similarity pairs from
`research/data/experimental/face_verification_pairs.csv` (`pair_id,is_same,cosine_similarity`),
explicitly reporting metrics at VisionEye's production `similarityThreshold = 0.70`
(`PeopleRecognitionConfig.kt`).

Exits cleanly with PENDING EVALUATION status when pair scores are absent.
"""

from __future__ import annotations

import argparse
from pathlib import Path
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd


ROOT = Path(__file__).resolve().parents[2]
EXP_DIR = ROOT / "data" / "experimental"
FIG_PERF = ROOT / "figures" / "performance"


def compute_roc(y_true: np.ndarray, scores: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    order = np.argsort(-scores)
    y_sorted = y_true[order]
    s_sorted = scores[order]
    tps = np.cumsum(y_sorted == 1)
    fps = np.cumsum(y_sorted == 0)
    total_pos = max(1, int(np.sum(y_true == 1)))
    total_neg = max(1, int(np.sum(y_true == 0)))
    tpr = np.concatenate(([0.0], tps / total_pos))
    fpr = np.concatenate(([0.0], fps / total_neg))
    thresholds = np.concatenate(([s_sorted[0] + 1.0], s_sorted))
    return fpr, tpr, thresholds


def main() -> None:
    parser = argparse.ArgumentParser(description="VisionEye MobileFaceNet Verification Evaluator")
    parser.add_argument("--pairs-csv", type=Path, default=EXP_DIR / "face_verification_pairs.csv")
    parser.add_argument("--prod-threshold", type=float, default=0.70)
    args = parser.parse_args()

    if not args.pairs_csv.exists():
        print(f"[PENDING EVALUATION] Missing pair similarity CSV: {args.pairs_csv}")
        print("No synthetic ROC/FAR/FRR curve created. Supply pair scores per research/EVALUATION_GUIDE.md.")
        return

    df = pd.read_csv(args.pairs_csv)
    y_true = df["is_same"].astype(int).to_numpy()
    scores = df["cosine_similarity"].astype(float).to_numpy()

    fpr, tpr, thresholds = compute_roc(y_true, scores)
    roc_auc = float(np.trapezoid(tpr, fpr)) if hasattr(np, "trapezoid") else float(np.trapz(tpr, fpr))
    fnr = 1.0 - tpr
    eer_idx = int(np.argmin(np.abs(fpr - fnr)))
    eer = float((fpr[eer_idx] + fnr[eer_idx]) / 2.0)

    # Metrics at VisionEye's exact configured cosine threshold (0.70)
    pred_prod = scores >= args.prod_threshold
    pos = y_true == 1
    neg = y_true == 0
    tar_prod = float(np.mean(pred_prod[pos])) if np.any(pos) else float("nan")
    far_prod = float(np.mean(pred_prod[neg])) if np.any(neg) else float("nan")
    frr_prod = 1.0 - tar_prod

    print(f"Samples: {len(df)} | ROC AUC: {roc_auc:.4f} | EER: {eer:.4f} @ thr={thresholds[eer_idx]:.3f}")
    print(f"Production Threshold ({args.prod_threshold:.2f}): TAR={tar_prod:.4f}, FAR={far_prod:.4f}, FRR={frr_prod:.4f}")

    FIG_PERF.mkdir(parents=True, exist_ok=True)
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.7), dpi=300)
    ax1.plot(fpr, tpr, color="#0072B2", linewidth=1.4, label=f"ROC (AUC = {roc_auc:.3f})")
    ax1.plot([0, 1], [0, 1], "--", color="#94A3B8", linewidth=0.9)
    ax1.scatter([far_prod], [tar_prod], color="#D55E00", s=45, zorder=5, label=f"Thr={args.prod_threshold:.2f}")
    ax1.set_title("Face Verification ROC Curve")
    ax1.set_xlabel("False Acceptance Rate (FAR)")
    ax1.set_ylabel("True Acceptance Rate (TAR)")
    ax1.legend(fontsize=6.8)

    ax2.plot(thresholds, fpr, color="#D55E00", linewidth=1.3, label="FAR")
    ax2.plot(thresholds, fnr, color="#009E73", linewidth=1.3, linestyle="--", label="FRR")
    ax2.axvline(args.prod_threshold, color="#1E293B", linestyle=":", linewidth=1.1, label=f"Config ({args.prod_threshold:.2f})")
    ax2.set_title("FAR / FRR Threshold Sensitivity")
    ax2.set_xlabel("Cosine Similarity Threshold")
    ax2.set_ylabel("Error Rate")
    ax2.set_xlim(-0.2, 1.0)
    ax2.legend(fontsize=6.8)

    fig.tight_layout()
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(FIG_PERF / f"fig_measured_face_roc_far_frr.{ext}", bbox_inches="tight", **kw)
    plt.close(fig)


if __name__ == "__main__":
    main()
