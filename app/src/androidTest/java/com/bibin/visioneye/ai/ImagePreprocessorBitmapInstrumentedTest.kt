package com.bibin.visioneye.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Android instrumented tests comparing single-pass [ImagePreprocessor.rotateAndLetterbox]
 * against the legacy two-step [ImagePreprocessor.rotateBitmap] + [ImagePreprocessor.letterbox] path,
 * verifying destination bitmap reuse, source immutability, padding cleanup, and rotations.
 */
class ImagePreprocessorBitmapInstrumentedTest {

    @Test
    fun singlePassRotateAndLetterbox_matchesLegacyTwoStepAcrossStandardRotations() {
        val targetSize = 64
        val reusableBitmap = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val reusableCanvas = Canvas(reusableBitmap)
        val reusableMatrix = Matrix()
        val reusableBounds = RectF()

        // Asymmetric non-square source image with distinct quadrants to catch mirroring or axis swaps
        val srcW = 32
        val srcH = 16
        val source = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                val c = when {
                    x < srcW / 2 && y < srcH / 2 -> Color.rgb(220, 40, 40)
                    x >= srcW / 2 && y < srcH / 2 -> Color.rgb(40, 220, 40)
                    x < srcW / 2 && y >= srcH / 2 -> Color.rgb(40, 40, 220)
                    else -> Color.rgb(240, 220, 40)
                }
                source.setPixel(x, y, c)
            }
        }

        val rotations = listOf(0, 90, 180, 270)
        for (deg in rotations) {
            val legacyRotated = ImagePreprocessor.rotateBitmap(source, deg)
            val (legacyBoxed, legacyTransform) = ImagePreprocessor.letterbox(
                uprightBitmap = legacyRotated,
                targetWidth = targetSize,
                targetHeight = targetSize
            )

            val (singleBoxed, singleTransform) = ImagePreprocessor.rotateAndLetterbox(
                source = source,
                orientationDegrees = deg,
                targetWidth = targetSize,
                targetHeight = targetSize,
                reusableBitmap = reusableBitmap,
                reusableCanvas = reusableCanvas,
                reusableMatrix = reusableMatrix,
                reusableBoundsRect = reusableBounds
            )

            assertSame(reusableBitmap, singleBoxed)
            assertFalse(source.isRecycled)
            assertEquals(legacyTransform, singleTransform)

            var maxChannelDiff = 0
            for (y in 0 until targetSize) {
                for (x in 0 until targetSize) {
                    val expected = legacyBoxed.getPixel(x, y)
                    val actual = singleBoxed.getPixel(x, y)
                    val dR = abs(Color.red(expected) - Color.red(actual))
                    val dG = abs(Color.green(expected) - Color.green(actual))
                    val dB = abs(Color.blue(expected) - Color.blue(actual))
                    val maxD = maxOf(dR, dG, dB)
                    if (maxD > maxChannelDiff) maxChannelDiff = maxD
                }
            }
            // Orthogonal integer rotations + identical Canvas draw semantics should match tightly
            assertTrue("Rotation $deg channel delta exceeded tolerance: $maxChannelDiff", maxChannelDiff <= 2)

            if (legacyRotated !== source) legacyRotated.recycle()
            legacyBoxed.recycle()
        }

        source.recycle()
        reusableBitmap.recycle()
    }

    @Test
    fun rotateAndLetterbox_clearsStaleRegionsWhenOrientationOrAspectChanges() {
        val targetSize = 64
        val reusableBitmap = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val reusableCanvas = Canvas(reusableBitmap)
        val reusableMatrix = Matrix()

        // First frame: wide 32x16 landscape filled with solid bright green -> fills full width 0..64, Y in 16..48
        val wideGreen = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GREEN)
        }
        ImagePreprocessor.rotateAndLetterbox(
            source = wideGreen,
            orientationDegrees = 0,
            targetWidth = targetSize,
            targetHeight = targetSize,
            reusableBitmap = reusableBitmap,
            reusableCanvas = reusableCanvas,
            reusableMatrix = reusableMatrix
        )
        wideGreen.recycle()

        // Second frame: narrow portrait (32x16 rotated 90 deg -> 16x32) blue -> occupies X in 16..48, left/right 0..16 & 48..64 must be YOLO gray (114, 114, 114)!
        val tallBlueSource = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }
        val (out, _) = ImagePreprocessor.rotateAndLetterbox(
            source = tallBlueSource,
            orientationDegrees = 90,
            targetWidth = targetSize,
            targetHeight = targetSize,
            reusableBitmap = reusableBitmap,
            reusableCanvas = reusableCanvas,
            reusableMatrix = reusableMatrix
        )
        tallBlueSource.recycle()

        val expectedPadColor = Color.rgb(114, 114, 114)
        // Region (x=4, y=32) previously held bright green from frame 1; must now be neutral gray
        assertEquals(expectedPadColor, out.getPixel(4, 32))
        // Region (x=60, y=32) previously held bright green from frame 1; must now be neutral gray
        assertEquals(expectedPadColor, out.getPixel(60, 32))
        // Center pixel (32, 32) must now be solid blue
        assertEquals(Color.BLUE, out.getPixel(32, 32))

        reusableBitmap.recycle()
    }
}
