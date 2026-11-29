package me.rerere.ui.components

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

private const val A4_WIDTH_PT = 595
private const val A4_HEIGHT_PT = 842
private const val PDF_RENDER_DENSITY = 2f
private const val COLOR_TOLERANCE = 12
private const val MAX_CONTAINER_TRANSITIONS = 8
private const val MIN_PURE_BG_BAND_PX = 8
private const val MIN_LINE_GAP_BAND_PX = 4
private const val PARAGRAPH_GAP_PX = 14
private const val PARAGRAPH_PREFER_WINDOW_PX = 72
private const val MIN_SLICE_DP = 80

/**
 * Collects layout metadata during PDF composition so pagination can match the active theme
 * background and avoid breaking immediately after section/message headers.
 */
class PdfPageSliceCollector {
    private val keyedNoBreakRanges = LinkedHashMap<Any, IntRange>()
    internal var surfaceColorArgb: Int = android.graphics.Color.WHITE

    fun setSurfaceColor(colorArgb: Int) {
        surfaceColorArgb = colorArgb
    }

    fun setNoBreakRange(key: Any, range: IntRange) {
        if (range.isEmpty()) {
            keyedNoBreakRanges.remove(key)
        } else {
            keyedNoBreakRanges[key] = range
        }
    }

    internal fun snapshotNoBreakRanges(): List<IntRange> = keyedNoBreakRanges.values.toList()
}

/**
 * Marks a composable header so PDF pagination avoids placing a page break inside it or within
 * [keepWithNext] below its bottom edge (keeping headers attached to their following content).
 */
fun Modifier.pdfKeepWithNext(
    collector: PdfPageSliceCollector?,
    key: Any,
    keepWithNext: Dp = 48.dp,
): Modifier {
    if (collector == null) return this
    return this.onGloballyPositioned { coordinates ->
        if (!coordinates.isAttached) return@onGloballyPositioned
        val top = coordinates.positionInRoot().y.roundToInt()
        val bottom = top + coordinates.size.height
        // PDF renders at 2x density; scale keepWithNext conservatively if density differs
        val extraPx = (keepWithNext.value * PDF_RENDER_DENSITY).roundToInt()
        collector.setNoBreakRange(key, top..(bottom + extraPx))
    }
}

/**
 * Renders one or more Composable chunks into a paginated A4 vector [PdfDocument], selecting
 * page breaks in clean inter-message or inter-line whitespace so text and media are not cut
 * mid-line across pages.
 */
class PdfComposer {
    suspend fun composablesToPdf(
        activity: Activity,
        outputStream: OutputStream,
        width: Dp = 540.dp,
        verticalMargin: Dp = 20.dp,
        chunkGap: Dp = 16.dp,
        fontScale: Float = 1f,
        chunks: List<@Composable (PdfPageSliceCollector) -> Unit>,
    ) {
        val renderDensity = Density(density = PDF_RENDER_DENSITY, fontScale = fontScale)
        val widthPx = (width.value * renderDensity.density).roundToInt().coerceAtLeast(1)
        val ptPerPx = A4_WIDTH_PT.toFloat() / widthPx.toFloat()
        val marginPx = (verticalMargin.value * renderDensity.density).roundToInt().coerceAtLeast(0)
        val chunkGapPx = (chunkGap.value * renderDensity.density).roundToInt().coerceAtLeast(0)
        val totalPageHeightPx = (A4_HEIGHT_PT / ptPerPx).roundToInt()
        val usablePageHeightPx = (totalPageHeightPx - marginPx * 2).coerceAtLeast(200)
        val minSlicePx = (MIN_SLICE_DP * renderDensity.density).roundToInt()

        val stripWidth = (widthPx / 2).coerceAtLeast(1)
        val stripScaleX = stripWidth.toFloat() / widthPx.toFloat()
        val maxStripHeight = (usablePageHeightPx * 0.70f).roundToInt().coerceAtLeast(120)

        val pdfDocument = PdfDocument()
        var stripBitmap: Bitmap? = null
        var stripPixels: IntArray? = null

        var pageNumber = 0
        var currentPage: PdfDocument.Page? = null
        var usedOnPagePx = 0
        var lastSurfaceColor = android.graphics.Color.WHITE

        fun ensurePage(surfaceColor: Int): PdfDocument.Page {
            currentPage?.let { return it }
            pageNumber += 1
            val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, pageNumber).create()
            val page = pdfDocument.startPage(pageInfo)
            page.canvas.drawColor(surfaceColor)
            currentPage = page
            usedOnPagePx = 0
            return page
        }

        fun finishCurrentPage() {
            currentPage?.let { pdfDocument.finishPage(it) }
            currentPage = null
            usedOnPagePx = 0
        }

        try {
            for ((chunkIndex, chunkContent) in chunks.withIndex()) {
                if (chunkIndex > 0 && currentPage != null) {
                    if (usedOnPagePx + chunkGapPx + minSlicePx > usablePageHeightPx) {
                        finishCurrentPage()
                    } else {
                        usedOnPagePx += chunkGapPx
                    }
                }

                withContext(Dispatchers.Main) {
                    val collector = PdfPageSliceCollector()
                    val decorView = activity.window.decorView as ViewGroup
                    val container = FrameLayout(activity).apply {
                        layoutParams = ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
                        visibility = View.INVISIBLE
                    }
                    val composeView = ComposeView(activity).apply {
                        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                        setContent {
                            CompositionLocalProvider(
                                LocalExportContext provides true,
                                LocalDensity provides renderDensity,
                            ) {
                                chunkContent(collector)
                            }
                        }
                    }
                    container.addView(composeView)
                    decorView.addView(container)

                    try {
                        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
                        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

                        withFrameNanos { }
                        container.measure(widthSpec, heightSpec)
                        container.layout(0, 0, container.measuredWidth, container.measuredHeight)

                        // Allow async images, syntax highlighting, and LaTeX blocks to settle
                        delay(150)
                        withFrameNanos { }

                        container.measure(widthSpec, heightSpec)
                        val actualWidth = container.measuredWidth
                        val actualHeight = container.measuredHeight
                        container.layout(0, 0, actualWidth, actualHeight)

                        if (actualHeight <= 0) return@withContext

                        lastSurfaceColor = collector.surfaceColorArgb
                        val noBreakRanges = collector.snapshotNoBreakRanges()

                        var sliceStartY = 0
                        while (sliceStartY < actualHeight) {
                            val remainingPx = usablePageHeightPx - usedOnPagePx
                            if (actualHeight - sliceStartY <= remainingPx) {
                                val sliceHeightPx = actualHeight - sliceStartY
                                val page = ensurePage(lastSurfaceColor)
                                drawSliceToPdfPage(
                                    page = page,
                                    composeView = composeView,
                                    ptPerPx = ptPerPx,
                                    widthPx = widthPx,
                                    yOffsetPx = marginPx + usedOnPagePx,
                                    sliceStartY = sliceStartY,
                                    sliceEndY = actualHeight,
                                )
                                usedOnPagePx += sliceHeightPx
                                sliceStartY = actualHeight
                            } else {
                                val maxBreakY = sliceStartY + remainingPx
                                val stripTopY = maxOf(sliceStartY, maxBreakY - maxStripHeight)
                                val stripHeight = maxBreakY - stripTopY

                                if (stripHeight < MIN_LINE_GAP_BAND_PX) {
                                    if (usedOnPagePx > 0) {
                                        finishCurrentPage()
                                        continue
                                    }
                                }

                                val bmp = stripBitmap?.takeIf { it.height >= stripHeight }
                                    ?: Bitmap.createBitmap(
                                        stripWidth,
                                        maxOf(stripHeight, maxStripHeight),
                                        Bitmap.Config.ARGB_8888
                                    )
                                        .also {
                                            stripBitmap?.recycle()
                                            stripBitmap = it
                                        }
                                val pixels = stripPixels?.takeIf { it.size >= stripWidth * stripHeight }
                                    ?: IntArray(stripWidth * bmp.height).also { stripPixels = it }

                                renderStripBitmap(
                                    bitmap = bmp,
                                    composeView = composeView,
                                    surfaceColor = lastSurfaceColor,
                                    scaleX = stripScaleX,
                                    stripWidth = stripWidth,
                                    stripTopY = stripTopY,
                                    stripHeight = stripHeight,
                                )
                                bmp.getPixels(pixels, 0, stripWidth, 0, 0, stripWidth, stripHeight)

                                val breakY = findPdfPageBreakY(
                                    pixels = pixels,
                                    stripWidth = stripWidth,
                                    stripHeight = stripHeight,
                                    stripTopY = stripTopY,
                                    sliceStartY = sliceStartY,
                                    usablePageHeightPx = usablePageHeightPx,
                                    backgroundColorArgb = lastSurfaceColor,
                                    noBreakRanges = noBreakRanges,
                                    minSlicePx = minSlicePx,
                                    canDeferToNextPage = usedOnPagePx > 0,
                                )

                                if (breakY == null || breakY <= sliceStartY) {
                                    if (usedOnPagePx > 0) {
                                        finishCurrentPage()
                                        continue
                                    }
                                    // Fresh page fallback: advance by full usablePageHeightPx
                                    val forcedEnd = maxBreakY.coerceAtMost(actualHeight)
                                    val page = ensurePage(lastSurfaceColor)
                                    drawSliceToPdfPage(
                                        page = page,
                                        composeView = composeView,
                                        ptPerPx = ptPerPx,
                                        widthPx = widthPx,
                                        yOffsetPx = marginPx,
                                        sliceStartY = sliceStartY,
                                        sliceEndY = forcedEnd,
                                    )
                                    finishCurrentPage()
                                    sliceStartY = forcedEnd
                                } else {
                                    val page = ensurePage(lastSurfaceColor)
                                    drawSliceToPdfPage(
                                        page = page,
                                        composeView = composeView,
                                        ptPerPx = ptPerPx,
                                        widthPx = widthPx,
                                        yOffsetPx = marginPx + usedOnPagePx,
                                        sliceStartY = sliceStartY,
                                        sliceEndY = breakY,
                                    )
                                    finishCurrentPage()
                                    sliceStartY = breakY
                                }
                            }
                        }
                    } finally {
                        if (container.parent != null) {
                            decorView.removeView(container)
                        }
                    }
                }
            }

            if (pageNumber == 0) {
                ensurePage(lastSurfaceColor)
            }
            finishCurrentPage()

            withContext(Dispatchers.IO) {
                pdfDocument.writeTo(outputStream)
            }
        } finally {
            stripBitmap?.recycle()
            pdfDocument.close()
        }
    }
}

private fun drawSliceToPdfPage(
    page: PdfDocument.Page,
    composeView: View,
    ptPerPx: Float,
    widthPx: Int,
    yOffsetPx: Int,
    sliceStartY: Int,
    sliceEndY: Int,
) {
    val sliceHeightPx = sliceEndY - sliceStartY
    if (sliceHeightPx <= 0) return
    val canvas = page.canvas
    val saveCount = canvas.save()
    try {
        canvas.scale(ptPerPx, ptPerPx)
        canvas.translate(0f, yOffsetPx.toFloat())
        canvas.clipRect(0, 0, widthPx, sliceHeightPx)
        canvas.translate(0f, -sliceStartY.toFloat())
        composeView.draw(canvas)
    } finally {
        canvas.restoreToCount(saveCount)
    }
}

private fun renderStripBitmap(
    bitmap: Bitmap,
    composeView: View,
    surfaceColor: Int,
    scaleX: Float,
    stripWidth: Int,
    stripTopY: Int,
    stripHeight: Int,
) {
    val canvas = Canvas(bitmap)
    val saveCount = canvas.save()
    try {
        canvas.clipRect(0, 0, stripWidth, stripHeight)
        canvas.drawColor(surfaceColor)
        canvas.scale(scaleX, 1f)
        canvas.translate(0f, -stripTopY.toFloat())
        composeView.draw(canvas)
    } finally {
        canvas.restoreToCount(saveCount)
    }
}

internal data class PdfGapBand(
    val startY: Int,
    val endYExclusive: Int,
) {
    val height: Int get() = endYExclusive - startY

    fun clippedTo(minY: Int, maxYExclusive: Int): PdfGapBand? {
        val s = maxOf(startY, minY)
        val e = minOf(endYExclusive, maxYExclusive)
        return if (e > s) PdfGapBand(s, e) else null
    }

    val midY: Int get() = startY + (endYExclusive - startY) / 2
}

/**
 * Chooses the cleanest `y` coordinate in `(sliceStartY, stripTopY + stripHeight]` for a PDF page
 * break, or returns `null` when [canDeferToNextPage] is true and no clean break fits in the
 * remaining space of a partially-used page.
 */
internal fun findPdfPageBreakY(
    pixels: IntArray,
    stripWidth: Int,
    stripHeight: Int,
    stripTopY: Int,
    sliceStartY: Int,
    usablePageHeightPx: Int,
    backgroundColorArgb: Int,
    noBreakRanges: Collection<IntRange>,
    minSlicePx: Int,
    canDeferToNextPage: Boolean = false,
): Int? {
    if (stripWidth <= 0 || stripHeight <= 0) return null
    val maxBreakY = stripTopY + stripHeight
    val hardMinY = maxOf(stripTopY, sliceStartY + minSlicePx)
    if (hardMinY >= maxBreakY) {
        return if (canDeferToNextPage) null else maxBreakY
    }

    val transitions = IntArray(stripHeight)
    val verticalChanges = IntArray(stripHeight)
    val nonBgPixels = IntArray(stripHeight)
    val inNoBreak = BooleanArray(stripHeight)

    for (r in 0 until stripHeight) {
        val y = stripTopY + r
        inNoBreak[r] = noBreakRanges.any { y in it }
        val rowOffset = r * stripWidth
        val prevRowOffset = (r - 1) * stripWidth

        var rowTransitions = 0
        var rowNonBg = 0
        var rowVertChanges = 0

        for (x in 0 until stripWidth) {
            val c = pixels[rowOffset + x]
            if (rgbManhattan(c, backgroundColorArgb) > COLOR_TOLERANCE) {
                rowNonBg++
            }
            if (x > 0 && rgbManhattan(c, pixels[rowOffset + x - 1]) > COLOR_TOLERANCE) {
                rowTransitions++
            }
            if (r > 0 && rgbManhattan(c, pixels[prevRowOffset + x]) > COLOR_TOLERANCE) {
                rowVertChanges++
            }
        }

        transitions[r] = rowTransitions
        nonBgPixels[r] = rowNonBg
        verticalChanges[r] = rowVertChanges
    }

    val pureBgBands = collectBands(stripHeight, stripTopY) { r ->
        !inNoBreak[r] &&
            nonBgPixels[r] == 0 &&
            transitions[r] == 0 &&
            (r == 0 || verticalChanges[r] == 0)
    }

    val cleanLineBands = collectBands(stripHeight, stripTopY) { r ->
        !inNoBreak[r] &&
            transitions[r] <= MAX_CONTAINER_TRANSITIONS &&
            (r == 0 || verticalChanges[r] <= MAX_CONTAINER_TRANSITIONS)
    }

    // Tier 1: Pure background gap (between messages / top-level blocks) in the lower 40% of the page
    val tier1MinY = maxOf(hardMinY, maxBreakY - (usablePageHeightPx * 0.40f).roundToInt())
    pickLastBand(pureBgBands, tier1MinY, maxBreakY, MIN_PURE_BG_BAND_PX)?.let { band ->
        return band.midY
    }

    // Tier 2: Clean inter-line / inter-paragraph whitespace inside a long message/card/codeblock
    val nearBottomMinY = maxOf(hardMinY, maxBreakY - (usablePageHeightPx * 0.14f).roundToInt())
    val nearBottomLineBands = cleanLineBands.mapNotNull { band ->
        band.clippedTo(nearBottomMinY, maxBreakY)?.takeIf { it.height >= MIN_LINE_GAP_BAND_PX }
    }
    if (nearBottomLineBands.isNotEmpty()) {
        val lowest = nearBottomLineBands.last()
        val paragraphCandidate = nearBottomLineBands.lastOrNull {
            it.height >= PARAGRAPH_GAP_PX && (lowest.midY - it.midY) <= PARAGRAPH_PREFER_WINDOW_PX
        }
        return (paragraphCandidate ?: lowest).midY
    }

    // Tier 3: Tall atomic block (image / chart / display math) straddling maxBreakY — search up to hardMinY
    pickLastBand(pureBgBands, hardMinY, maxBreakY, MIN_PURE_BG_BAND_PX)?.let { band ->
        return band.midY
    }
    pickLastBand(cleanLineBands, hardMinY, maxBreakY, MIN_LINE_GAP_BAND_PX)?.let { band ->
        return band.midY
    }

    // If continuing on a partially-used page and nothing clean fits, start fresh on the next page
    if (canDeferToNextPage) {
        return null
    }

    // Tier 4: Fallback — minimum visual activity row outside noBreakRanges
    val fallbackMinY = maxOf(hardMinY, maxBreakY - (usablePageHeightPx * 0.20f).roundToInt())
    var bestY = -1
    var bestScore = Int.MAX_VALUE
    for (y in (maxBreakY - 1) downTo fallbackMinY) {
        val r = y - stripTopY
        if (inNoBreak[r]) continue
        val score = transitions[r] * 2 + verticalChanges[r]
        if (score < bestScore) {
            bestScore = score
            bestY = y
            if (score == 0) break
        }
    }
    return if (bestY >= hardMinY) bestY else maxBreakY
}

private inline fun collectBands(
    stripHeight: Int,
    stripTopY: Int,
    predicate: (row: Int) -> Boolean,
): List<PdfGapBand> {
    val bands = ArrayList<PdfGapBand>()
    var runStart = -1
    for (r in 0 until stripHeight) {
        if (predicate(r)) {
            if (runStart < 0) runStart = r
        } else if (runStart >= 0) {
            bands.add(PdfGapBand(stripTopY + runStart, stripTopY + r))
            runStart = -1
        }
    }
    if (runStart >= 0) {
        bands.add(PdfGapBand(stripTopY + runStart, stripTopY + stripHeight))
    }
    return bands
}

private fun pickLastBand(
    bands: List<PdfGapBand>,
    minY: Int,
    maxYExclusive: Int,
    minHeight: Int,
): PdfGapBand? {
    for (i in bands.indices.reversed()) {
        val clipped = bands[i].clippedTo(minY, maxYExclusive)
        if (clipped != null && clipped.height >= minHeight) {
            return clipped
        }
    }
    return null
}

private fun rgbManhattan(c1: Int, c2: Int): Int {
    if (c1 == c2) return 0
    val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
    val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
    val db = abs((c1 and 0xFF) - (c2 and 0xFF))
    return dr + dg + db
}
