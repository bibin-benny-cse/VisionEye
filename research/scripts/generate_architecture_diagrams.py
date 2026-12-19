"""Generate IEEE-grade vector architecture and methodology diagrams for VisionEye.

All 14 diagrams are traced strictly from the verified Kotlin source code in
`app/src/main/java/com/bibin/visioneye/` and exported in SVG, PDF, and 600 DPI PNG
formats under `research/figures/architecture/`.
"""

from __future__ import annotations

from pathlib import Path
import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.patches import FancyBboxPatch, FancyArrowPatch, Patch


OUT_DIR = Path(__file__).resolve().parents[1] / "figures" / "architecture"

# Okabe-Ito colorblind-safe palette paired with crisp grayscale-compatible strokes
COLORS = {
    "navy": ("#EBF2F7", "#1B4965"),       # Core orchestration / system
    "blue": ("#EAF4FC", "#0072B2"),       # Camera / sensors / input
    "teal": ("#E6F5F0", "#009E73"),       # Active AI inference / path walkable
    "amber": ("#FFF6E5", "#D55E00"),      # Decision / arbitration / thresholds
    "purple": ("#F3ECF6", "#882255"),     # Speech / TTS / Audio output
    "slate": ("#F2F4F7", "#475569"),      # Config / Storage / Repository
    "red": ("#FDECEC", "#CC2936"),        # Emergency SOS / safety guard
    "gray_opt": ("#F8FAFC", "#64748B"),   # Fallback / Optional / Deferred
}


def setup_ieee_rc() -> None:
    plt.rcParams.update({
        "font.family": "serif",
        "font.serif": ["Times New Roman", "DejaVu Serif", "Liberation Serif"],
        "font.size": 8.0,
        "axes.edgecolor": "#FFFFFF",
        "savefig.facecolor": "#FFFFFF",
        "figure.facecolor": "#FFFFFF",
        "svg.fonttype": "none",
        "pdf.fonttype": 42,
    })


def new_canvas(
    width_in: float = 7.16,
    height_in: float = 4.2,
    xlim: tuple[float, float] = (0, 100),
    ylim: tuple[float, float] = (0, 60),
    title: str = "",
):
    fig, ax = plt.subplots(figsize=(width_in, height_in), dpi=300)
    ax.set_xlim(*xlim)
    ax.set_ylim(*ylim)
    ax.axis("off")
    if title:
        ax.text(
            (xlim[0] + xlim[1]) / 2,
            ylim[1] - 1.5,
            title,
            ha="center",
            va="top",
            fontsize=9.5,
            fontweight="bold",
            color="#111827",
        )
    return fig, ax


def draw_box(
    ax,
    x: float,
    y: float,
    w: float,
    h: float,
    title: str,
    subtitle: str = "",
    tone: str = "navy",
    linestyle: str = "-",
    fontsize: float = 7.5,
    sub_fontsize: float = 6.3,
    lw: float = 1.15,
    zorder: int = 3,
):
    face, edge = COLORS[tone]
    patch = FancyBboxPatch(
        (x, y),
        w,
        h,
        boxstyle="round,pad=0.35,rounding_size=1.0",
        facecolor=face,
        edgecolor=edge,
        linewidth=lw,
        linestyle=linestyle,
        zorder=zorder,
    )
    ax.add_patch(patch)
    cx = x + w / 2
    if subtitle:
        ax.text(
            cx,
            y + h * 0.65,
            title,
            ha="center",
            va="center",
            fontsize=fontsize,
            fontweight="bold",
            color="#0F172A",
            zorder=zorder + 1,
        )
        ax.text(
            cx,
            y + h * 0.28,
            subtitle,
            ha="center",
            va="center",
            fontsize=sub_fontsize,
            color="#334155",
            zorder=zorder + 1,
        )
    else:
        ax.text(
            cx,
            y + h / 2,
            title,
            ha="center",
            va="center",
            fontsize=fontsize,
            fontweight="bold",
            color="#0F172A",
            zorder=zorder + 1,
        )
    return patch


def draw_group(
    ax,
    x: float,
    y: float,
    w: float,
    h: float,
    label: str,
    edge: str = "#94A3B8",
    linestyle: str = "--",
    fill: str = "#FAFAFA",
):
    box = FancyBboxPatch(
        (x, y),
        w,
        h,
        boxstyle="round,pad=0.25,rounding_size=1.2",
        facecolor=fill,
        edgecolor=edge,
        linewidth=0.9,
        linestyle=linestyle,
        zorder=1,
    )
    ax.add_patch(box)
    ax.text(
        x + 1.2,
        y + h - 1.0,
        label,
        ha="left",
        va="top",
        fontsize=6.8,
        fontweight="bold",
        color="#475569",
        zorder=2,
    )


def arrow(
    ax,
    p1: tuple[float, float],
    p2: tuple[float, float],
    label: str = "",
    color: str = "#334155",
    linestyle: str = "-",
    rad: float = 0.0,
    label_offset: tuple[float, float] = (0.0, 0.9),
    fontsize: float = 6.2,
):
    arr = FancyArrowPatch(
        p1,
        p2,
        arrowstyle="-|>,head_length=4.5,head_width=2.8",
        color=color,
        linewidth=1.05,
        linestyle=linestyle,
        connectionstyle=f"arc3,rad={rad}",
        zorder=4,
    )
    ax.add_patch(arr)
    if label:
        mx = (p1[0] + p2[0]) / 2 + label_offset[0]
        my = (p1[1] + p2[1]) / 2 + label_offset[1]
        ax.text(
            mx,
            my,
            label,
            ha="center",
            va="center",
            fontsize=fontsize,
            color="#1E293B",
            bbox=dict(boxstyle="round,pad=0.15", facecolor="white", edgecolor="none", alpha=0.85),
            zorder=5,
        )


def add_legend_bar(ax, y: float = 1.5, items: list[tuple[str, str, str]] | None = None):
    if items is None:
        items = [
            ("Implemented Production Flow", "navy", "-"),
            ("Fallback / Conditional Path", "gray_opt", "--"),
            ("Safety-Critical Priority", "red", "-"),
        ]
    handles = [
        Patch(
            facecolor=COLORS[tone][0],
            edgecolor=COLORS[tone][1],
            linestyle=ls,
            linewidth=1.1,
            label=lbl,
        )
        for lbl, tone, ls in items
    ]
    ax.legend(
        handles=handles,
        loc="lower center",
        bbox_to_anchor=(0.5, 0.0),
        ncol=len(handles),
        frameon=True,
        facecolor="#FFFFFF",
        edgecolor="#CBD5E1",
        fontsize=6.5,
    )


def save_all(fig, stem: str) -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    for ext, kwargs in [("svg", {}), ("pdf", {}), ("png", {"dpi": 600})]:
        fig.savefig(OUT_DIR / f"{stem}.{ext}", bbox_inches="tight", pad_inches=0.06, **kwargs)
    plt.close(fig)


# ---------------------------------------------------------------------------
# 14 Vector Diagrams
# ---------------------------------------------------------------------------

def gen_fig01_system_architecture() -> None:
    fig, ax = new_canvas(7.16, 5.1, (0, 100), (0, 74), "VisionEye Multi-Mode Assistive System Architecture")
    # Layer 1: UI & Accessibility
    draw_group(ax, 2, 57, 96, 12.2, "Presentation, Accessibility & Voice Interaction Layer")
    draw_box(ax, 4, 58.3, 29, 7.0, "MainScreen & Mode UI", "WCAG AAA Jetpack Compose (>=48dp)", "navy")
    draw_box(ax, 35.5, 58.3, 29, 7.0, "VoiceController (ASR)", "SpeechRecognizer + CommandRegistry", "purple")
    draw_box(ax, 67, 58.3, 29, 7.0, "TalkBack & Haptic Policy", "LiveRegion + AssistiveHapticPolicy", "navy")

    # Layer 2: Mode Coordinator & Hardware
    draw_group(ax, 2, 38.5, 96, 14.8, "Mode Orchestration, CameraX Acquisition & Device Sensors")
    draw_box(ax, 4, 39.8, 22, 9.8, "DefaultModeManager", "StateFlow<VisionMode>\nSingle-Active-Mode Lock", "navy")
    draw_box(ax, 29, 39.8, 33, 9.8, "CameraManager & Dispatcher", "CameraX Back Camera + FrameScheduler\n(5 FPS YOLO / ~1.7 Hz Path)", "blue")
    draw_box(ax, 65, 39.8, 31, 9.8, "GPS, Compass & UVC Diag.", "LocationEngine + OrientationEngine\nDiagnostic UVC Bridge (Deferred)", "gray_opt", linestyle="--")

    # Layer 3: 7 Assistance Subsystems
    draw_group(ax, 2, 20.0, 96, 15.0, "Mode-Scoped On-Device AI & Service Pipelines (Mutually Exclusive Activation)")
    modes = [
        ("NAVIGATE", "YOLOv8n\nOD-3A..3D", "teal"),
        ("PATH", "DeepLabV3\nADE20K", "teal"),
        ("READ", "PageDetect+\nML Kit OCR", "teal"),
        ("CURRENCY", "YOLO11n\n6 INR Notes", "teal"),
        ("PEOPLE", "ML Kit Face+\nMobileFaceNet", "teal"),
        ("GPS NAV", "Nominatim+\nOSRM Guide", "slate"),
        ("SOS", "3s Countdown\nGPS+SMS/Call", "red"),
    ]
    mw = 12.2
    for idx, (m_title, m_sub, m_tone) in enumerate(modes):
        mx = 3.8 + idx * 13.4
        draw_box(ax, mx, 21.3, mw, 9.6, m_title, m_sub, m_tone, fontsize=6.9, sub_fontsize=5.8)

    # Layer 4: Arbitration & Output
    draw_group(ax, 2, 5.0, 96, 11.4, "Arbitration, Single-Channel Speech & Hardware Output")
    draw_box(ax, 4, 6.2, 29, 6.6, "Decision & Arbitrator", "Priority Queue + 2.5s Cooldown + Track TTL", "amber", fontsize=7.2, sub_fontsize=6.0)
    draw_box(ax, 36, 6.2, 29, 6.6, "DefaultSpeechController", "Session Fencing + Watchdog + Mic Suspend", "purple", fontsize=7.2, sub_fontsize=6.0)
    draw_box(ax, 68, 6.2, 28, 6.6, "Audio & Biometric Store", "Android TTS -> Earbud | Local Prefs", "slate", fontsize=7.2, sub_fontsize=6.0)

    # Clean non-crossing Connections
    arrow(ax, (15, 58.3), (15, 49.6))
    arrow(ax, (50, 58.3), (20, 49.6), "Voice Intent", rad=0.05, label_offset=(4, 0.7))
    arrow(ax, (26, 44.7), (29, 44.7))
    arrow(ax, (45, 39.8), (10, 30.9), rad=0.06)
    arrow(ax, (45, 39.8), (23.4, 30.9))
    arrow(ax, (45, 39.8), (36.8, 30.9))
    arrow(ax, (45, 39.8), (50.2, 30.9))
    arrow(ax, (45, 39.8), (63.6, 30.9))
    arrow(ax, (80.5, 39.8), (77, 30.9))
    arrow(ax, (80.5, 39.8), (90.4, 30.9))
    arrow(ax, (18, 21.3), (18, 12.8))
    arrow(ax, (50, 21.3), (50, 12.8))
    arrow(ax, (33, 9.5), (36, 9.5))
    arrow(ax, (65, 9.5), (68, 9.5))
    arrow(ax, (90.4, 21.3), (58, 12.8), "IMMEDIATE_SAFETY", color="#CC2936", rad=-0.05, label_offset=(5, 0.9))
    add_legend_bar(ax, items=[
        ("UI / Orchestration", "navy", "-"),
        ("On-Device AI Pipeline", "teal", "-"),
        ("Arbitration / Speech", "purple", "-"),
        ("Deferred / Optional HW", "gray_opt", "--"),
        ("Emergency Bypass", "red", "-"),
    ])
    save_all(fig, "fig01_system_architecture")


def gen_fig02_mode_state_machine() -> None:
    fig, ax = new_canvas(7.16, 4.1, (0, 100), (0, 58), "Strict Mode-Based Activation & Single-Pipeline Switching Protocol")
    draw_box(ax, 38, 46, 24, 6.5, "App Launch / Home", "Default: NAVIGATE Active", "navy")
    draw_box(ax, 36, 33, 28, 7.5, "DefaultModeManager", "switchMode(targetMode)\nAtomic Listener Dispatch", "amber")

    # Left & Right mode nodes
    left_modes = [
        ("NAVIGATE", "YOLOv8n + DecisionEngine"),
        ("PATH_ASSISTANCE", "DeepLabV3 ADE20K (600ms)"),
        ("READ", "PageDetector + ML Kit OCR"),
        ("CURRENCY", "YOLO11n INR Detector"),
    ]
    right_modes = [
        ("PEOPLE", "ML Kit Face + MobileFaceNet"),
        ("NAVIGATION", "GPS + Compass + OSRM"),
        ("SOS", "3s Countdown + GPS + SMS"),
    ]
    for i, (t, s) in enumerate(left_modes):
        yy = 38 - i * 9.5
        draw_box(ax, 4, yy, 24, 6.5, t, s, "teal")
        arrow(ax, (36, 36.8 - i * 1.1), (28, yy + 3.2), rad=0.05)

    for i, (t, s) in enumerate(right_modes):
        yy = 35 - i * 11.0
        tone = "red" if t == "SOS" else ("slate" if t == "NAVIGATION" else "teal")
        draw_box(ax, 72, yy, 24, 6.5, t, s, tone)
        arrow(ax, (64, 36.8 - i * 1.4), (72, yy + 3.2), rad=-0.05)

    draw_box(ax, 34, 10, 32, 13.5, "Mode Transition Side Effects", "1. Deactivate previous coordinator\n2. Clear ReadDebugStore / stale tracks\n3. SpeechController.onModeChanged()\n4. Bind active CameraX / Sensors only", "slate", fontsize=7.3, sub_fontsize=6.3)
    arrow(ax, (50, 46), (50, 40.5), "Auto-init")
    arrow(ax, (50, 33), (50, 23.5), "Pre-activation cleanup")
    arrow(ax, (34, 16.5), (16, 9.5), "Voice: 'Go home'", linestyle="--", label_offset=(0, 1.3))
    draw_box(ax, 4, 4.5, 24, 5.2, "MainScreen / Idle", "Camera & High-Freq AI Halted", "navy")
    add_legend_bar(ax, items=[
        ("Active Vision AI Mode", "teal", "-"),
        ("Transition Guard", "amber", "-"),
        ("Emergency Override", "red", "-"),
        ("Home Exit Transition", "navy", "--"),
    ])
    save_all(fig, "fig02_mode_state_machine")


def gen_fig03_camera_frame_scheduling() -> None:
    fig, ax = new_canvas(7.16, 3.6, (0, 100), (0, 52), "CameraX Frame Acquisition, Scheduling & Zero-Leaks Resource Lifecycle")
    draw_box(ax, 3, 33, 18, 9, "CameraX Provider", "Back Camera (LENS_FACING_BACK)\nPreview + Analysis + Capture", "blue")
    draw_box(ax, 25, 33, 21, 9, "FrameAnalysisDispatcher", "Measures receivedFps\nHolds Active Mode Analyzer", "navy")
    draw_box(ax, 50, 33, 20, 9, "FrameScheduler", "minIntervalMs (200ms YOLO)\nAtomicBoolean Drop-Busy", "amber")
    draw_box(ax, 74, 33, 23, 9, "Active Mode Execution", "Yolo / Path (VisionFrame)\nRead / Currency / People (Proxy)", "teal")

    draw_box(ax, 25, 16, 21, 8, "CameraXFrameAdapter", "Non-copy Plane View\nRotation + Timestamp Meta", "blue")
    draw_box(ax, 50, 16, 20, 8, "Diagnostic UVC Bridge", "Debug Feasibility Only\n(Deferred for Production)", "gray_opt", linestyle="--")
    draw_box(ax, 74, 16, 23, 8, "finally { release/close }", "ImageProxy.close()\nscheduler.onAnalysisComplete()", "red")

    draw_box(ax, 3, 16, 18, 8, "CameraState Observer", "Error / Unexpected Close\n-> Clears Stale Detections", "red")

    arrow(ax, (21, 37.5), (25, 37.5), "YUV_420_888")
    arrow(ax, (46, 37.5), (50, 37.5), "shouldProcess()")
    arrow(ax, (70, 37.5), (74, 37.5), "Admitted")
    arrow(ax, (60, 33), (60, 27.5), "")
    ax.text(60, 26.2, "Rejected frames close immediately (no backlog)", ha="center", va="center", fontsize=6.4, color="#B91C1C")
    arrow(ax, (35.5, 33), (35.5, 24), "Wraps")
    arrow(ax, (46, 20), (74, 33), "VisionFrame", rad=-0.12, label_offset=(-4, 2.0))
    arrow(ax, (85.5, 33), (85.5, 24), "Always")
    arrow(ax, (12, 33), (12, 24), "AttachObserver")
    arrow(ax, (70, 20), (46, 35), "Debug only", linestyle="--", color="#64748B", rad=0.12)
    add_legend_bar(ax, items=[
        ("CameraX Production Path", "blue", "-"),
        ("Throttling Gate", "amber", "-"),
        ("Guaranteed Resource Release / Error", "red", "-"),
        ("Deferred Diagnostic Path", "gray_opt", "--"),
    ])
    save_all(fig, "fig03_camera_frame_scheduling")


def gen_fig04_navigate_obstacle_pipeline() -> None:
    fig, ax = new_canvas(7.16, 4.1, (0, 100), (0, 58), "NAVIGATE Mode: End-to-End Obstacle Detection & OD-3A–3D Pipeline")
    # Row 1
    draw_box(ax, 3, 40, 18, 9.5, "VisionFrame", "YUV_420_888\nRotationMeta", "blue")
    draw_box(ax, 24, 40, 21, 9.5, "ImagePreprocessor", "Letterbox 640x640 (pad=114)\nRGB [0,1] Direct NCHW", "teal")
    draw_box(ax, 48, 40, 23, 9.5, "YoloV8Detector", "yolov8n.tflite (FP32, 4 Thr)\n[1,84,8400] + NMS (0.45)", "teal")
    draw_box(ax, 74, 40, 23, 9.5, "VisibilityAssessor", "Luma/Contrast/Blur Gate\nLow-Visibility Advisory", "slate")

    # Row 2
    draw_box(ax, 74, 24, 23, 9.5, "OD-3A Object Tracker", "IoU (>=0.15) + Disp (<=0.25)\nEMA Box + 1000ms Expiry", "amber", fontsize=7.0, sub_fontsize=5.8)
    draw_box(ax, 49, 24, 22, 9.5, "OD-3B Spatial Engine", "Zones (0.33/0.67) + Hyst\nCenter Overlap + Proximity", "amber", fontsize=7.0, sub_fontsize=5.8)
    draw_box(ax, 25, 24, 21, 9.5, "OD-3C Relevance Ranker", "80 COCO -> Categories\nRelevant vs Alerts", "amber", fontsize=7.0, sub_fontsize=5.8)
    draw_box(ax, 2.5, 24, 20, 9.5, "OD-3D SpeechArbitrator", "Track Suppress + Group\nSingle-Channel + Gen", "purple", fontsize=6.8, sub_fontsize=5.7)

    # Row 3 Output
    draw_box(ax, 2.5, 9, 43.5, 8.5, "DefaultSpeechController -> TTS -> Earbud", "Deterministic Alerts ('Person ahead.') + Safety Preempt", "purple", fontsize=7.0, sub_fontsize=5.8)
    draw_box(ax, 49, 9, 48, 8.5, "CameraAssistanceScreen & CameraTestScreen", "Accessibility Status / TalkBack Safe vs Detailed Tracking HUD", "navy", fontsize=7.0, sub_fontsize=5.8)

    arrow(ax, (21, 44.7), (24, 44.7))
    arrow(ax, (45, 44.7), (48, 44.7))
    arrow(ax, (71, 44.7), (74, 44.7), "Frame QA")
    arrow(ax, (59.5, 40), (85.5, 33.5), "Raw Detections", rad=-0.08, label_offset=(-2, 1.2))
    arrow(ax, (74, 28.7), (71, 28.7))
    arrow(ax, (49, 28.7), (46, 28.7))
    arrow(ax, (25, 28.7), (22.5, 28.7))
    arrow(ax, (12.5, 24), (12.5, 17.5))
    arrow(ax, (35.5, 24), (62, 17.5), "UI StateFlow", rad=-0.06)
    add_legend_bar(ax, items=[
        ("Preprocessing & TFLite Inference", "teal", "-"),
        ("Tracking / Spatial / Relevance (OD-3A–3C)", "amber", "-"),
        ("Announcement Arbitration (OD-3D)", "purple", "-"),
    ])
    save_all(fig, "fig04_navigate_obstacle_pipeline")


def gen_fig05_path_assistance_pipeline() -> None:
    fig, ax = new_canvas(7.16, 3.8, (0, 100), (0, 54), "PATH_ASSISTANCE Mode: Indoor/Outdoor Semantic Segmentation Pipeline")
    draw_box(ax, 3, 36, 17, 9, "PathFrameAnalyzer", "Session Gen Fence\nInterval = 600ms (~1.7Hz)", "blue")
    draw_box(ax, 23, 36, 21, 9, "Direct Upright Resize", "No Letterbox + Bilinear LUT\nRGB (x/127.5 - 1.0) [-1,1]", "teal")
    draw_box(ax, 47, 36, 24, 9, "DeepLabV3 ADE20K TFLite", "[1,513,513,3] -> [1,513,513,151]\nIDs: 4=Floor, 12=Sidewalk, 7=Road", "teal")
    draw_box(ax, 74, 36, 23, 9, "BiSeNetV2 Fallback Config", "Cityscapes [1,480,640,3]->INT64\nIDs: 0=Road, 1=Sidewalk", "gray_opt", linestyle="--")

    draw_box(ax, 74, 18, 23, 10, "Lower-Half ROI (y >= 0.50)", "Divided into LEFT / CENTER / RIGHT\nPixel Ratio Accumulation", "amber")
    draw_box(ax, 44, 18, 27, 10, "PathDecisionEngine", "Sidewalk/Floor >=0.22 | Road >=0.28\n2-Frame Stability + 4.5s Cooldown", "amber")
    draw_box(ax, 18, 18, 23, 10, "Concise Speech Output", "'Floor ahead.' / 'Sidewalk on left.'\n'Road ahead.' / 'Path not identified.'", "purple")
    draw_box(ax, 3, 18, 12, 10, "PathMask\nOverlay", "Green: Walk\nViolet: Road", "navy")

    arrow(ax, (20, 40.5), (23, 40.5))
    arrow(ax, (44, 40.5), (47, 40.5))
    arrow(ax, (71, 40.5), (74, 40.5), "Config fallback", linestyle="--", color="#64748B")
    arrow(ax, (59, 36), (85.5, 28), "Argmax / Logits", rad=-0.08)
    arrow(ax, (74, 23), (71, 23))
    arrow(ax, (44, 23), (41, 23))
    arrow(ax, (59, 36), (9, 28), "96x96 Grid Mask", rad=0.14, label_offset=(0, 1.5))
    ax.text(50, 9.5, "Safety Invariant: Road class is never merged into walkable surfaces; stairs excluded due to 32.04% ADE20K val mIoU.",
            ha="center", va="center", fontsize=6.8, color="#991B1B",
            bbox=dict(boxstyle="round,pad=0.3", facecolor="#FEF2F2", edgecolor="#DC2626", linewidth=0.8))
    add_legend_bar(ax, items=[
        ("Active ADE20K Segmentation", "teal", "-"),
        ("ROI Statistics & Hysteresis", "amber", "-"),
        ("Preserved BiSeNetV2 Fallback", "gray_opt", "--"),
    ])
    save_all(fig, "fig05_path_assistance_pipeline")


def gen_fig06_read_ocr_pipeline() -> None:
    fig, ax = new_canvas(7.16, 3.6, (0, 100), (0, 52), "READ Mode: Document Boundary Detection, Rectification & Sequential OCR")
    draw_box(ax, 3, 33, 18, 9, "PageDetector &\nStabilityTracker", "Detects Doc Corners\nConfirms Steady Hold", "teal")
    draw_box(ax, 25, 33, 21, 9, "High-Res ImageCapture\n(or Manual Full Frame)", "Atomic Capture Guard\nSigns / Documents", "blue")
    draw_box(ax, 50, 33, 22, 9, "PageImageProcessor", "Perspective Warp (Doc)\nor Full-Frame Upright", "teal")
    draw_box(ax, 76, 33, 21, 9, "OcrTextExtractor", "ML Kit Latin OCR\n(16.0.1) On-Device", "teal")

    draw_box(ax, 76, 15, 21, 9, "ReadingOrderOrganizer", "Top-to-Bottom Lines\nPreserves Punctuation", "amber")
    draw_box(ax, 48, 15, 24, 9, "TextChunker", "Splits Long Documents\nNon-Truncated Chunks", "amber")
    draw_box(ax, 19, 15, 25, 9, "Sequential TTS Playback", "Auto-read Once / 'Repeat text'\n'Stop reading' Cancels Queue", "purple")
    draw_box(ax, 3, 15, 13, 9, "ReadDebug\nStore Cleanup", "Clears Bitmap &\nText on Exit", "slate")

    arrow(ax, (21, 37.5), (25, 37.5), "Auto Trigger")
    arrow(ax, (46, 37.5), (50, 37.5))
    arrow(ax, (72, 37.5), (76, 37.5))
    arrow(ax, (86.5, 33), (86.5, 24))
    arrow(ax, (76, 19.5), (72, 19.5))
    arrow(ax, (48, 19.5), (44, 19.5))
    arrow(ax, (19, 19.5), (16, 19.5), "OnExit / Reset")
    add_legend_bar(ax, items=[
        ("Vision & OCR Engine", "teal", "-"),
        ("Ordering & Chunking", "amber", "-"),
        ("Sequential Speech", "purple", "-"),
        ("Privacy Memory Cleanup", "slate", "-"),
    ])
    save_all(fig, "fig06_read_ocr_pipeline")


def gen_fig07_currency_pipeline() -> None:
    fig, ax = new_canvas(7.16, 3.6, (0, 100), (0, 52), "CURRENCY Mode: YOLO11n Indian Banknote Detection & Arbitration")
    draw_box(ax, 3, 33, 20, 9, "CurrencyCoordinator", "Mode-Scoped FrameAnalyzer\nAsync Init + Gen Fence", "navy")
    draw_box(ax, 27, 33, 21, 9, "ImagePreprocessor", "Letterbox 640x640\nRGB [0,1] NCHW Scratch", "teal")
    draw_box(ax, 52, 33, 22, 9, "CurrencyDetector", "currency_yolo11n.tflite\n[1,10,8400] (6 INR Classes)", "teal")
    draw_box(ax, 78, 33, 19, 9, "CurrencyPostProcessor", "Conf >= 0.50f\nClass-Agnostic NMS (0.45)", "amber")

    draw_box(ax, 66, 15, 31, 9, "CurrencyDecisionEngine", "2-Frame Monotonic Confirmation\nRe-announces After Note Removed", "amber")
    draw_box(ax, 33, 15, 29, 9, "Unambiguous Formatter", "'One hundred rupees.'\n'Two notes of...' (No auto-sum)", "purple")
    draw_box(ax, 3, 15, 26, 9, "UI Overlay & Voice Cmds", "INR BBox Preview + Label\n'What note is this?' / 'Repeat'", "navy")

    arrow(ax, (23, 37.5), (27, 37.5))
    arrow(ax, (48, 37.5), (52, 37.5))
    arrow(ax, (74, 37.5), (78, 37.5))
    arrow(ax, (87.5, 33), (81.5, 24))
    arrow(ax, (66, 19.5), (62, 19.5))
    arrow(ax, (33, 19.5), (29, 19.5))
    ax.text(50, 7.2, "Class Mapping: {0: INR 10, 1: INR 100, 2: INR 20, 3: INR 200, 4: INR 50, 5: INR 500} — Counterfeit verification out of scope.",
            ha="center", va="center", fontsize=6.6, color="#334155")
    add_legend_bar(ax)
    save_all(fig, "fig07_currency_pipeline")


def gen_fig08_people_recognition_pipeline() -> None:
    fig, ax = new_canvas(7.16, 4.0, (0, 100), (0, 56), "PEOPLE Mode: ML Kit Face Detection, MobileFaceNet Embedding & Consent Flow")
    draw_box(ax, 3, 38, 19, 9, "PeopleCoordinator", "Upright Bitmap\nRotation Normalized", "navy")
    draw_box(ax, 25, 38, 20, 9, "FaceDetector", "ML Kit Face Detection\nBBox + Euler X, Y, Z", "teal")
    draw_box(ax, 48, 38, 22, 9, "Face Quality Gate", "Size >= 12% Frame Min\n|Yaw/Pitch|<=35, |Roll|<=30", "amber")
    draw_box(ax, 73, 38, 24, 9, "MobileFaceNet Model", "mobilefacenet.tflite (112x112)\nNorm -> 192-d L2 Vector", "teal")

    draw_box(ax, 73, 19, 24, 9, "Local PeopleRepository", "Saved Embeddings (On-Device)\nCosine Similarity >= 0.70f", "slate")
    draw_box(ax, 45, 19, 24, 9, "PeopleDecisionEngine", "2-Frame Match Confirmation\n3.0s Cooldown / 1.2s Absence", "amber")
    draw_box(ax, 21, 19, 20, 9, "Speech Announcement", "Says Matched Name\n'Unknown' Opt-In Flag", "purple")

    # Consent Enrollment Branch
    draw_box(ax, 3, 19, 15, 9, "Enrollment Flow", "Explicit Consent\n5 Quality Samples", "red", linestyle="--")

    arrow(ax, (22, 42.5), (25, 42.5))
    arrow(ax, (45, 42.5), (48, 42.5))
    arrow(ax, (70, 42.5), (73, 42.5), "Crop GOOD")
    arrow(ax, (85, 38), (85, 28))
    arrow(ax, (73, 23.5), (69, 23.5))
    arrow(ax, (45, 23.5), (41, 23.5))
    arrow(ax, (18, 23.5), (73, 21), "Consent-gated store", linestyle="--", color="#CC2936", rad=0.22, label_offset=(0, -3.5))
    add_legend_bar(ax, items=[
        ("On-Device Inference", "teal", "-"),
        ("Quality & Temporal Gate", "amber", "-"),
        ("Consent-Gated Local Enrollment", "red", "--"),
    ])
    save_all(fig, "fig08_people_recognition_pipeline")


def gen_fig09_decision_engine_priority() -> None:
    fig, ax = new_canvas(7.16, 4.1, (0, 100), (0, 58), "DecisionEngine: Spatial Zoning, Semantic Relevance & Alert Priority Hierarchy")
    # Spatial strip at top
    draw_group(ax, 3, 38, 46, 15.5, "Camera-Relative Normalized Spatial Zones (OD-3B)")
    draw_box(ax, 5, 40, 12.5, 9, "LEFT", "x < 0.33\n(±0.03 Hyst)", "blue")
    draw_box(ax, 19.5, 40, 13, 9, "CENTER", "0.33 <= x <= 0.67\nOverlap >= 0.15", "teal")
    draw_box(ax, 34.5, 40, 12.5, 9, "RIGHT", "x > 0.67\n(±0.03 Hyst)", "blue")

    # Relevance factors
    draw_group(ax, 52, 38, 45, 15.5, "OD-3C Contextual Relevance Inputs (80 COCO Classes)")
    draw_box(ax, 54, 40, 19.5, 9, "Semantic Category", "People, Vehicles, Animals\nFixtures vs General", "amber")
    draw_box(ax, 75.5, 40, 19.5, 9, "Proximity & Quality", "Class Box-Height Curves\nConf >=0.50 General", "amber")

    # Priority Ladder
    draw_group(ax, 3, 6, 94, 29, "Strict Alert Priority Hierarchy & Arbitration Rules")
    tiers = [
        ("Rank 4: COLLISION_WARNING", "Immediate / Close Vehicle or Fast Escalation -> Preempts Speech, Bypasses Standard Cooldown", "red"),
        ("Rank 3: IMMEDIATE_OBSTACLE", "People, Close Fixtures, Central Obstructions -> Stabilized (2 obs) & Track-Gated", "amber"),
        ("Rank 2: NAVIGATION_INSTRUCTION", "Route Guidance Turns & Pedestrian Directions -> Lower Priority Than Physical Obstacles", "navy"),
        ("Rank 1: GENERAL_OBJECT_INFO", "Peripheral / Distant Background Objects -> Filtered Unless Relevant; Top-2 Selected Cap", "slate"),
    ]
    for idx, (pt, ps, tone) in enumerate(tiers):
        yy = 26.5 - idx * 5.2
        draw_box(ax, 5.5, yy, 89, 4.4, pt, ps, tone, fontsize=7.2, sub_fontsize=6.1)

    arrow(ax, (26, 38), (26, 35))
    arrow(ax, (74, 38), (74, 35))
    add_legend_bar(ax, items=[
        ("Rank 4 Safety Preemption", "red", "-"),
        ("Rank 3 Obstacle Relevance", "amber", "-"),
        ("Rank 2 GPS / Route", "navy", "-"),
        ("Rank 1 Background Info", "slate", "-"),
    ])
    save_all(fig, "fig09_decision_engine_priority")


def gen_fig10_speech_voice_coordination() -> None:
    fig, ax = new_canvas(7.16, 3.8, (0, 100), (0, 54), "Half-Duplex Voice Recognition & Single-Channel TTS Coordination")
    draw_box(ax, 3, 35, 22, 9.5, "Obstacle / Path / Mode\nSpeech Producers", "teal")
    draw_box(ax, 29, 35, 23, 9.5, "SpeechEventArbitrator", "Track Suppression + Grouping\nDrops Stale Session Alerts", "amber")
    draw_box(ax, 56, 35, 22, 9.5, "DefaultSpeechController", "PriorityQueue + 2.5s Dedup\nUtterance Watchdog Recovery", "purple")
    draw_box(ax, 81, 35, 16, 9.5, "Android TTS\n-> Earbud", "AudioPlayback\nonDone/Error", "purple")

    draw_box(ax, 3, 13, 25, 10, "VoiceControlButton\n(User Tap)", "Permission Check\nSingle Session ID Guard", "navy")
    draw_box(ax, 34, 13, 28, 10, "VoiceController\n(SpeechRecognizer)", "suspendNonCriticalSpeech()\nnotifyListeningActive(true)", "navy")
    draw_box(ax, 68, 13, 29, 10, "VoiceCommandRegistry\n& ScreenVoiceActions", "Deterministic Intent Match\nFinal-Result Once Guard", "slate")

    arrow(ax, (25, 39.7), (29, 39.7))
    arrow(ax, (52, 39.7), (56, 39.7))
    arrow(ax, (78, 39.7), (81, 39.7))
    arrow(ax, (28, 18), (34, 18))
    arrow(ax, (62, 18), (68, 18))
    arrow(ax, (48, 23), (65, 35), "Suspend/Resume Non-Critical", color="#CC2936", rad=-0.08, label_offset=(0, 1.5))
    arrow(ax, (67, 35), (50, 23), "Safety Bypass Cancels Mic", linestyle="--", color="#CC2936", rad=-0.08, label_offset=(12, -1.8))
    add_legend_bar(ax, items=[
        ("Speech Arbitration & TTS", "purple", "-"),
        ("ASR Microphone Lifecycle", "navy", "-"),
        ("Half-Duplex Mutex & Preemption", "red", "--"),
    ])
    save_all(fig, "fig10_speech_voice_coordination")


def gen_fig11_gps_navigation_pipeline() -> None:
    fig, ax = new_canvas(7.16, 3.3, (0, 100), (0, 48), "NAVIGATION Mode: Turn-by-Turn Outdoor Pedestrian GPS & Compass Pipeline")
    draw_box(ax, 3, 26, 20, 10, "DefaultLocationEngine &\nOrientationEngine", "Fused GPS Fix +\nRotation Vector Azimuth", "blue")
    draw_box(ax, 27, 26, 21, 10, "NominatimGeocoding", "Destination Query -> Lat/Lon\n(Async OkHttp Request)", "slate")
    draw_box(ax, 52, 26, 21, 10, "OsrmPedestrianRouting", "Foot-Profile Polyline &\nTurn Maneuver Steps", "navy")
    draw_box(ax, 77, 26, 20, 10, "GuidanceEngine &\nRelativeDirection", "Distance-to-Turn +\nBearing Delta -> TTS", "purple")

    draw_box(ax, 20, 9, 60, 8.5, "Safety Note: Vision-based obstacle avoidance remains independent/decoupled.", "GPS Navigation runs only when VisionMode.NAVIGATION is active; does not execute high-frequency TFLite models.", "amber")

    arrow(ax, (23, 31), (27, 31))
    arrow(ax, (48, 31), (52, 31))
    arrow(ax, (73, 31), (77, 31))
    arrow(ax, (13, 26), (87, 26), "Continuous GPS/Heading Updates", rad=0.14, label_offset=(0, -3.5))
    add_legend_bar(ax)
    save_all(fig, "fig11_gps_navigation_pipeline")


def gen_fig12_sos_emergency_workflow() -> None:
    fig, ax = new_canvas(7.16, 3.3, (0, 100), (0, 48), "SOS Mode: Countdown-Protected Emergency Alerting & Dispatch Workflow")
    draw_box(ax, 3, 26, 17, 10, "SOS Trigger", "Voice ('SOS') or\nLong Press / UI Button", "red")
    draw_box(ax, 23, 26, 22, 10, "3-Second Countdown", "Spoken Alert (IMMEDIATE_SAFETY)\nOne-Tap Cancel Guard", "amber")
    draw_box(ax, 48, 26, 22, 10, "Bounded GPS Fix", "LocationTimeout = 4000ms\nProceeds Even Without Fix", "blue")
    draw_box(ax, 73, 26, 24, 10, "SmsSender & Contact Repo", "Local EmergencyContactPrefs\nAutomated SMS + Confirmation", "red")

    draw_box(ax, 23, 9, 22, 8.5, "EmergencyState.Cancelled", "Halts Coroutine Job &\nResets State Safely", "slate", linestyle="--")

    arrow(ax, (20, 31), (23, 31))
    arrow(ax, (45, 31), (48, 31), "Elapsed")
    arrow(ax, (70, 31), (73, 31))
    arrow(ax, (34, 26), (34, 17.5), "User Cancel", linestyle="--", color="#475569")
    add_legend_bar(ax, items=[
        ("Critical Dispatch Path", "red", "-"),
        ("Accidental Trigger Guard", "amber", "-"),
        ("Abort / Cancellation", "slate", "--"),
    ])
    save_all(fig, "fig12_sos_emergency_workflow")


def gen_fig13_threading_memory_lifecycle() -> None:
    fig, ax = new_canvas(7.16, 3.8, (0, 100), (0, 54), "Threading Architecture, Buffer Ownership & Session-Generation Fencing")
    draw_group(ax, 3, 33, 29, 16.5, "Main / UI Thread (Non-Blocking)")
    draw_box(ax, 5, 35, 25, 9.5, "Compose CollectAsState()", "Reads Immutable Snapshots\nNever Blocks on TFLite / I/O", "navy")

    draw_group(ax, 35, 33, 31, 16.5, "Single-Thread Frame Analyzer")
    draw_box(ax, 37, 35, 27, 9.5, "VisionEye-FrameAnalyzer", "Sequential Execution Under Lock\nSessionGeneration Verification", "teal")

    draw_group(ax, 69, 33, 28, 16.5, "Async Init & Coroutine Pools")
    draw_box(ax, 71, 35, 24, 9.5, "Init Executors & Default", "TFLite Model Loading Off-UI\nOCR, GPS & SOS Coroutines", "blue")

    draw_group(ax, 3, 8, 94, 21, "Interpreter-Scoped Reusable Memory Pools (OD-5A / OD-5B)")
    draw_box(ax, 5.5, 10.5, 28, 13, "YOLOv8n / YOLO11n Buffers", "Cached Letterbox Bitmap (640x640)\nDirect NCHW Float32 ByteBuffer (4.69 MiB)\nReusable Output Array (2.69 / 0.32 MiB)", "amber", sub_fontsize=6.0)
    draw_box(ax, 36, 10.5, 28, 13, "DeepLabV3 ADE20K Buffers", "Cached Resize Bitmap (513x513)\nRGB Normalization LUT[256]\nDirect Logit Buffer (151.59 MiB)", "amber", sub_fontsize=6.0)
    draw_box(ax, 66.5, 10.5, 28, 13, "Deallocation & Recovery", "Released Synchronously on close()\nBounded Retry (Up to Session Guard)\nZero Camera Proxy Retention", "slate", sub_fontsize=6.0)

    arrow(ax, (37, 39.7), (30, 39.7), "StateFlow")
    arrow(ax, (71, 39.7), (64, 39.7), "Model Ready")
    arrow(ax, (50.5, 35), (19.5, 23.5), "synchronized(lock)")
    arrow(ax, (50.5, 35), (50, 23.5), "synchronized(lock)")
    arrow(ax, (83, 35), (80.5, 23.5), "Lifecycle Cleanup")
    add_legend_bar(ax)
    save_all(fig, "fig13_threading_memory_lifecycle")


def gen_fig14_accessibility_ui_flow() -> None:
    fig, ax = new_canvas(7.16, 3.6, (0, 100), (0, 52), "Accessibility-First UI Standards, TalkBack Semantics & Haptic Feedback")
    draw_box(ax, 3, 32, 29, 10.5, "WCAG AAA Contrast Palette", "#000000 Background | #FFD600 Yellow\n#00E5FF Cyan | #FF1744 SOS Red", "navy")
    draw_box(ax, 35.5, 32, 29, 10.5, "Large Touch Targets", "Home Mode Tiles >= 72dp Height\nAll Controls >= 48dp x 48dp", "teal")
    draw_box(ax, 68, 32, 29, 10.5, "TalkBack & LiveRegion", "Explicit contentDescription & Role\nSuppresses Raw Diagnostic Flooding", "purple")

    draw_box(ax, 3, 13, 29, 10.5, "AssistiveHapticPolicy", "Distinct Vibration: Mode Switch\nObstacle Escalation & Voice Cue", "amber")
    draw_box(ax, 35.5, 13, 29, 10.5, "Diagnostic Separation", "Normal Screen: Essential Actions\nCameraTestScreen: Dev Metrics", "slate")
    draw_box(ax, 68, 13, 29, 10.5, "Screen-Awake Lifecycle", "KeepScreenOn During Active Modes\nAuto-Release on Exit / Background", "red")

    arrow(ax, (32, 37.2), (35.5, 37.2))
    arrow(ax, (64.5, 37.2), (68, 37.2))
    arrow(ax, (17.5, 32), (17.5, 23.5))
    arrow(ax, (50, 32), (50, 23.5))
    arrow(ax, (82.5, 32), (82.5, 23.5))
    add_legend_bar(ax)
    save_all(fig, "fig14_accessibility_ui_flow")


def main() -> None:
    setup_ieee_rc()
    generators = [
        gen_fig01_system_architecture,
        gen_fig02_mode_state_machine,
        gen_fig03_camera_frame_scheduling,
        gen_fig04_navigate_obstacle_pipeline,
        gen_fig05_path_assistance_pipeline,
        gen_fig06_read_ocr_pipeline,
        gen_fig07_currency_pipeline,
        gen_fig08_people_recognition_pipeline,
        gen_fig09_decision_engine_priority,
        gen_fig10_speech_voice_coordination,
        gen_fig11_gps_navigation_pipeline,
        gen_fig12_sos_emergency_workflow,
        gen_fig13_threading_memory_lifecycle,
        gen_fig14_accessibility_ui_flow,
    ]
    for fn in generators:
        fn()
    print(f"Generated {len(generators)} IEEE vector diagrams (SVG/PDF/600DPI PNG) -> {OUT_DIR}")


if __name__ == "__main__":
    main()
