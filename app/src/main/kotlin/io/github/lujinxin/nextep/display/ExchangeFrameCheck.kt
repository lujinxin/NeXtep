package io.github.lujinxin.nextep.display

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/** Short-lived samples of the two previews already used for the exchange.
 * Only reject a strong match to the departing app when the previews are distinct. */
internal class ExchangeFrameCheck private constructor(
    private val departing: IntArray,
    private val arriving: IntArray,
) {
    fun stillShowsDepartingApp(frame: Bitmap): Boolean {
        val actual = sample(frame)
        val oldError = difference(actual, departing)
        return oldError <= 8 && difference(actual, arriving) > oldError * 2 + 8
    }

    companion object {
        const val WIDTH = 24
        const val HEIGHT = 48

        fun create(previous: Bitmap, expected: Bitmap): ExchangeFrameCheck? {
            val old = sample(previous)
            val next = sample(expected)
            return if (difference(old, next) >= 16) ExchangeFrameCheck(old, next) else null
        }

        private fun sample(frame: Bitmap): IntArray {
            val small = Bitmap.createScaledBitmap(frame, WIDTH, HEIGHT, true)
            return try {
                IntArray(WIDTH * HEIGHT).also { small.getPixels(it, 0, WIDTH, 0, 0, WIDTH, HEIGHT) }
            } finally {
                if (small !== frame) small.recycle()
            }
        }

        // Mean absolute error per 8-bit colour channel.
        private fun difference(a: IntArray, b: IntArray): Int = a.indices.sumOf { i ->
            abs(Color.red(a[i]) - Color.red(b[i])) +
                abs(Color.green(a[i]) - Color.green(b[i])) +
                abs(Color.blue(a[i]) - Color.blue(b[i]))
        } / (a.size * 3)
    }
}
