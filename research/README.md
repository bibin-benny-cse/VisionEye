# VisionEye IEEE Research Documentation & Visualization Suite

This directory provides verified technical documentation, model inventory analysis, published peer-reviewed benchmarks, publication-grade IEEE vector figures, and reproducible evaluation scripts for the **VisionEye** multi-mode assistive Android system.

> [!IMPORTANT]
> **Scientific Integrity Policy**
> Every figure and metric in `research/` is tagged with an explicit provenance category:
> - **ARCHITECTURE** — System, pipeline, concurrency, or UI flow diagrams traced directly from verified Kotlin source code.
> - **CALCULATED METRIC** — Exact binary sizes, SHA-256 checksums, tensor shapes, and buffer footprints computed deterministically from `app/src/main/assets/models/*.tflite`.
> - **PUBLISHED BENCHMARK** — Literature baselines extracted verbatim from primary papers and official model zoos with exact citations, datasets, and protocols.
> - **PROJECT MEASUREMENT** — Real physical measurements recorded on target hardware (currently none stored in-repo).
> - **PENDING EVALUATION** — Experiments blocked on missing test datasets or physical POCO F5 benchmarking logs; scripts are supplied under `research/scripts/evaluation/`, with zero synthetic plots generated.

## Directory Layout

- [`MODEL_INVENTORY.md`](./MODEL_INVENTORY.md) — Complete specification of all 5 installed `.tflite` binaries and 2 ML Kit on-device engines.
- [`REFERENCES.md`](./REFERENCES.md) & [`REFERENCES.bib`](./REFERENCES.bib) — Verified literature, official model zoos, and IEEE references with BibTeX entries.
- [`FIGURE_INDEX.md`](./FIGURE_INDEX.md) — Master catalog of all generated IEEE figures (`SVG`, `PDF`, and 600 DPI `PNG`) with IEEE captions and provenance tags.
- [`EVALUATION_GUIDE.md`](./EVALUATION_GUIDE.md) — Reproducible offline dataset & physical POCO F5 ADB benchmarking guide.
- `data/published/` — Clean, source-cited CSV benchmark datasets (Ultralytics COCO, Cityscapes, ADE20K, MobileFaceNet LFW/AgeDB-30).
- `data/experimental/` — Calculated model binary specifications (`model_specs_calculated.json`) and target evaluation schemas.
- `scripts/` — `inspect_models.py`, `generate_architecture_diagrams.py`, `generate_figures.py`, and modular scripts in `scripts/evaluation/`.
- `figures/` — Generated publication graphics sorted into `architecture/`, `model_comparison/`, `performance/`, `confusion_matrices/`, and `qualitative/`.
- `reports/` — Audit summary of available vs. pending experimental evaluations (`EVALUATION_STATUS_REPORT.md`).

## Quick Regeneration

Using Python 3.11+ with the dependencies in `requirements.txt` (without modifying the Android Gradle project):

```bash
python research/scripts/inspect_models.py
python research/scripts/generate_architecture_diagrams.py
python research/scripts/generate_figures.py
```
