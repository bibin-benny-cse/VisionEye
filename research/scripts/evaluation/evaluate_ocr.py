"""Reproducible OCR Character Error Rate (CER) & Word Error Rate (WER) Evaluator.

Consumes `research/data/experimental/ocr_eval.csv` with columns:
  `sample_id,condition,ground_truth,predicted_text`

Computes normalized Levenshtein CER & WER stratified by capture condition
(e.g., daylight, low-light, skew, signboard, multi-paragraph page).
Exits cleanly with PENDING EVALUATION status if empirical transcripts are absent.
"""

from __future__ import annotations

import argparse
from pathlib import Path
import pandas as pd


ROOT = Path(__file__).resolve().parents[2]
EXP_DIR = ROOT / "data" / "experimental"


def edit_distance(seq_a: list[str] | str, seq_b: list[str] | str) -> int:
    m, n = len(seq_a), len(seq_b)
    dp = list(range(n + 1))
    for i in range(1, m + 1):
        prev = dp[0]
        dp[0] = i
        for j in range(1, n + 1):
            cur = dp[j]
            cost = 0 if seq_a[i - 1] == seq_b[j - 1] else 1
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + cost)
            prev = cur
    return dp[n]


def main() -> None:
    parser = argparse.ArgumentParser(description="VisionEye READ Mode OCR CER/WER Evaluator")
    parser.add_argument("--ocr-csv", type=Path, default=EXP_DIR / "ocr_eval.csv")
    args = parser.parse_args()

    if not args.ocr_csv.exists():
        print(f"[PENDING EVALUATION] Missing OCR evaluation CSV: {args.ocr_csv}")
        print("Supply empirical ML Kit transcripts per research/EVALUATION_GUIDE.md.")
        return

    df = pd.read_csv(args.ocr_csv).fillna("")
    rows = []
    for _, r in df.iterrows():
        gt = str(r["ground_truth"]).strip()
        pred = str(r["predicted_text"]).strip()
        gt_words = gt.split()
        pred_words = pred.split()
        cer = edit_distance(gt, pred) / max(1, len(gt))
        wer = edit_distance(gt_words, pred_words) / max(1, len(gt_words))
        rows.append({
            "sample_id": r["sample_id"],
            "condition": r["condition"],
            "gt_chars": len(gt),
            "cer": round(cer, 4),
            "wer": round(wer, 4),
        })

    out_df = pd.DataFrame(rows)
    out_csv = EXP_DIR / "ocr_metrics_measured.csv"
    out_df.to_csv(out_csv, index=False)
    print(out_df.groupby("condition")[["cer", "wer"]].mean().round(4).to_string())
    print(f"\nOverall Mean CER: {out_df['cer'].mean():.4f} | Overall Mean WER: {out_df['wer'].mean():.4f}")


if __name__ == "__main__":
    main()
