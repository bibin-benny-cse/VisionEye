#!/usr/bin/env python3
"""
Reproducible YOLOv8n Float32 CPU TFLite Exporter for VisionEye (M1.3C-B).

Exports an official Ultralytics `yolov8n.pt` COCO detection checkpoint to:
  - 512x512 Float32 raw-output `.tflite` candidate (`yolov8n_512_fp32.tflite`)
  - Optional matched 640x640 Float32 reference (`yolov8n_640_ref_fp32.tflite`)

Intended for execution inside an isolated Python virtual environment on Linux x86_64,
macOS, or Google Colab (see MODEL_SETUP.md). Never overwrites existing production
`app/src/main/assets/models/yolov8n.tflite`.

Licensing note:
  Ultralytics YOLOv8 (`ultralytics` package and official `yolov8n.pt` weights) is
  distributed under AGPL-3.0 unless a commercial Ultralytics license is obtained.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import sys
from pathlib import Path


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().upper()


def verify_coco_labels(model_names: dict[int, str], labels_path: Path) -> None:
    if len(model_names) != 80:
        raise ValueError(f"Expected 80 COCO classes, found {len(model_names)}")
    if not labels_path.exists():
        raise FileNotFoundError(f"Missing VisionEye COCO labels file: {labels_path}")
    expected = [line.strip() for line in labels_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    if len(expected) != 80:
        raise ValueError(f"Expected 80 labels in {labels_path}, found {len(expected)}")
    for idx, name in enumerate(expected):
        actual = model_names.get(idx)
        if actual != name:
            raise ValueError(f"COCO class ordering mismatch at index {idx}: expected '{name}', got '{actual}'")


def export_variant(model, imgsz: int, output_path: Path, work_dir: Path) -> dict:
    print(f"\n[Export] Starting imgsz={imgsz} FP32 TFLite export on CPU...")
    exported = Path(
        model.export(
            format="tflite",
            imgsz=imgsz,
            batch=1,
            half=False,
            int8=False,
            nms=False,
            device="cpu",
            project=str(work_dir),
            name=f"export_{imgsz}",
        )
    )
    if not exported.exists():
        raise FileNotFoundError(f"Exporter reported missing output: {exported}")
    output_path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(exported, output_path)
    return {
        "imgsz": imgsz,
        "output_path": str(output_path),
        "size_bytes": output_path.stat().st_size,
        "sha256": sha256_file(output_path),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Export YOLOv8n Float32 TFLite models for VisionEye")
    parser.add_argument("--checkpoint", default="yolov8n.pt", help="Path or official Ultralytics name (yolov8n.pt)")
    parser.add_argument("--work-dir", default="/tmp/visioneye_export", help="Scratch directory outside Android assets")
    parser.add_argument(
        "--assets-dir",
        default=str(Path(__file__).resolve().parents[2] / "app" / "src" / "main" / "assets" / "models"),
        help="Destination Android models directory",
    )
    parser.add_argument("--export-matched-640", action="store_true", help="Also export matched 640x640 reference")
    args = parser.parse_args()

    try:
        import ultralytics
        import tensorflow as tf
        import torch
        from ultralytics import YOLO
    except ImportError as exc:
        print(f"Missing export dependency: {exc}", file=sys.stderr)
        print("Install pinned requirements from tools/models/requirements-export.txt inside an isolated venv.", file=sys.stderr)
        return 2

    assets_dir = Path(args.assets_dir)
    prod_model = assets_dir / "yolov8n.tflite"
    if prod_model.exists():
        print(f"[Reference] Preserving existing production asset: {prod_model} ({prod_model.stat().st_size} B, SHA256={sha256_file(prod_model)})")

    work_dir = Path(args.work_dir)
    work_dir.mkdir(parents=True, exist_ok=True)

    model = YOLO(args.checkpoint)
    if getattr(model, "task", None) != "detect":
        raise ValueError(f"Expected detection task, got {getattr(model, 'task', None)}")

    ckpt_path = Path(getattr(model, "ckpt_path", args.checkpoint))
    ckpt_sha = sha256_file(ckpt_path) if ckpt_path.exists() else "UNKNOWN"
    verify_coco_labels(model.names, assets_dir / "coco_labels.txt")

    manifest = {
        "ultralytics_version": ultralytics.__version__,
        "torch_version": torch.__version__,
        "tensorflow_version": tf.__version__,
        "checkpoint": str(ckpt_path),
        "checkpoint_sha256": ckpt_sha,
        "task": model.task,
        "num_classes": len(model.names),
        "exports": [],
    }

    cand_512 = assets_dir / "yolov8n_512_fp32.tflite"
    manifest["exports"].append(export_variant(model, 512, cand_512, work_dir))

    if args.export_matched_640:
        ref_640 = work_dir / "yolov8n_640_ref_fp32.tflite"
        manifest["exports"].append(export_variant(model, 640, ref_640, work_dir))

    manifest_path = work_dir / "export_manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print("\n[Summary]")
    print(json.dumps(manifest, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
