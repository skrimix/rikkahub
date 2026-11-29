package me.rerere.ui.components

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfComposerTest {
    private val stripWidth = 200
    private val usablePageHeight = 1448
    private val minSlicePx = 160
    private val lightBg = 0xFFFFFFFF.toInt()
    private val darkBg = 0xFF121316.toInt()
    private val cardLight = 0xFFF2F3F7.toInt()
    private val cardDark = 0xFF1E2025.toInt()
    private val borderColor = 0xFF888A90.toInt()
    private val inkLight = 0xFF1A1B1E.toInt()
    private val inkDark = 0xFFE3E4E8.toInt()

    private fun fillRect(
        pixels: IntArray,
        height: Int,
        x0: Int,
        y0: Int,
        x1Exclusive: Int,
        y1Exclusive: Int,
        color: Int,
    ) {
        for (y in y0.coerceAtLeast(0) until y1Exclusive.coerceAtMost(height)) {
            val row = y * stripWidth
            for (x in x0.coerceAtLeast(0) until x1Exclusive.coerceAtMost(stripWidth)) {
                pixels[row + x] = color
            }
        }
    }

    private fun drawTextLine(
        pixels: IntArray,
        height: Int,
        yTop: Int,
        lineHeight: Int,
        ink: Int,
        xStart: Int = 24,
        xEnd: Int = stripWidth - 24,
    ) {
        for (y in yTop until (yTop + lineHeight).coerceAtMost(height)) {
            val row = y * stripWidth
            for (x in xStart until xEnd) {
                // Simulate alternating glyph stems and spaces (>= 30 transitions across row)
                if ((x - xStart) % 5 < 3) {
                    pixels[row + x] = ink
                }
            }
        }
    }

    @Test
    fun `prefers pure background gap between chat cards over splitting lower card`() {
        val stripTopY = 800
        val stripHeight = 648 // maxBreakY = 1448
        val pixels = IntArray(stripWidth * stripHeight) { lightBg }

        // Card 1: local rows 0..320 (y = 800..1120)
        fillRect(pixels, stripHeight, 16, 0, stripWidth - 16, 320, cardLight)
        drawTextLine(pixels, stripHeight, 280, 20, inkLight)

        // Pure background gap between Card 1 and Card 2: local rows 320..352 (y = 1120..1152)

        // Card 2 straddles maxBreakY: local rows 352..648 (y = 1152..1448)
        fillRect(pixels, stripHeight, 16, 352, stripWidth - 16, stripHeight, cardLight)
        for (lineTop in 370 until stripHeight step 28) {
            drawTextLine(pixels, stripHeight, lineTop, 18, inkLight)
        }

        val breakY = findPdfPageBreakY(
            pixels = pixels,
            stripWidth = stripWidth,
            stripHeight = stripHeight,
            stripTopY = stripTopY,
            sliceStartY = 0,
            usablePageHeightPx = usablePageHeight,
            backgroundColorArgb = lightBg,
            noBreakRanges = emptyList(),
            minSlicePx = minSlicePx,
        )

        assertTrue("Expected break inside pure-bg gap 1120..1152, got $breakY", breakY in 1120..1152)
    }

    @Test
    fun `respects noBreakRanges to avoid orphaning model header at bottom of page`() {
        val stripTopY = 800
        val stripHeight = 648 // maxBreakY = 1448
        val pixels = IntArray(stripWidth * stripHeight) { darkBg }

        // User bubble: y = 800..1180 (local 0..380)
        fillRect(pixels, stripHeight, 30, 0, stripWidth - 16, 380, cardDark)
        drawTextLine(pixels, stripHeight, 340, 18, inkDark, xStart = 42)

        // Gap before assistant model header: y = 1180..1212 (local 380..412)

        // Assistant model icon + name header: y = 1212..1268 (local 412..468)
        drawTextLine(pixels, stripHeight, 420, 36, inkDark, xStart = 16, xEnd = 120)

        // Pure-bg gap between model header and assistant bubble: y = 1268..1300 (local 468..500)
        // Protected by pdfKeepWithNext noBreakRange covering 1212..1360!

        // Assistant bubble starts at y = 1300 (local 500..648)
        fillRect(pixels, stripHeight, 16, 500, stripWidth - 16, stripHeight, cardDark)
        drawTextLine(pixels, stripHeight, 520, 18, inkDark)
        drawTextLine(pixels, stripHeight, 560, 18, inkDark)

        val breakY = findPdfPageBreakY(
            pixels = pixels,
            stripWidth = stripWidth,
            stripHeight = stripHeight,
            stripTopY = stripTopY,
            sliceStartY = 0,
            usablePageHeightPx = usablePageHeight,
            backgroundColorArgb = darkBg,
            noBreakRanges = listOf(1212..1360),
            minSlicePx = minSlicePx,
        )

        assertTrue(
            "Expected break BEFORE model header in 1180..1212 (not orphaned after header), got $breakY",
            breakY in 1180..1211,
        )
    }

    @Test
    fun `breaks cleanly between lines inside tall bordered code block without cutting glyphs or horizontal rule`() {
        val stripTopY = 800
        val stripHeight = 648 // maxBreakY = 1448
        val pixels = IntArray(stripWidth * stripHeight) { darkBg }

        // Tall bordered code block covers the entire strip (local 0..648)
        fillRect(pixels, stripHeight, 16, 0, stripWidth - 16, stripHeight, cardDark)
        // Left & right 2px vertical borders
        fillRect(pixels, stripHeight, 16, 0, 18, stripHeight, borderColor)
        fillRect(pixels, stripHeight, stripWidth - 18, 0, stripWidth - 16, stripHeight, borderColor)

        // Fill lines of code every 26px (18px glyph height + 8px line gap), plus a 20px paragraph gap at local 560..580
        var r = 10
        val glyphRows = HashSet<Int>()
        while (r < stripHeight) {
            if (r == 582) {
                // Extend the preceding 8px gap (574..582) by +14px -> 22px paragraph gap at local 574..596 (y = 1374..1396)
                r += 14
            }
            val end = (r + 18).coerceAtMost(stripHeight)
            drawTextLine(pixels, stripHeight, r, end - r, inkDark, xStart = 28, xEnd = stripWidth - 28)
            for (gr in r until end) glyphRows.add(stripTopY + gr)
            r += 26
        }

        // Also draw a solid horizontal divider inside a gap at local 614..616 to ensure we don't slice on a horizontal line
        fillRect(pixels, stripHeight, 24, 614, stripWidth - 24, 616, borderColor)
        glyphRows.add(stripTopY + 614)
        glyphRows.add(stripTopY + 615)

        val breakY = findPdfPageBreakY(
            pixels = pixels,
            stripWidth = stripWidth,
            stripHeight = stripHeight,
            stripTopY = stripTopY,
            sliceStartY = 0,
            usablePageHeightPx = usablePageHeight,
            backgroundColorArgb = darkBg,
            noBreakRanges = emptyList(),
            minSlicePx = minSlicePx,
        )!!

        assertTrue("Break $breakY must not land on any glyph or divider row", breakY !in glyphRows)
        // Should prefer the 22px paragraph gap at y = 1374..1396 over narrower 8px line gaps below it
        assertTrue("Expected break inside paragraph gap 1375..1395, got $breakY", breakY in 1375..1395)
    }

    @Test
    fun `breaks above tall inline image straddling bottom of page`() {
        val stripTopY = 600
        val stripHeight = 848 // maxBreakY = 1448
        val pixels = IntArray(stripWidth * stripHeight) { lightBg }

        // Paragraph above image: local 0..180 (y = 600..780)
        for (lineTop in 20 until 170 step 28) {
            drawTextLine(pixels, stripHeight, lineTop, 18, inkLight)
        }

        // Pure background gap right above image: local 180..210 (y = 780..810)

        // Rich photo/chart straddling the rest of the page: local 210..848 (y = 810..1448)
        for (y in 210 until stripHeight) {
            val row = y * stripWidth
            for (x in 20 until stripWidth - 20) {
                pixels[row + x] = 0xFF000000.toInt() or (((x * 17 + y * 31) and 0xFF) shl 16) or (((x * 9 + y * 13) and 0xFF) shl 8) or ((x + y) and 0xFF)
            }
        }

        val breakY = findPdfPageBreakY(
            pixels = pixels,
            stripWidth = stripWidth,
            stripHeight = stripHeight,
            stripTopY = stripTopY,
            sliceStartY = 0,
            usablePageHeightPx = usablePageHeight,
            backgroundColorArgb = lightBg,
            noBreakRanges = emptyList(),
            minSlicePx = minSlicePx,
        )

        assertTrue("Expected break cleanly above image in 780..810, got $breakY", breakY in 780..810)
    }

    @Test
    fun `defers to next page when continuing on partial page and opening header cannot fit`() {
        val stripTopY = 0
        val stripHeight = 200 // Only 200px left on partial page
        val pixels = IntArray(stripWidth * stripHeight) { lightBg }
        drawTextLine(pixels, stripHeight, 16, 36, inkLight)
        fillRect(pixels, stripHeight, 16, 70, stripWidth - 16, stripHeight, cardLight)
        for (lineTop in 80 until stripHeight step 24) {
            drawTextLine(pixels, stripHeight, lineTop, 18, inkLight)
        }

        val breakY = findPdfPageBreakY(
            pixels = pixels,
            stripWidth = stripWidth,
            stripHeight = stripHeight,
            stripTopY = stripTopY,
            sliceStartY = 0,
            usablePageHeightPx = usablePageHeight,
            backgroundColorArgb = lightBg,
            noBreakRanges = listOf(0..220),
            minSlicePx = minSlicePx,
            canDeferToNextPage = true,
        )

        assertNull("Expected null so caller starts new chunk on a fresh page", breakY)
    }
}
