"""VisionEye TFLite & On-Device Model Asset Inspector.

Parses TensorFlow Lite FlatBuffer model binaries directly (zero external runtime
dependency required) to verify installed binary sizes, SHA-256 hashes, subgraph
input/output tensor names, dimensions, data types, operator sets, label counts,
and calculated dense tensor buffer footprints.

Does NOT run inference, train models, or fabricate benchmark latencies.
"""

from __future__ import annotations

import hashlib
import json
import struct
import zipfile
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

# TFLite schema enum mappings (schema_v3.fbs)
TENSOR_TYPE_NAMES: dict[int, tuple[str, int]] = {
    0: ("FLOAT32", 4),
    1: ("FLOAT16", 2),
    2: ("INT32", 4),
    3: ("UINT8", 1),
    4: ("INT64", 8),
    5: ("STRING", 0),
    6: ("BOOL", 1),
    7: ("INT16", 2),
    8: ("COMPLEX64", 8),
    9: ("INT8", 1),
    10: ("FLOAT64", 8),
    11: ("COMPLEX128", 16),
    12: ("UINT64", 8),
    13: ("RESOURCE", 0),
    14: ("VARIANT", 0),
    15: ("UINT32", 4),
    16: ("UINT16", 2),
    17: ("INT4", 1),
}

BUILTIN_OPERATOR_NAMES: dict[int, str] = {
    0: "ADD",
    1: "AVERAGE_POOL_2D",
    2: "CONCATENATION",
    3: "CONV_2D",
    4: "DEPTHWISE_CONV_2D",
    5: "DEPTH_TO_SPACE",
    6: "DEQUANTIZE",
    7: "EMBEDDING_LOOKUP",
    8: "FLOOR",
    9: "FULLY_CONNECTED",
    14: "LOGISTIC",
    17: "MAX_POOL_2D",
    18: "MUL",
    19: "RELU",
    21: "RELU6",
    22: "RESHAPE",
    23: "RESIZE_BILINEAR",
    25: "SOFTMAX",
    28: "TANH",
    30: "PAD",
    32: "SUB",
    34: "MEAN",
    38: "BATCH_TO_SPACE_ND",
    39: "TRANSPOSE",
    40: "MEAN",
    41: "SUB",
    42: "DIV",
    45: "STRIDED_SLICE",
    47: "EXP",
    54: "POW",
    55: "ARG_MAX",
    62: "RSQRT",
    65: "PRELU",
    77: "RESIZE_NEAREST_NEIGHBOR",
    81: "SQUARED_DIFFERENCE",
    97: "CAST",
    98: "QUANTIZE",
    102: "HARD_SWISH",
    111: "SHAPE",
    114: "PACK",
}


class FlatBufferReader:
    """Minimal read-only FlatBuffer vtable navigator for TFLite Model schema."""

    def __init__(self, buf: bytes) -> None:
        self.buf = buf

    def u32(self, pos: int) -> int:
        return struct.unpack_from("<I", self.buf, pos)[0]

    def i32(self, pos: int) -> int:
        return struct.unpack_from("<i", self.buf, pos)[0]

    def u16(self, pos: int) -> int:
        return struct.unpack_from("<H", self.buf, pos)[0]

    def u8(self, pos: int) -> int:
        return self.buf[pos]

    def field_offset(self, table_pos: int, vtable_slot: int) -> int:
        vtable_pos = table_pos - self.i32(table_pos)
        vtable_size = self.u16(vtable_pos)
        byte_offset = 4 + 2 * vtable_slot
        if byte_offset >= vtable_size:
            return 0
        rel = self.u16(vtable_pos + byte_offset)
        return table_pos + rel if rel != 0 else 0

    def indirect(self, pos: int) -> int:
        return pos + self.u32(pos)

    def string(self, field_pos: int) -> str:
        if field_pos == 0:
            return ""
        s_pos = self.indirect(field_pos)
        length = self.u32(s_pos)
        return self.buf[s_pos + 4 : s_pos + 4 + length].decode("utf-8", errors="replace")

    def vec_len_and_start(self, field_pos: int) -> tuple[int, int]:
        if field_pos == 0:
            return 0, 0
        v_pos = self.indirect(field_pos)
        return self.u32(v_pos), v_pos + 4

    def table_vec(self, table_pos: int, slot: int) -> list[int]:
        fo = self.field_offset(table_pos, slot)
        count, start = self.vec_len_and_start(fo)
        return [self.indirect(start + 4 * i) for i in range(count)]

    def i32_vec(self, table_pos: int, slot: int) -> list[int]:
        fo = self.field_offset(table_pos, slot)
        count, start = self.vec_len_and_start(fo)
        return list(struct.unpack_from(f"<{count}i", self.buf, start)) if count else []

    def u8_field(self, table_pos: int, slot: int, default: int = 0) -> int:
        fo = self.field_offset(table_pos, slot)
        return self.u8(fo) if fo else default

    def i32_field(self, table_pos: int, slot: int, default: int = 0) -> int:
        fo = self.field_offset(table_pos, slot)
        return self.i32(fo) if fo else default

    def u32_field(self, table_pos: int, slot: int, default: int = 0) -> int:
        fo = self.field_offset(table_pos, slot)
        return self.u32(fo) if fo else default


@dataclass
class TensorSpec:
    index: int
    name: str
    shape: list[int]
    dtype: str
    byte_size: int
    quantized: bool


def parse_tflite_binary(path: Path, mode: str, label_file: Path | None) -> dict[str, Any]:
    raw = path.read_bytes()
    sha256 = hashlib.sha256(raw).hexdigest().upper()
    fb = FlatBufferReader(raw)

    ident = raw[4:8].decode("ascii", errors="replace")
    root = fb.u32(0)
    version = fb.u32_field(root, 0, 0)
    opcodes = fb.table_vec(root, 1)
    subgraphs = fb.table_vec(root, 2)
    description = fb.string(fb.field_offset(root, 3))

    # Inspect opcode names
    op_names: list[str] = []
    for oc in opcodes:
        deprecated_code = fb.u8_field(oc, 0, 0)
        custom_code = fb.string(fb.field_offset(oc, 1))
        builtin_code = fb.i32_field(oc, 3, -1)
        code = builtin_code if builtin_code >= 0 else deprecated_code
        if custom_code:
            op_names.append(f"CUSTOM:{custom_code}")
        else:
            op_names.append(BUILTIN_OPERATOR_NAMES.get(code, f"OP_{code}"))

    sg = subgraphs[0]
    tensors = fb.table_vec(sg, 0)
    in_indices = fb.i32_vec(sg, 1)
    out_indices = fb.i32_vec(sg, 2)
    operators = fb.table_vec(sg, 3)

    def read_tensor(idx: int) -> TensorSpec:
        t = tensors[idx]
        shape = fb.i32_vec(t, 0)
        ttype = fb.u8_field(t, 1, 0)
        tname = fb.string(fb.field_offset(t, 3))
        q_off = fb.field_offset(t, 4)
        quant_scales = 0
        if q_off:
            q_tbl = fb.indirect(q_off)
            sc_count, _ = fb.vec_len_and_start(fb.field_offset(q_tbl, 2))
            quant_scales = sc_count
        dtype_name, elem_bytes = TENSOR_TYPE_NAMES.get(ttype, (f"TYPE_{ttype}", 0))
        numel = 1
        for d in shape:
            numel *= max(1, d)
        return TensorSpec(
            index=idx,
            name=tname,
            shape=shape,
            dtype=dtype_name,
            byte_size=numel * elem_bytes,
            quantized=quant_scales > 0,
        )

    inputs = [asdict(read_tensor(i)) for i in in_indices]
    outputs = [asdict(read_tensor(i)) for i in out_indices]

    # Check weight tensor dtypes to summarize model weight storage format
    weight_dtypes: dict[str, int] = {}
    for t_idx in range(len(tensors)):
        t = tensors[t_idx]
        buf_idx = fb.u32_field(t, 2, 0)
        ttype = fb.u8_field(t, 1, 0)
        dtype_name, _ = TENSOR_TYPE_NAMES.get(ttype, (f"TYPE_{ttype}", 0))
        if buf_idx > 0 and t_idx not in in_indices and t_idx not in out_indices:
            weight_dtypes[dtype_name] = weight_dtypes.get(dtype_name, 0) + 1

    has_dequantize = "DEQUANTIZE" in op_names
    quant_summary = (
        "Weight-quantized (dynamic-range/FP16 weights with DEQUANTIZE ops)"
        if has_dequantize
        else "Unquantized Float32 weights and activations"
    )

    # Check embedded ZIP metadata inside TFLite (TFLite metadata is appended as a zip)
    embedded_files: list[str] = []
    try:
        with zipfile.ZipFile(path, "r") as zf:
            embedded_files = zf.namelist()
    except zipfile.BadZipFile:
        embedded_files = []

    labels_count = None
    if label_file and label_file.exists():
        lines = [ln.strip() for ln in label_file.read_text(encoding="utf-8").splitlines() if ln.strip()]
        labels_count = len(lines)

    input_total_bytes = sum(t["byte_size"] for t in inputs)
    output_total_bytes = sum(t["byte_size"] for t in outputs)

    return {
        "filename": path.name,
        "relative_path": str(path.as_posix()),
        "visioneye_mode": mode,
        "file_size_bytes": len(raw),
        "file_size_mib": round(len(raw) / (1024 * 1024), 2),
        "sha256": sha256,
        "flatbuffer_identifier": ident,
        "schema_version": version,
        "description": description,
        "subgraph_count": len(subgraphs),
        "tensor_count": len(tensors),
        "operator_node_count": len(operators),
        "unique_operator_types": sorted(set(op_names)),
        "weight_tensor_dtypes": weight_dtypes,
        "quantization_summary": quant_summary,
        "inputs": inputs,
        "outputs": outputs,
        "input_buffer_bytes": input_total_bytes,
        "input_buffer_mib": round(input_total_bytes / (1024 * 1024), 3),
        "output_buffer_bytes": output_total_bytes,
        "output_buffer_mib": round(output_total_bytes / (1024 * 1024), 2),
        "label_file": label_file.name if label_file else None,
        "label_count": labels_count,
        "embedded_metadata_files": embedded_files,
    }


def main() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    models_dir = repo_root / "app" / "src" / "main" / "assets" / "models"
    out_json = repo_root / "research" / "data" / "experimental" / "model_specs_calculated.json"
    out_json.parent.mkdir(parents=True, exist_ok=True)

    specs_map = [
        ("yolov8n.tflite", "NAVIGATE", "coco_labels.txt"),
        ("deeplabv3_ade20k.tflite", "PATH_ASSISTANCE (primary)", "ade20k_labels.txt"),
        ("bisenetv2_cityscapes.tflite", "PATH_ASSISTANCE (fallback)", "cityscapes_labels.txt"),
        ("currency_yolo11n.tflite", "CURRENCY", "currency_labels.txt"),
        ("mobilefacenet.tflite", "PEOPLE", None),
    ]

    results = []
    for fname, mode, lbl in specs_map:
        mpath = models_dir / fname
        lpath = models_dir / lbl if lbl else None
        if not mpath.exists():
            results.append({"filename": fname, "visioneye_mode": mode, "error": "FILE_NOT_FOUND"})
            continue
        results.append(parse_tflite_binary(mpath, mode, lpath))

    payload = {
        "generated_utc": datetime.now(timezone.utc).isoformat(),
        "provenance": "CALCULATED_FROM_LOCAL_TFLITE_BINARIES",
        "models_directory": "app/src/main/assets/models",
        "tflite_models": results,
        "mlkit_components": [
            {
                "component": "ML Kit Text Recognition (Latin)",
                "maven_artifact": "com.google.mlkit:text-recognition:16.0.1",
                "visioneye_mode": "READ",
                "delivery": "Bundled Play Services / ML Kit native dependency",
            },
            {
                "component": "ML Kit Face Detection",
                "maven_artifact": "com.google.mlkit:face-detection:16.1.7",
                "visioneye_mode": "PEOPLE",
                "delivery": "Bundled Play Services / ML Kit native dependency",
            },
        ],
    }
    out_json.write_text(json.dumps(payload, indent=2), encoding="utf-8")

    print("=== VisionEye TFLite Model Inventory (Verified from Local Binaries) ===")
    for item in results:
        if "error" in item:
            print(f"- {item['filename']}: {item['error']}")
            continue
        ins = ", ".join(f"{x['name']}:{x['shape']}:{x['dtype']}" for x in item["inputs"])
        outs = ", ".join(f"{x['name']}:{x['shape']}:{x['dtype']}" for x in item["outputs"])
        print(
            f"- {item['filename']} ({item['visioneye_mode']}): "
            f"{item['file_size_bytes']:,} B ({item['file_size_mib']} MiB), "
            f"in=[{ins}], out=[{outs}], out_buf={item['output_buffer_mib']} MiB, "
            f"ops={item['operator_node_count']}, labels={item['label_count']}"
        )
    print(f"\nSaved verified binary specs -> {out_json}")


if __name__ == "__main__":
    main()
