"""
Reproducible BiSeNetV2 (Cityscapes) -> TensorFlow Lite export and inspection script
for VisionEye Walkable Path Assistance (PATH_ASSISTANCE).

Intended environment: Google Colab / Linux x86_64 with PyTorch, ONNX, and onnx2tf / TFLite.
Reference repository: https://github.com/CoinCheung/BiSeNet (MIT License)
Pretrained weights: BiSeNetV2 trained on Cityscapes 19 evaluation classes
  - trainId 0: road
  - trainId 1: sidewalk

Note on licensing:
  - CoinCheung/BiSeNet code is MIT-licensed.
  - Pretrained Cityscapes weights are subject to the Cityscapes Dataset License
    (non-commercial academic/research use unless separately licensed).

Usage (inside Google Colab):
  1. git clone https://github.com/CoinCheung/BiSeNet.git
  2. Download model_final_v2_city.pth from the CoinCheung/BiSeNet release page.
  3. pip install onnx onnxruntime onnx2tf tensorflow ai-edge-litert
  4. python scripts/export_bisenetv2_cityscapes_tflite.py \
       --bisenet-repo ./BiSeNet \
       --weights ./model_final_v2_city.pth \
       --out-dir ./bisenetv2_export \
       --height 512 --width 512
"""

import argparse
import os
import sys
import numpy as np


def main() -> None:
    parser = argparse.ArgumentParser(description="Export CoinCheung BiSeNetV2 Cityscapes to TFLite")
    parser.add_argument("--bisenet-repo", required=True, help="Path to cloned CoinCheung/BiSeNet repo")
    parser.add_argument("--weights", required=True, help="Path to model_final_v2_city.pth checkpoint")
    parser.add_argument("--out-dir", default="./bisenetv2_export", help="Output directory")
    parser.add_argument("--height", type=int, default=512, help="Input height (must be divisible by 32)")
    parser.add_argument("--width", type=int, default=512, help="Input width (must be divisible by 32)")
    args = parser.parse_args()

    if args.height % 32 != 0 or args.width % 32 != 0:
        raise ValueError(f"BiSeNetV2 requires dimensions divisible by 32; got {args.height}x{args.width}")

    os.makedirs(args.out_dir, exist_ok=True)
    sys.path.insert(0, os.path.abspath(args.bisenet_repo))

    import torch
    from lib.models import model_factory

    net = model_factory["bisenetv2"](n_classes=19, aux_mode="eval")
    state = torch.load(args.weights, map_location="cpu")
    net.load_state_dict(state, strict=True)
    net.eval()

    # Export PyTorch NCHW model producing raw 19-class logits: [1, 19, H, W]
    # Note: Normalization matches CoinCheung/BiSeNet configs/bisenetv2_city.py:
    #   RGB [0..1] -> (pixel/255.0 - mean) / std
    #   mean = (0.3257, 0.3690, 0.3223), std = (0.2112, 0.2148, 0.2115)
    onnx_path = os.path.join(args.out_dir, f"bisenetv2_cityscapes_{args.height}x{args.width}.onnx")
    dummy_input = torch.randn(1, 3, args.height, args.width, dtype=torch.float32)

    torch.onnx.export(
        net,
        dummy_input,
        onnx_path,
        export_params=True,
        opset_version=13,
        do_constant_folding=True,
        input_names=["input_rgb"],
        output_names=["logits"],
    )
    print(f"Exported ONNX: {onnx_path}")

    # Convert ONNX -> TF SavedModel -> TFLite via onnx2tf (produces NHWC [1, H, W, 3] -> [1, H, W, 19])
    saved_model_dir = os.path.join(args.out_dir, "saved_model")
    cmd = (
        f'onnx2tf -i "{onnx_path}" -o "{saved_model_dir}" '
        f'--output_signaturedefs --non_verbose'
    )
    rc = os.system(cmd)
    if rc != 0:
        raise RuntimeError("onnx2tf conversion failed; inspect ONNX ops in Colab log.")

    import tensorflow as tf

    converter = tf.lite.TFLiteConverter.from_saved_model(saved_model_dir)
    converter.optimizations = []  # Keep FP32 first for clean Cityscapes validation
    tflite_bytes = converter.convert()

    tflite_path = os.path.join(args.out_dir, "bisenetv2_cityscapes.tflite")
    with open(tflite_path, "wb") as f:
        f.write(tflite_bytes)
    print(f"Exported TFLite: {tflite_path} ({len(tflite_bytes)} bytes)")

    # Validate actual tensor contract
    interpreter = tf.lite.Interpreter(model_path=tflite_path)
    interpreter.allocate_tensors()
    in_details = interpreter.get_input_details()
    out_details = interpreter.get_output_details()
    print("Input details:", in_details)
    print("Output details:", out_details)

    assert len(in_details) == 1, f"Expected 1 input tensor, got {len(in_details)}"
    assert len(out_details) == 1, f"Expected 1 output tensor, got {len(out_details)}"

    # Smoke-run synthetic dummy tensor
    in_shape = in_details[0]["shape"]
    sample = np.zeros(in_shape, dtype=in_details[0]["dtype"])
    interpreter.set_tensor(in_details[0]["index"], sample)
    interpreter.invoke()
    out = interpreter.get_tensor(out_details[0]["index"])
    print("Validated output sample shape:", out.shape, "dtype:", out.dtype)
    print("Copy to VisionEye: app/src/main/assets/models/bisenetv2_cityscapes.tflite")


if __name__ == "__main__":
    main()
