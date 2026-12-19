"""Generate IEEE-grade comparison and calculated-metric figures for VisionEye.

Produces strictly verified PUBLISHED BENCHMARK and CALCULATED METRIC plots from
`research/data/published/*.csv` and `research/data/experimental/model_specs_calculated.json`.
Does NOT fabricate confusion matrices, PR/ROC curves, loss curves, or device latency
distributions when raw experimental data are absent.
"""

from __future__ import annotations

import json
from pathlib import Path
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd


ROOT = Path(__file__).resolve().parents[1]
PUB_DIR = ROOT / "data" / "published"
EXP_DIR = ROOT / "data" / "experimental"
FIG_COMP = ROOT / "figures" / "model_comparison"
FIG_PERF = ROOT / "figures" / "performance"

# Okabe-Ito colorblind-safe palette
C_BLUE = "#0072B2"
C_ORANGE = "#D55E00"
C_TEAL = "#009E73"
C_PURPLE = "#CC79A7"
C_SKY = "#56B4E9"
C_GOLD = "#E69F00"
C_SLATE = "#475569"
C_RED = "#C0392B"


def setup_ieee_style() -> None:
    plt.rcParams.update({
        "font.family": "serif",
        "font.serif": ["Times New Roman", "DejaVu Serif", "Liberation Serif"],
        "font.size": 8.0,
        "axes.titlesize": 9.0,
        "axes.titleweight": "bold",
        "axes.labelsize": 8.0,
        "xtick.labelsize": 7.2,
        "ytick.labelsize": 7.2,
        "legend.fontsize": 7.0,
        "axes.spines.top": False,
        "axes.spines.right": False,
        "axes.grid": True,
        "grid.alpha": 0.25,
        "grid.linestyle": "--",
        "figure.facecolor": "#FFFFFF",
        "axes.facecolor": "#FFFFFF",
        "savefig.facecolor": "#FFFFFF",
        "svg.fonttype": "none",
        "pdf.fonttype": 42,
    })


def save_figure(fig: plt.Figure, out_dir: Path, stem: str) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)
    for ext, kw in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(out_dir / f"{stem}.{ext}", bbox_inches="tight", pad_inches=0.06, **kw)
    plt.close(fig)


# ---------------------------------------------------------------------------
# A. Object Detection Benchmarks (Ultralytics Official COCO val2017)
# ---------------------------------------------------------------------------

def plot_yolo_coco_map(df: pd.DataFrame) -> None:
    variants = ["n", "s", "m", "l", "x"]
    families = ["YOLOv5u", "YOLOv8", "YOLO11"]
    colors = {"YOLOv5u": C_SLATE, "YOLOv8": C_BLUE, "YOLO11": C_TEAL}
    hatches = {"YOLOv5u": "", "YOLOv8": "//", "YOLO11": ".."}

    x = np.arange(len(variants))
    w = 0.25
    fig, ax = plt.subplots(figsize=(3.55, 2.55), dpi=300)

    for i, fam in enumerate(families):
        sub = df[df["family"] == fam].set_index("variant").loc[variants]
        bars = ax.bar(
            x + (i - 1) * w,
            sub["map_val_50_95"],
            width=w,
            label=fam,
            color=colors[fam],
            hatch=hatches[fam],
            edgecolor="#1E293B",
            linewidth=0.6,
        )
        for idx_b, b in enumerate(bars):
            val = b.get_height()
            ax.text(
                b.get_x() + b.get_width() / 2,
                val + 0.5,
                f"{val:.1f}",
                ha="center",
                va="bottom",
                fontsize=5.6,
                rotation=90,
            )

    ax.set_xticks(x)
    ax.set_xticklabels([f"Scale-{v}" for v in variants])
    ax.set_ylabel("COCO $\\mathrm{mAP}^{val}_{50:95}$ (%)")
    ax.set_ylim(25, 62)
    ax.set_title("Object Detection Accuracy on COCO val2017 (640 px)")
    ax.legend(frameon=True, facecolor="white", edgecolor="#CBD5E1", loc="upper left")
    fig.text(0.5, -0.02, "Source: Ultralytics Official Benchmarks [COCO val2017]. YOLOv8n used in VisionEye NAVIGATE.",
             ha="center", fontsize=6.0, color="#475569")
    save_figure(fig, FIG_COMP, "fig15_yolo_coco_map_comparison")


def plot_yolo_params_flops(df: pd.DataFrame) -> None:
    sub_models = ["YOLOv5nu", "YOLOv8n", "YOLO11n", "YOLOv5su", "YOLOv8s", "YOLO11s"]
    sub = df.set_index("model").loc[sub_models]
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.55), dpi=300)

    x = np.arange(len(sub_models))
    bar_colors = [C_SLATE, C_BLUE, C_TEAL, C_SLATE, C_BLUE, C_TEAL]
    bar_hatches = ["", "//", "..", "", "//", ".."]

    b1 = ax1.bar(x, sub["params_m"], color=bar_colors, hatch=bar_hatches, edgecolor="#1E293B", linewidth=0.6)
    ax1.set_title("Parameter Count (Millions)")
    ax1.set_ylabel("Parameters (M)")
    ax1.set_xticks(x)
    ax1.set_xticklabels(sub_models, rotation=22, ha="right")
    ax1.set_ylim(0, 13.5)
    for b in b1:
        ax1.text(b.get_x() + b.get_width() / 2, b.get_height() + 0.25, f"{b.get_height():.1f}",
                 ha="center", va="bottom", fontsize=6.3)

    b2 = ax2.bar(x, sub["flops_b"], color=bar_colors, hatch=bar_hatches, edgecolor="#1E293B", linewidth=0.6)
    ax2.set_title("Compute Complexity at 640$\\times$640 (GFLOPs)")
    ax2.set_ylabel("FLOPs (B)")
    ax2.set_xticks(x)
    ax2.set_xticklabels(sub_models, rotation=22, ha="right")
    ax2.set_ylim(0, 34)
    for b in b2:
        ax2.text(b.get_x() + b.get_width() / 2, b.get_height() + 0.5, f"{b.get_height():.1f}",
                 ha="center", va="bottom", fontsize=6.3)

    fig.suptitle("Mobile-Tier YOLO Complexity Comparison (Nano & Small Variants)", fontsize=9.2, fontweight="bold", y=1.02)
    fig.text(0.5, -0.04, "Note: VisionEye deploys YOLOv8n (NAVIGATE) and YOLO11n architecture (CURRENCY fine-tuned).",
             ha="center", fontsize=6.2, color="#475569")
    fig.tight_layout()
    save_figure(fig, FIG_COMP, "fig16_yolo_params_flops_comparison")


def plot_yolo_tradeoffs(df: pd.DataFrame) -> None:
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.75), dpi=300)
    styles = {
        "YOLOv5u": (C_SLATE, "s", "--"),
        "YOLOv8": (C_BLUE, "o", "-"),
        "YOLO11": (C_TEAL, "^", "-."),
    }

    for fam, (col, mk, ls) in styles.items():
        sub = df[df["family"] == fam].sort_values("params_m")
        ax1.plot(sub["params_m"], sub["map_val_50_95"], color=col, marker=mk, linestyle=ls, linewidth=1.3, markersize=4.5, label=fam)
        ax2.plot(sub["cpu_onnx_fp32_ms"], sub["map_val_50_95"], color=col, marker=mk, linestyle=ls, linewidth=1.3, markersize=4.5, label=fam)

    # Highlight VisionEye base models
    for mdl, offset in [("YOLOv8n", (7, -6)), ("YOLO11n", (7, 3))]:
        r = df[df["model"] == mdl].iloc[0]
        ax1.scatter([r["params_m"]], [r["map_val_50_95"]], s=65, facecolors="none", edgecolors=C_ORANGE, linewidths=1.4, zorder=6)
        ax1.annotate(mdl, (r["params_m"], r["map_val_50_95"]), xytext=offset, textcoords="offset points", fontsize=6.4, fontweight="bold", color=C_ORANGE)
        ax2.scatter([r["cpu_onnx_fp32_ms"]], [r["map_val_50_95"]], s=65, facecolors="none", edgecolors=C_ORANGE, linewidths=1.4, zorder=6)
        ax2.annotate(mdl, (r["cpu_onnx_fp32_ms"], r["map_val_50_95"]), xytext=offset, textcoords="offset points", fontsize=6.4, fontweight="bold", color=C_ORANGE)

    ax1.set_title("Accuracy vs. Parameter Count")
    ax1.set_xlabel("Parameters (M)")
    ax1.set_ylabel("COCO $\\mathrm{mAP}^{val}_{50:95}$ (%)")
    ax1.set_ylim(32, 57)
    ax1.legend(frameon=True, facecolor="white", edgecolor="#CBD5E1", loc="lower right")

    ax2.set_title("Accuracy vs. Reference CPU Latency")
    ax2.set_xlabel("ONNX Runtime FP32 CPU Latency (ms, 8 EPYC Cores)")
    ax2.set_ylabel("COCO $\\mathrm{mAP}^{val}_{50:95}$ (%)")
    ax2.set_ylim(32, 57)
    ax2.legend(frameon=True, facecolor="white", edgecolor="#CBD5E1", loc="lower right")

    fig.text(0.5, -0.03, "Source: Ultralytics official docs (Batch 1, 640x640, excluding pre/postprocessing). Highlighted circles denote VisionEye nano architectures.",
             ha="center", fontsize=6.0, color="#475569")
    fig.tight_layout()
    save_figure(fig, FIG_COMP, "fig17_yolo_map_vs_params_latency")


# ---------------------------------------------------------------------------
# B. Semantic Segmentation (Strictly Separated: Cityscapes vs ADE20K)
# ---------------------------------------------------------------------------

def plot_cityscapes_benchmark(df: pd.DataFrame) -> None:
    sub = df[df["split"] == "val"].copy()
    sub = sub.sort_values("miou_pct", ascending=True)
    y = np.arange(len(sub))
    colors = []
    for m in sub["model"]:
        if "BiSeNetV2" in m and "-L" not in m:
            colors.append(C_ORANGE)
        elif "DeepLab" in m:
            colors.append(C_BLUE)
        elif "SegFormer" in m:
            colors.append(C_TEAL)
        else:
            colors.append(C_SLATE)

    fig, ax = plt.subplots(figsize=(3.55, 2.9), dpi=300)
    bars = ax.barh(y, sub["miou_pct"], color=colors, edgecolor="#1E293B", linewidth=0.55, height=0.68)
    ax.set_yticks(y)
    ax.set_yticklabels(sub["model"], fontsize=6.6)
    ax.set_xlabel("Cityscapes Validation mIoU (%)")
    ax.set_title("Cityscapes Val mIoU (Strict Same-Dataset Scope)")
    ax.set_xlim(60, 88)

    for b in bars:
        w = b.get_width()
        ax.text(w + 0.5, b.get_y() + b.get_height() / 2, f"{w:.1f}%", va="center", ha="left", fontsize=6.2)

    fig.text(0.5, -0.09, "Orange = BiSeNetV2 (VisionEye preserved Cityscapes fallback). Do NOT compare directly with ADE20K mIoU.",
             ha="center", fontsize=5.5, color="#475569")
    save_figure(fig, FIG_COMP, "fig18_cityscapes_segmentation_benchmark")


def plot_ade20k_benchmark(df: pd.DataFrame) -> None:
    sub = df.sort_values("miou_ss_pct", ascending=True).copy()
    y = np.arange(len(sub))
    colors = [
        C_ORANGE if "DeepLabV3-MobileNetV2-ADE20K" in m else (C_TEAL if "SegFormer" in m else C_BLUE)
        for m in sub["model"]
    ]

    fig, ax = plt.subplots(figsize=(3.55, 2.7), dpi=300)
    bars = ax.barh(y, sub["miou_ss_pct"], color=colors, edgecolor="#1E293B", linewidth=0.55, height=0.66)
    ax.set_yticks(y)
    ax.set_yticklabels(sub["model"], fontsize=6.6)
    ax.set_xlabel("ADE20K Validation mIoU (%, 150 Scene Classes)")
    ax.set_title("ADE20K Val mIoU Comparison (Indoor + Outdoor)")
    ax.set_xlim(0, 54)

    for b in bars:
        w = b.get_width()
        ax.text(w + 0.6, b.get_y() + b.get_height() / 2, f"{w:.2f}%" if abs(w - 32.04) < 0.01 or abs(w - 45.65) < 0.01 else f"{w:.1f}%",
                va="center", ha="left", fontsize=6.2)

    fig.text(0.5, -0.09, "Orange = mobilenetv2_ade20k_train (TF Zoo, 32.04% val mIoU) exported as VisionEye's active PATH_ASSISTANCE model.",
             ha="center", fontsize=5.4, color="#475569")
    save_figure(fig, FIG_COMP, "fig19_ade20k_segmentation_benchmark")


# ---------------------------------------------------------------------------
# C. Face Verification (MobileFaceNets CASIA-Webface Uniform Protocol)
# ---------------------------------------------------------------------------

def plot_face_verification(df: pd.DataFrame) -> None:
    sub = df[df["protocol_group"] == "CASIA-Webface Uniform Protocol"].copy()
    sub = sub[sub["model"].isin([
        "MobileNetV1", "MobileNetV2", "MobileNetV2-GDConv", "ShuffleNet (1x g=3)",
        "MobileFaceNet-S", "MobileFaceNet-M", "MobileFaceNet (112x112)"
    ])].copy()

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.85), dpi=300)

    # Panel 1: LFW & AgeDB-30 under same CASIA-Webface protocol
    sub_s = sub.sort_values("agedb30_acc_pct", ascending=True)
    y = np.arange(len(sub_s))
    h = 0.36
    ax1.barh(y + h / 2, sub_s["lfw_acc_pct"], height=h, color=C_BLUE, label="LFW (%)", edgecolor="#1E293B", linewidth=0.5)
    ax1.barh(y - h / 2, sub_s["agedb30_acc_pct"], height=h, color=C_TEAL, hatch="//", label="AgeDB-30 (%)", edgecolor="#1E293B", linewidth=0.5)
    ax1.set_yticks(y)
    ax1.set_yticklabels(sub_s["model"], fontsize=6.6)
    ax1.set_xlim(85, 102.0)
    ax1.set_xlabel("Verification Accuracy (%)")
    ax1.set_title("CASIA-Webface + ArcFace Benchmarks")
    ax1.legend(loc="upper center", bbox_to_anchor=(0.5, -0.22), ncol=2, frameon=True, facecolor="white")

    # Panel 2: AgeDB-30 Accuracy vs Snapdragon 820 CPU latency (ms)
    offset_map = {
        "MobileFaceNet (112x112)": (5, 3),
        "MobileFaceNet-M": (5, 0),
        "MobileFaceNet-S": (5, -6),
        "MobileNetV2-GDConv": (-32, 8),
        "MobileNetV2": (-18, 9),
        "MobileNetV1": (-16, 9),
        "ShuffleNet (1x g=3)": (6, 2),
    }
    for _, r in sub.iterrows():
        is_mfn = "MobileFaceNet" in r["model"]
        col = C_ORANGE if "112x112" in r["model"] else (C_TEAL if is_mfn else C_SLATE)
        mk = "^" if is_mfn else "o"
        ax2.scatter(r["sd820_ncnn_4t_ms"], r["agedb30_acc_pct"], s=r["params_m"] * 28 + 20, color=col, marker=mk, edgecolor="#1E293B", linewidth=0.7)
        dx, dy = offset_map.get(r["model"], (4, 2))
        ax2.annotate(r["model"].replace(" (112x112)", ""), (r["sd820_ncnn_4t_ms"], r["agedb30_acc_pct"]),
                     xytext=(dx, dy), textcoords="offset points", fontsize=5.8)

    ax2.set_title("AgeDB-30 Accuracy vs. Mobile CPU Latency")
    ax2.set_xlabel("Snapdragon 820 4-Thread CPU Time (ms, NCNN)")
    ax2.set_ylabel("AgeDB-30 Accuracy (%)")
    ax2.set_xlim(15, 68)
    ax2.set_ylim(88, 94.2)

    fig.text(0.5, -0.01, "Source: Chen et al. (arXiv:1804.07573, Table 2). Marker area proportional to params (0.83M–3.2M). VisionEye uses 192-d.",
             ha="center", fontsize=5.6, color="#475569")
    fig.subplots_adjust(bottom=0.27, wspace=0.28)
    save_figure(fig, FIG_COMP, "fig20_face_verification_lfw_speed")


# ---------------------------------------------------------------------------
# D. Calculated On-Device Model Footprints (Verified Local TFLite Binaries)
# ---------------------------------------------------------------------------

def plot_calculated_model_footprints(specs: dict) -> None:
    models = specs["tflite_models"]
    names = [f"{m['filename']}\n({m['visioneye_mode'].split()[0]})" for m in models]
    file_mib = [m["file_size_mib"] for m in models]
    out_mib = [m["output_buffer_mib"] for m in models]
    in_mib = [m["input_buffer_mib"] for m in models]

    y = np.arange(len(models))
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.7), dpi=300)

    bars1 = ax1.barh(y, file_mib, color=[C_BLUE, C_ORANGE, C_SLATE, C_TEAL, C_PURPLE], edgecolor="#1E293B", linewidth=0.6, height=0.62)
    ax1.set_yticks(y)
    ax1.set_yticklabels(names, fontsize=6.6)
    ax1.set_xlabel("APK Asset File Size (MiB)")
    ax1.set_title("TFLite FlatBuffer Binary Size on Disk")
    ax1.set_xlim(0, 15.5)
    for b in bars1:
        w = b.get_width()
        ax1.text(w + 0.25, b.get_y() + b.get_height() / 2, f"{w:.2f} MiB", va="center", ha="left", fontsize=6.3)

    io_total = [i + o for i, o in zip(in_mib, out_mib)]
    bars2 = ax2.barh(y, io_total, color=[C_BLUE, C_RED, C_SLATE, C_TEAL, C_PURPLE], edgecolor="#1E293B", linewidth=0.6, height=0.62)
    ax2.set_xscale("log")
    ax2.set_yticks(y)
    ax2.set_yticklabels([""] * len(names))
    ax2.set_xlabel("Native Direct I/O Tensor Footprint (MiB, Log Scale)")
    ax2.set_title("Calculated Dense I/O Buffer RAM (Input + Output)")
    ax2.set_xlim(0.05, 500)
    for b, tot in zip(bars2, io_total):
        ax2.text(tot * 1.18, b.get_y() + b.get_height() / 2, f"{tot:.2f} MiB", va="center", ha="left", fontsize=6.2)

    fig.suptitle("VisionEye Installed TFLite Asset Sizes vs. Calculated Tensor Memory Footprint", fontsize=9.0, fontweight="bold", y=1.02)
    fig.text(0.5, -0.04, "CALCULATED METRIC from `app/src/main/assets/models/*.tflite` via `inspect_models.py`. DeepLabV3 ADE20K outputs [1,513,513,151] FP32 logits (151.59 MiB).",
             ha="center", fontsize=5.8, color="#475569")
    fig.tight_layout()
    save_figure(fig, FIG_PERF, "fig21_visioneye_tflite_size_memory")


def plot_calculated_op_and_class_profile(specs: dict) -> None:
    models = specs["tflite_models"]
    short = [m["filename"].replace(".tflite", "") for m in models]
    op_counts = [m["operator_node_count"] for m in models]
    class_counts = [m["label_count"] if m["label_count"] is not None else 192 for m in models]
    class_lbls = [
        f"{m['label_count']} classes" if m["label_count"] is not None else "192-d embed"
        for m in models
    ]

    x = np.arange(len(models))
    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(7.16, 2.55), dpi=300)

    b1 = ax1.bar(x, op_counts, color=C_BLUE, edgecolor="#1E293B", linewidth=0.6)
    ax1.set_xticks(x)
    ax1.set_xticklabels(short, rotation=22, ha="right", fontsize=6.7)
    ax1.set_ylabel("Compiled Operator Nodes")
    ax1.set_title("TFLite Graph Operator Count")
    ax1.set_ylim(0, 415)
    for b in b1:
        ax1.text(b.get_x() + b.get_width() / 2, b.get_height() + 6, f"{int(b.get_height())}", ha="center", va="bottom", fontsize=6.5)

    b2 = ax2.bar(x, class_counts, color=[C_TEAL, C_ORANGE, C_SLATE, C_TEAL, C_PURPLE], edgecolor="#1E293B", linewidth=0.6)
    ax2.set_xticks(x)
    ax2.set_xticklabels(short, rotation=22, ha="right", fontsize=6.7)
    ax2.set_ylabel("Output Classes / Embedding Dim")
    ax2.set_title("Semantic Output Dimensionality")
    ax2.set_ylim(0, 225)
    for b, lbl in zip(b2, class_lbls):
        ax2.text(b.get_x() + b.get_width() / 2, b.get_height() + 4, lbl, ha="center", va="bottom", fontsize=6.0)

    fig.text(0.5, -0.04, "CALCULATED METRIC parsed directly from TFLite FlatBuffer subgraphs and bundled label files.",
             ha="center", fontsize=6.0, color="#475569")
    fig.tight_layout()
    save_figure(fig, FIG_PERF, "fig22_visioneye_model_profile_matrix")


def main() -> None:
    setup_ieee_style()
    yolo_df = pd.read_csv(PUB_DIR / "object_detection_coco_ultralytics.csv")
    city_df = pd.read_csv(PUB_DIR / "semantic_segmentation_cityscapes.csv")
    ade_df = pd.read_csv(PUB_DIR / "semantic_segmentation_ade20k.csv")
    face_df = pd.read_csv(PUB_DIR / "face_verification_benchmarks.csv")
    specs = json.loads((EXP_DIR / "model_specs_calculated.json").read_text(encoding="utf-8"))

    plot_yolo_coco_map(yolo_df)
    plot_yolo_params_flops(yolo_df)
    plot_yolo_tradeoffs(yolo_df)
    plot_cityscapes_benchmark(city_df)
    plot_ade20k_benchmark(ade_df)
    plot_face_verification(face_df)
    plot_calculated_model_footprints(specs)
    plot_calculated_op_and_class_profile(specs)
    print(f"Generated 8 IEEE benchmark & calculated-metric figures -> {FIG_COMP} & {FIG_PERF}")


if __name__ == "__main__":
    main()
