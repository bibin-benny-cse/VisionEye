package com.bibin.visioneye.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Semantic catalog of crisp vector icons rendered without emoji glyph inconsistency
 * or extra text-node TalkBack noise.
 */
enum class VisionIconType {
    OBSTACLE_DETECTION,
    READ_TEXT,
    IDENTIFY_MONEY,
    RECOGNIZE_PEOPLE,
    GPS_NAVIGATION,
    EMERGENCY_SOS,
    MICROPHONE,
    HELP,
    BACK,
    CHECK,
    ERROR,
    RETRY,
    SAFETY,
    HOME,
    MANAGE_PEOPLE,
    PHONE_CAMERA,
    USB_WEBCAM
}

/**
 * Renders a high-contrast geometric vector icon hidden from the accessibility tree by default
 * (decorative alongside meaningful button/card text).
 */
@Composable
fun VisionVectorIcon(
    type: VisionIconType,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 26.dp
) {
    Canvas(
        modifier = modifier
            .size(size)
            .clearAndSetSemantics {}
            .semantics { hideFromAccessibility() }
    ) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = (w * 0.10f).coerceAtLeast(2.2f)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (type) {
            VisionIconType.OBSTACLE_DETECTION -> {
                // Eye/radar shield: outer eye contour + alert pupil
                val eyePath = Path().apply {
                    moveTo(w * 0.10f, h * 0.50f)
                    quadraticTo(w * 0.50f, h * 0.14f, w * 0.90f, h * 0.50f)
                    quadraticTo(w * 0.50f, h * 0.86f, w * 0.10f, h * 0.50f)
                    close()
                }
                drawPath(eyePath, color = tint, style = stroke)
                drawCircle(color = tint, radius = w * 0.14f, center = Offset(w * 0.50f, h * 0.50f))
            }

            VisionIconType.READ_TEXT -> {
                // Document page with horizontal lines
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.18f, h * 0.12f),
                    size = Size(w * 0.64f, h * 0.76f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.32f, h * 0.34f), Offset(w * 0.68f, h * 0.34f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.32f, h * 0.50f), Offset(w * 0.68f, h * 0.50f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.32f, h * 0.66f), Offset(w * 0.56f, h * 0.66f), strokeWidth, StrokeCap.Round)
            }

            VisionIconType.IDENTIFY_MONEY -> {
                // Banknote frame + center currency circle
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.10f, h * 0.24f),
                    size = Size(w * 0.80f, h * 0.52f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke
                )
                drawCircle(
                    color = tint,
                    radius = w * 0.13f,
                    center = Offset(w * 0.50f, h * 0.50f),
                    style = stroke
                )
                drawCircle(color = tint, radius = strokeWidth * 0.55f, center = Offset(w * 0.24f, h * 0.50f))
                drawCircle(color = tint, radius = strokeWidth * 0.55f, center = Offset(w * 0.76f, h * 0.50f))
            }

            VisionIconType.RECOGNIZE_PEOPLE -> {
                // Head circle + shoulders arc
                drawCircle(
                    color = tint,
                    radius = w * 0.16f,
                    center = Offset(w * 0.50f, h * 0.31f),
                    style = stroke
                )
                val shoulders = Path().apply {
                    moveTo(w * 0.18f, h * 0.84f)
                    quadraticTo(w * 0.18f, h * 0.56f, w * 0.50f, h * 0.56f)
                    quadraticTo(w * 0.82f, h * 0.56f, w * 0.82f, h * 0.84f)
                }
                drawPath(shoulders, color = tint, style = stroke)
            }

            VisionIconType.MANAGE_PEOPLE -> {
                // Person plus silhouette
                drawCircle(
                    color = tint,
                    radius = w * 0.14f,
                    center = Offset(w * 0.40f, h * 0.32f),
                    style = stroke
                )
                val shoulders = Path().apply {
                    moveTo(w * 0.14f, h * 0.82f)
                    quadraticTo(w * 0.14f, h * 0.56f, w * 0.40f, h * 0.56f)
                    quadraticTo(w * 0.64f, h * 0.56f, w * 0.64f, h * 0.82f)
                }
                drawPath(shoulders, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.72f, h * 0.48f), Offset(w * 0.90f, h * 0.48f), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.81f, h * 0.39f), Offset(w * 0.81f, h * 0.57f), strokeWidth, StrokeCap.Round)
            }

            VisionIconType.GPS_NAVIGATION -> {
                // Directional navigation arrow / compass chevron
                val arrow = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    lineTo(w * 0.84f, h * 0.84f)
                    lineTo(w * 0.50f, h * 0.68f)
                    lineTo(w * 0.16f, h * 0.84f)
                    close()
                }
                drawPath(arrow, color = tint, style = stroke)
            }

            VisionIconType.EMERGENCY_SOS, VisionIconType.SAFETY -> {
                // Warning triangle with exclamation mark
                val triangle = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.88f, h * 0.84f)
                    lineTo(w * 0.12f, h * 0.84f)
                    close()
                }
                drawPath(triangle, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.38f), Offset(w * 0.50f, h * 0.59f), strokeWidth, StrokeCap.Round)
                drawCircle(color = tint, radius = strokeWidth * 0.6f, center = Offset(w * 0.50f, h * 0.72f))
            }

            VisionIconType.MICROPHONE -> {
                val headWidth = w * 0.36f
                val headHeight = h * 0.46f
                val headLeft = (w - headWidth) / 2f
                val headTop = h * 0.10f
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(headLeft, headTop),
                    size = Size(headWidth, headHeight),
                    cornerRadius = CornerRadius(headWidth / 2f, headWidth / 2f)
                )
                val cradleWidth = w * 0.62f
                val cradleHeight = h * 0.42f
                val cradleLeft = (w - cradleWidth) / 2f
                val cradleTop = headTop + headHeight * 0.22f
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(cradleLeft, cradleTop),
                    size = Size(cradleWidth, cradleHeight),
                    style = stroke
                )
                val stemTop = cradleTop + cradleHeight
                val stemBottom = h * 0.88f
                drawLine(tint, Offset(w * 0.50f, stemTop), Offset(w * 0.50f, stemBottom), strokeWidth, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.28f, stemBottom), Offset(w * 0.72f, stemBottom), strokeWidth, StrokeCap.Round)
            }

            VisionIconType.HELP -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.40f,
                    center = Offset(w * 0.50f, h * 0.50f),
                    style = stroke
                )
                val questionCurve = Path().apply {
                    moveTo(w * 0.39f, h * 0.38f)
                    quadraticTo(w * 0.39f, h * 0.26f, w * 0.51f, h * 0.26f)
                    quadraticTo(w * 0.62f, h * 0.26f, w * 0.62f, h * 0.38f)
                    quadraticTo(w * 0.62f, h * 0.48f, w * 0.50f, h * 0.52f)
                    lineTo(w * 0.50f, h * 0.60f)
                }
                drawPath(questionCurve, color = tint, style = stroke)
                drawCircle(color = tint, radius = strokeWidth * 0.6f, center = Offset(w * 0.50f, h * 0.72f))
            }

            VisionIconType.BACK -> {
                drawLine(tint, Offset(w * 0.78f, h * 0.50f), Offset(w * 0.24f, h * 0.50f), strokeWidth, StrokeCap.Round)
                val chevron = Path().apply {
                    moveTo(w * 0.48f, h * 0.24f)
                    lineTo(w * 0.22f, h * 0.50f)
                    lineTo(w * 0.48f, h * 0.76f)
                }
                drawPath(chevron, color = tint, style = stroke)
            }

            VisionIconType.CHECK -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.40f,
                    center = Offset(w * 0.50f, h * 0.50f),
                    style = stroke
                )
                val check = Path().apply {
                    moveTo(w * 0.31f, h * 0.52f)
                    lineTo(w * 0.45f, h * 0.66f)
                    lineTo(w * 0.70f, h * 0.37f)
                }
                drawPath(check, color = tint, style = stroke)
            }

            VisionIconType.ERROR -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.40f,
                    center = Offset(w * 0.50f, h * 0.50f),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.30f), Offset(w * 0.50f, h * 0.56f), strokeWidth, StrokeCap.Round)
                drawCircle(color = tint, radius = strokeWidth * 0.6f, center = Offset(w * 0.50f, h * 0.70f))
            }

            VisionIconType.RETRY -> {
                drawArc(
                    color = tint,
                    startAngle = 35f,
                    sweepAngle = 290f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.16f),
                    size = Size(w * 0.68f, h * 0.68f),
                    style = stroke
                )
                val arrow = Path().apply {
                    moveTo(w * 0.72f, h * 0.16f)
                    lineTo(w * 0.84f, h * 0.34f)
                    lineTo(w * 0.64f, h * 0.36f)
                }
                drawPath(arrow, color = tint, style = stroke)
            }

            VisionIconType.HOME -> {
                val roof = Path().apply {
                    moveTo(w * 0.14f, h * 0.50f)
                    lineTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.86f, h * 0.50f)
                }
                drawPath(roof, color = tint, style = stroke)
                val body = Path().apply {
                    moveTo(w * 0.24f, h * 0.44f)
                    lineTo(w * 0.24f, h * 0.84f)
                    lineTo(w * 0.76f, h * 0.84f)
                    lineTo(w * 0.76f, h * 0.44f)
                }
                drawPath(body, color = tint, style = stroke)
            }

            VisionIconType.PHONE_CAMERA -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.27f, h * 0.14f),
                    size = Size(w * 0.46f, h * 0.72f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke
                )
                drawCircle(
                    color = tint,
                    radius = w * 0.08f,
                    center = Offset(w * 0.50f, h * 0.34f),
                    style = stroke
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.42f, h * 0.74f),
                    end = Offset(w * 0.58f, h * 0.74f),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
            }

            VisionIconType.USB_WEBCAM -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.28f,
                    center = Offset(w * 0.50f, h * 0.42f),
                    style = stroke
                )
                drawCircle(
                    color = tint,
                    radius = w * 0.10f,
                    center = Offset(w * 0.50f, h * 0.42f),
                    style = stroke
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.50f, h * 0.70f),
                    end = Offset(w * 0.50f, h * 0.84f),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.26f, h * 0.84f),
                    end = Offset(w * 0.74f, h * 0.84f),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
            }
        }
    }
}
