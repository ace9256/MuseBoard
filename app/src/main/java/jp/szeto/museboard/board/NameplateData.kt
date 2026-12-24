package jp.szeto.museboard.board

/**
 * Standby nameplate geometry: the pure width / overflow
 * decisions for the destination nameplate pill that straddles
 * the avatar disc's bottom edge on the standby screen.
 *
 * The plate is always exactly one line tall. Its width is
 * FIXED — sized once from the reference text (the plate
 * showing the standard reception label) plus a couple of
 * characters of headroom — so the plate never resizes when
 * the destination changes. A label too long for that width
 * marquee-scrolls inside the plate; it is never wrapped to
 * a second line and never silently clipped.
 */
object NameplatePolicy {

    /** The plate text is "宛先：" + the destination label;
     *  the reference text is the plate as it reads with the
     *  standard reception label selected. */
    const val REFERENCE_TEXT = "宛先：受付用"

    /** Extra full-width characters of headroom beyond
     *  [REFERENCE_TEXT] included in the fixed width. */
    const val EXTRA_CHARS = 2

    /** One full-width character, measured at the plate's own
     *  text size to price one extra character of width. */
    const val EXTRA_CHAR_SAMPLE = "用"

    /**
     * The plate's fixed width: the measured [referenceTextWidth]
     * plus [EXTRA_CHARS] extra characters at [extraCharWidth]
     * each, plus the horizontal padding on both sides, clamped
     * to the layout's [minW] / [maxW]. Independent of the label
     * currently shown, so the plate keeps one size for every
     * destination.
     */
    fun fixedWidth(
        referenceTextWidth: Float,
        extraCharWidth: Float,
        padH: Int,
        minW: Int,
        maxW: Int,
    ): Int =
        (referenceTextWidth + extraCharWidth * EXTRA_CHARS + padH * 2)
            .toInt().coerceIn(minW, maxW)

    /**
     * Whether text measured at [textWidth] overflows the inner
     * width of a plate [plateWidth] wide (padding on both
     * sides) and therefore has to marquee-scroll. Text that
     * exactly fills the inner width does not scroll.
     */
    fun overflows(textWidth: Float, padH: Int, plateWidth: Int): Boolean =
        textWidth + padH * 2 > plateWidth
}
