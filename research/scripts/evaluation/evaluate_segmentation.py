"""Reproducible Semantic Segmentation Evaluator for VisionEye PATH_ASSISTANCE.

Evaluates pixel-level Pixel Accuracy, Precision, Recall, IoU (Jaccard), Dice (F1),
mean IoU, confusion matrix, and optional 5-panel qualitative overlay figures across
ADE20K (4=floor, 7=road, 12=sidewalk) or Cityscapes (0=road, 1=sidewalk) masks.

Exits cleanly with PENDING EVALUATION status if empirical mask pairs are absent.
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
from PIL import Image


ROOT = Path(__file__).resolve().parents[2]
EXP_DIR = ROOT / "data" / "experimental"
FIG_CM = ROOT / "figures" / "confusion_matrices"
FIG_QUAL = ROOT / "figures" / "qualitative"


def evaluate_masks(cfg: dict) -> tuple[pd.DataFrame, np.ndarray, list[str]]:
    class_ids: list[int] = cfg["label_ids"]
    class_names: list[str] = cfg["class_names"]
    # Append "other" bucket at index len(class_ids)
    id_to_idx = {cid: i for i, cid in enumerate(class_ids)}
    k = len(class_ids) + 1
    cm = np.zeros((k, k), dtype=np.int64)

    for pair in cfg.get("pairs", []):
        pred = np.asarray(Image.open(pair["pred_mask_path"]), dtype=np.int64)
        gt = np.asarray(Image.open(pair["gt_mask_path"]), dtype=np.int64)
        if pred.shape != gt.shape:
            raise ValueError(f"Shape mismatch: pred {pred.shape} vs gt {gt.shape}")

        p_mapped = np.full(pred.shape, len(class_ids), dtype=np.int64)
        g_mapped = np.full(gt.shape, len(class_ids), dtype=np.int64)
        for cid, idx in id_to_idx.items():
            p_mapped[pred == cid] = idx
            g_mapped[gt == cid] = idx

        bins = g_mapped * k + p_mapped
        cm += np.bincount(bins.ravel(), minlength=k * k).reshape(k, k)

    rows = []
    for idx, name in enumerate(class_names):
        tp = cm[idx, idx]
        fp = cm[:, idx].sum() - tp
        fn = cm[idx, :].sum() - tp
        iou = tp / (tp + fp + fn) if (tp + fp + fn) > 0 else 0.0
        dice = (2 * tp) / (2 * tp + fp + fn) if (2 * tp + fp + fn) > 0 else 0.0
        prec = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        rec = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        rows.append({
            "class_name": name,
            "class_id": class_ids[idx],
            "iou": round(float(iou), 4),
            "dice_f1": round(float(dice), 4),
            "precision": round(float(prec), 4),
            "recall": round(float(rec), 4),
            "gt_pixels": int(cm[idx, :].sum()),
        })
    return pd.DataFrame(rows), cm, class_names + ["Other"]


def render_qualitative_panel(pair: dict, class_ids: list[int], out_stem: str) -> None:
    if "image_path" not in pair or not Path(pair["image_path"]).exists():
        return
    FIG_QUAL.mkdir(parents=True, exist_ok=True)
    rgb = np.asarray(Image.open(pair["image_path"]).convert("RGB"))
    gt = np.asarray(Image.open(pair["gt_mask_path"]), dtype=np.int64)
    pred = np.asarray(Image.open(pair["pred_mask_path"]), dtype=np.int64)

    def colorize(mask: np.ndarray) -> np.ndarray:
        canvas = np.zeros((*mask.shape, 3), dtype=np.uint8)
        for cid in class_ids:
            if cid in (4, 12, 1):  # Floor / Sidewalk -> Green
                canvas[mask == cid] = [0, 230, 118]
            elif cid in (7, 0):  # Road -> Violet
                canvas[mask == cid] = [170, 0, 255]
        return canvas

    err = np.zeros((*gt.shape, 3), dtype=np.uint8)
    walk_or_road = np.isin(gt, class_ids) | np.isin(pred, class_ids)
    match = (gt == pred) & walk_or_road
    err[match] = [0, 200, 83]
    err[walk_or_road & ~match] = [220, 38, 38]

    fig, axes = plt.subplots(1, 4, figsize=(7.16, 2.0), dpi=300)
    titles = ["Camera Frame", "Ground Truth Overlay", "Prediction Overlay", "Agreement (Green) / Error (Red)"]
    panels = [
        rgb,
        (0.55 * rgb + 0.45 * colorize(gt)).astype(np.uint8),
        (0.55 * rgb + 0.45 * colorize(pred)).astype(np.uint8),
        err,
    ]
    for ax, img, t in zip(axes, panels, titles):
        ax.imshow(img)
        ax.set_title(t, fontsize=6.8)
        ax.axis("off")

    fig.tight_layout()
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(FIG_QUAL / f"{out_stem}.{ext}", bbox_inches="tight", **kw)
    plt.close(fig)


def main() -> None:
    parser = argparse.ArgumentParser(description="VisionEye Semantic Segmentation Evaluator")
    parser.add_argument("--eval-json", type=Path, default=EXP_DIR / "segmentation_eval.json")
    args = parser.parse_args()

    if not args.eval_json.exists():
        print(f"[PENDING EVALUATION] Missing segmentation evaluation manifest: {args.eval_json}")
        print("No synthetic plots created. Supply paired masks per research/EVALUATION_GUIDE.md.")
        return

    cfg = json.loads(args.eval_json.read_text(encoding="utf-8"))
    df, cm, labels = evaluate_masks(cfg)
    out_csv = EXP_DIR / "segmentation_metrics_measured.csv"
    df.to_csv(out_csv, index=False)
    print(df.to_string(index=False))
    print(f"Mean Target IoU: {df['iou'].mean():.4f} | Saved -> {out_csv}")

    FIG_CM.mkdir(parents=True, exist_ok=True)
    row_sums = np.maximum(cm.sum(axis=1, keepdims=True), 1)
    cm_norm = cm / row_sums
    fig, ax = plt.subplots(figsize=(3.8, 3.3), dpi=300)
    im = ax.imshow(cm_norm, cmap="Blues", vmin=0.0, vmax=1.0)
    ax.set_xticks(np.arange(len(labels)))
    ax.set_yticks(np.arange(len(labels)))
    ax.set_xticklabels(labels, rotation=25, ha="right", fontsize=7)
    ax.set_yticklabels(labels, fontsize=7)
    ax.set_xlabel("Predicted Class")
    ax.set_ylabel("Ground Truth Class")
    ax.set_title("Segmentation Pixel Confusion Matrix")
    for r in range(len(labels)):
        for c in range(len(labels)):
            ax.text(c, r, f"{cm_norm[r, c]:.2f}", ha="center", va="center",
                    color="white" if cm_norm[r, c] > 0.5 else "black", fontsize=6.5)
    fig.colorbar(im, ax=ax, fraction=0.046, pad=0.04)
    fig.tight_layout()
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(FIG_CM / f"fig_measured_segmentation_cm.{ext}", bbox_inches="tight", **kw)
    plt.close(fig)

    for idx, pair in enumerate(cfg.get("pairs", [])[:3], 1):
        render_qualitative_panel(pair, cfg["label_ids"], f"fig_measured_path_qualitative_{idx}")


if __name__ == "__main__":
    main()
