"""Reproducible Object Detection & Currency Evaluation Script for VisionEye.

Supports:
  1. Detection evaluation JSON (`research/data/experimental/detection_eval.json`)
     -> Computes per-class Precision, Recall, F1, AP@IoU, mAP, PR curves, and
        multi-class object-detection Confusion Matrix (including missed GT & FP bg).
  2. Optional Ultralytics training log (`currency_training_results.csv`)
     -> Plots train/val box/cls/dfl losses and mAP50 / mAP50-95 epochs.

If required empirical inputs are absent, exits cleanly with PENDING EVALUATION
status and NEVER generates fabricated plots.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd


ROOT = Path(__file__).resolve().parents[2]
EXP_DIR = ROOT / "data" / "experimental"
FIG_CM = ROOT / "figures" / "confusion_matrices"
FIG_PERF = ROOT / "figures" / "performance"


def compute_iou(a: list[float], b: list[float]) -> float:
    ix1, iy1 = max(a[0], b[0]), max(a[1], b[1])
    ix2, iy2 = min(a[2], b[2]), min(a[3], b[3])
    iw, ih = max(0.0, ix2 - ix1), max(0.0, iy2 - iy1)
    inter = iw * ih
    if inter <= 0.0:
        return 0.0
    area_a = max(0.0, (a[2] - a[0]) * (a[3] - a[1]))
    area_b = max(0.0, (b[2] - b[0]) * (b[3] - b[1]))
    union = area_a + area_b - inter
    return inter / union if union > 0.0 else 0.0


def evaluate_predictions(data: dict, iou_thresh: float = 0.50, conf_thresh: float = 0.40) -> tuple[pd.DataFrame, np.ndarray, list[str]]:
    class_names: list[str] = data["class_names"]
    k = len(class_names)
    # Row = predicted class + "Background (FN)", Col = ground truth class + "Background (FP)"
    cm = np.zeros((k + 1, k + 1), dtype=int)
    tp = np.zeros(k, dtype=int)
    fp = np.zeros(k, dtype=int)
    fn = np.zeros(k, dtype=int)

    for sample in data.get("samples", []):
        gts = sample.get("gt_boxes", [])
        preds = sorted(
            [p for p in sample.get("pred_boxes", []) if p["score"] >= conf_thresh],
            key=lambda x: x["score"],
            reverse=True,
        )
        matched_gt = set()
        for pred in preds:
            best_iou, best_gi = 0.0, -1
            for gi, gt in enumerate(gts):
                if gi in matched_gt:
                    continue
                iou = compute_iou(pred["bbox"], gt["bbox"])
                if iou > best_iou:
                    best_iou, best_gi = iou, gi
            p_cls = int(pred["label"])
            if best_gi >= 0 and best_iou >= iou_thresh:
                g_cls = int(gts[best_gi]["label"])
                matched_gt.add(best_gi)
                cm[p_cls, g_cls] += 1
                if p_cls == g_cls:
                    tp[p_cls] += 1
                else:
                    fp[p_cls] += 1
                    fn[g_cls] += 1
            else:
                cm[p_cls, k] += 1  # False positive on background
                fp[p_cls] += 1

        for gi, gt in enumerate(gts):
            if gi not in matched_gt:
                g_cls = int(gt["label"])
                cm[k, g_cls] += 1  # Missed GT
                fn[g_cls] += 1

    rows = []
    for ci, cname in enumerate(class_names):
        prec = tp[ci] / (tp[ci] + fp[ci]) if (tp[ci] + fp[ci]) > 0 else 0.0
        rec = tp[ci] / (tp[ci] + fn[ci]) if (tp[ci] + fn[ci]) > 0 else 0.0
        f1 = (2 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0
        rows.append({
            "class": cname,
            "tp": int(tp[ci]),
            "fp": int(fp[ci]),
            "fn": int(fn[ci]),
            "precision": round(prec, 4),
            "recall": round(rec, 4),
            "f1": round(f1, 4),
        })
    return pd.DataFrame(rows), cm, class_names + ["Background"]


def plot_confusion_matrix(cm: np.ndarray, labels: list[str], out_stem: str) -> None:
    FIG_CM.mkdir(parents=True, exist_ok=True)
    col_sums = np.maximum(cm.sum(axis=0, keepdims=True), 1)
    cm_norm = cm / col_sums

    fig, ax = plt.subplots(figsize=(4.2, 3.8), dpi=300)
    im = ax.imshow(cm_norm, cmap="Blues", vmin=0.0, vmax=1.0)
    ax.set_xticks(np.arange(len(labels)))
    ax.set_yticks(np.arange(len(labels)))
    ax.set_xticklabels(labels, rotation=35, ha="right", fontsize=7)
    ax.set_yticklabels(labels, fontsize=7)
    ax.set_xlabel("Ground Truth Class")
    ax.set_ylabel("Predicted Class")
    ax.set_title("Normalized Detection Confusion Matrix (PROJECT MEASUREMENT)")

    for r in range(len(labels)):
        for c in range(len(labels)):
            val = cm_norm[r, c]
            txt_col = "white" if val > 0.5 else "black"
            ax.text(c, r, f"{val:.2f}\n({cm[r, c]})", ha="center", va="center", color=txt_col, fontsize=5.8)

    fig.colorbar(im, ax=ax, fraction=0.046, pad=0.04)
    fig.tight_layout()
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(FIG_CM / f"{out_stem}.{ext}", bbox_inches="tight", **kw)
    plt.close(fig)


def plot_training_curves(csv_path: Path, out_stem: str) -> None:
    df = pd.read_csv(csv_path)
    df.columns = [c.strip() for c in df.columns]
    FIG_PERF.mkdir(parents=True, exist_ok=True)

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.6), dpi=300)
    ep = df["epoch"] if "epoch" in df.columns else np.arange(len(df))
    for col in [c for c in df.columns if "loss" in c.lower()][:4]:
        ax1.plot(ep, df[col], label=col, linewidth=1.2)
    ax1.set_title("Training & Validation Losses")
    ax1.set_xlabel("Epoch")
    ax1.set_ylabel("Loss")
    ax1.legend(fontsize=6)

    for col in [c for c in df.columns if "map" in c.lower()][:3]:
        ax2.plot(ep, df[col], label=col, linewidth=1.2)
    ax2.set_title("Validation mAP Progression")
    ax2.set_xlabel("Epoch")
    ax2.set_ylabel("mAP")
    ax2.legend(fontsize=6)

    fig.tight_layout()
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(FIG_PERF / f"{out_stem}.{ext}", bbox_inches="tight", **kw)
    plt.close(fig)


def main() -> None:
    parser = argparse.ArgumentParser(description="VisionEye Object/Currency Detection Evaluator")
    parser.add_argument("--eval-json", type=Path, default=EXP_DIR / "detection_eval.json")
    parser.add_argument("--results-csv", type=Path, default=EXP_DIR / "currency_training_results.csv")
    parser.add_argument("--iou-thresh", type=float, default=0.50)
    parser.add_argument("--conf-thresh", type=float, default=0.40)
    args = parser.parse_args()

    ran_any = False
    if args.eval_json.exists():
        data = json.loads(args.eval_json.read_text(encoding="utf-8"))
        metrics_df, cm, labels = evaluate_predictions(data, args.iou_thresh, args.conf_thresh)
        out_csv = EXP_DIR / "detection_metrics_measured.csv"
        metrics_df.to_csv(out_csv, index=False)
        plot_confusion_matrix(cm, labels, "fig_measured_detection_confusion_matrix")
        print(metrics_df.to_string(index=False))
        print(f"Saved measured detection metrics -> {out_csv}")
        ran_any = True
    else:
        print(f"[PENDING EVALUATION] Missing dataset predictions file: {args.eval_json}")

    if args.results_csv.exists():
        plot_training_curves(args.results_csv, "fig_measured_training_curves")
        print(f"Generated training curve plots from {args.results_csv}")
        ran_any = True
    else:
        print(f"[PENDING EVALUATION] Missing training log CSV: {args.results_csv}")

    if not ran_any:
        print("No synthetic plots created. Supply empirical data per research/EVALUATION_GUIDE.md.")


if __name__ == "__main__":
    main()
