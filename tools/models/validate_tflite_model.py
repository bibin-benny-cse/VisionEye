#!/usr/bin/env python3
"""
Standalone TFLite Model Artifact Validator for VisionEye (M1.3C-B).

Inspects input/output tensor shapes, dtypes, NCHW/NHWC layout, coordinate representation
(normalized [0, 1] vs input-pixel [0, imgsz]), class-score sigmoid range, absence of
embedded NMS, operator compatibility, file size, SHA-256, and deterministic smoke output.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().upper()


def load_interpreter(model_path: Path):
    try:
        import tensorflow as tf
        return tf.lite.Interpreter(model_path=str(model_path)), f"tensorflow {tf.__version__}"
    except ImportError:
        from tflite_runtime.interpreter import Interpreter
        return Interpreter(model_path=str(model_path)), "tflite_runtime"


def infer_input_layout(shape: list[int]) -> tuple[str, int, int]:
    if len(shape) != 4 or shape[0] != 1:
        raise ValueError(f"Expected 4D batch-1 input tensor, got {shape}")
    if shape[1] == 3 and shape[2] == shape[3]:
        return "NCHW", int(shape[2]), int(shape[3])
    if shape[3] == 3 and shape[1] == shape[2]:
        return "NHWC", int(shape[1]), int(shape[2])
    raise ValueError(f"Unrecognized RGB input shape (expected NCHW [1,3,H,W] or NHWC [1,H,W,3]): {shape}")


def validate_model(model_path: Path, image_path: Path | None = None) -> dict:
    import numpy as np

    if not model_path.exists():
        raise FileNotFoundError(f"Model file not found: {model_path}")

    interp, runtime_label = load_interpreter(model_path)
    interp.allocate_tensors()

    inputs = interp.get_input_details()
    outputs = interp.get_output_details()
    if len(inputs) != 1:
        raise AssertionError(f"Expected 1 input tensor, got {len(inputs)}")
    if len(outputs) != 1:
        raise AssertionError(f"Expected 1 raw output tensor (no embedded NMS), got {len(outputs)}")

    in_det = inputs[0]
    out_det = outputs[0]
    in_shape = [int(x) for x in in_det["shape"]]
    out_shape = [int(x) for x in out_det["shape"]]
    in_dtype = np.dtype(in_det["dtype"]).name
    out_dtype = np.dtype(out_det["dtype"]).name

    if in_dtype != "float32" or out_dtype != "float32":
        raise AssertionError(f"Expected float32 tensors, got in={in_dtype}, out={out_dtype}")

    layout, height, width = infer_input_layout(in_shape)

    if len(out_shape) != 3 or out_shape[0] != 1:
        raise AssertionError(f"Expected 3D batch-1 output tensor, got {out_shape}")
    if out_shape[1] == 84:
        out_layout = "CHANNELS_FIRST_[1,84,N]"
        num_predictions = out_shape[2]
    elif out_shape[2] == 84:
        out_layout = "CHANNELS_LAST_[1,N,84]"
        num_predictions = out_shape[1]
    else:
        raise AssertionError(f"Expected 84 YOLO features (4 box + 80 COCO), got {out_shape}")

    # Deterministic smoke inference (and optional image inference)
    rng = np.random.default_rng(42)
    sample = rng.uniform(0.0, 1.0, size=in_shape).astype(np.float32)

    if image_path is not None:
        from PIL import Image
        img = Image.open(image_path).convert("RGB").resize((width, height))
        arr = np.asarray(img, dtype=np.float32) / 255.0
        if layout == "NCHW":
            sample = np.transpose(arr, (2, 0, 1))[None, ...]
        else:
            sample = arr[None, ...]

    interp.set_tensor(in_det["index"], sample)
    interp.invoke()
    out_tensor = interp.get_tensor(out_det["index"])

    non_finite = int(np.size(out_tensor) - np.isfinite(out_tensor).sum())
    if non_finite != 0:
        raise AssertionError(f"Output tensor contains {non_finite} non-finite values")

    mat = out_tensor[0] if out_shape[1] == 84 else out_tensor[0].T
    coords = mat[:4, :]
    scores = mat[4:, :]
    max_coord = float(np.max(coords))
    min_score = float(np.min(scores))
    max_score = float(np.max(scores))
    coord_convention = "NORMALIZED_0_1" if max_coord <= 1.5 else "INPUT_PIXELS"

    ops = []
    try:
        ops = sorted({d["op_name"] for d in interp._get_ops_details()})
    except Exception:
        pass

    return {
        "model_path": str(model_path),
        "runtime": runtime_label,
        "size_bytes": model_path.stat().st_size,
        "sha256": sha256_file(model_path),
        "input_shape": in_shape,
        "input_dtype": in_dtype,
        "input_layout": layout,
        "output_shape": out_shape,
        "output_dtype": out_dtype,
        "output_layout": out_layout,
        "prediction_count": num_predictions,
        "coordinate_convention": coord_convention,
        "max_box_coord_observed": max_coord,
        "class_score_range": [min_score, max_score],
        "sigmoid_scores_in_unit_interval": (0.0 <= min_score and max_score <= 1.0),
        "non_finite_outputs": non_finite,
        "op_count": len(ops),
        "ops": ops,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate exported YOLOv8n TFLite artifact")
    parser.add_argument("model", type=Path, help="Path to .tflite model")
    parser.add_argument("--image", type=Path, default=None, help="Optional test image for smoke inference")
    args = parser.parse_args()

    report = validate_model(args.model, args.image)
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
