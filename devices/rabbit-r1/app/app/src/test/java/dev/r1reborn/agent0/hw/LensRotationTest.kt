package dev.r1reborn.agent0.hw

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class LensRotationTest {
    /** Where a view puts the point ([x], [y]) from its middle: scaled first, then turned (View's matrix). */
    private fun shown(x: Int, y: Int, degrees: Float, scaleX: Float): Pair<Int, Int> {
        val r = Math.toRadians(degrees.toDouble())
        val sx = x * scaleX
        return (sx * cos(r) - y * sin(r)).roundToInt() to (sx * sin(r) + y * cos(r)).roundToInt()
    }

    @Test
    fun facingOutThePreviewIsShownAsItIs() {
        assertEquals(0f, LensRotation.previewDegrees(Lens.OUT))
        assertEquals(1f, LensRotation.previewScaleX(Lens.OUT))
        assertEquals(3 to 2, shown(3, 2, LensRotation.previewDegrees(Lens.OUT), LensRotation.previewScaleX(Lens.OUT)))
    }

    @Test
    fun facingTheUserThePreviewIsAMirror() {
        assertEquals(180f, LensRotation.previewDegrees(Lens.SELF))
        assertEquals(-1f, LensRotation.previewScaleX(Lens.SELF))
        // Exactly the 180-degree turn alone with left and right swapped.
        for ((x, y) in listOf(3 to 2, -5 to 7, 0 to -4, 9 to 0)) {
            val turnedOnly = shown(x, y, 180f, 1f)
            val mirrored = shown(x, y, LensRotation.previewDegrees(Lens.SELF), LensRotation.previewScaleX(Lens.SELF))
            assertEquals(-turnedOnly.first to turnedOnly.second, mirrored)
        }
    }

    @Test
    fun savedPicturesAreOnlyTurned() {
        // Photos and clips get the output rotation and nothing else: not mirrored, text stays readable.
        assertEquals(0, LensRotation.targetRotation(0, Lens.OUT))
        assertEquals(2, LensRotation.targetRotation(0, Lens.SELF))
        assertEquals(1, LensRotation.targetRotation(3, Lens.SELF))
    }
}
