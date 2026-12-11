package io.github.jefdiesel.logosnode

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Native PDF viewer screen inside [BrowserActivity], built with Android's built-in [PdfRenderer]
 * (no third-party library, no AndroidX) and styled with [BrowserPalette] (light and dark).
 *
 * - Opens ONLY a verified file in the app's cache folder via [ParcelFileDescriptor], never a URL.
 * - Renders pages lazily on a single background thread as they scroll into view (never all pages at once),
 *   bounded by an in-memory [LruCache] (~24 MiB) so large documents stay safe on memory-constrained phones.
 * - Supports vertical scroll with fling, pinch-to-zoom (up to 4x) with panning, double-tap zoom,
 *   a live page counter ("3 / 40"), and Back returning to the page or card.
 */
class PdfViewerScreen(
    private val activity: Activity,
    private val p: BrowserPalette,
    private val onBack: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val renderExecutor = Executors.newSingleThreadExecutor()
    private val openGen = AtomicLong(0L)

    // Owned exclusively by renderExecutor
    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var activeRenderGen: Long = -1L

    private lateinit var titleView: TextView
    private lateinit var counterView: TextView
    private lateinit var statusView: TextView
    private lateinit var canvasView: PdfCanvasView

    val view: View = build()

    /** Opens a verified cached PDF [file] and starts lazy rendering from page 1. */
    fun open(file: File, title: String) {
        val gen = openGen.incrementAndGet()
        titleView.text = LnsUrl.cleanDisplayText(title, 120).ifEmpty { "PDF" }
        counterView.text = ""
        counterView.contentDescription = ""
        canvasView.reset(gen)
        canvasView.visibility = View.GONE
        statusView.setTextColor(p.dim)
        statusView.text = "Opening PDF…"
        statusView.visibility = View.VISIBLE

        renderExecutor.execute {
            closeRendererLocked()
            if (openGen.get() != gen) return@execute
            if (!file.isFile) {
                postError(gen, "Could not open this PDF.")
                return@execute
            }
            var openedPfd: ParcelFileDescriptor? = null
            var openedRenderer: PdfRenderer? = null
            try {
                openedPfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                openedRenderer = PdfRenderer(openedPfd)
                val count = openedRenderer.pageCount
                if (count <= 0) {
                    openedRenderer.close()
                    openedPfd.close()
                    postError(gen, "This PDF has no pages.")
                    return@execute
                }
                // Read only page dimensions (points) without allocating any bitmaps.
                val dims = ArrayList<Pair<Int, Int>>(count)
                for (i in 0 until count) {
                    if (openGen.get() != gen) {
                        openedRenderer.close()
                        openedPfd.close()
                        return@execute
                    }
                    val page = openedRenderer.openPage(i)
                    try {
                        dims.add(page.width to page.height)
                    } finally {
                        page.close()
                    }
                }
                pfd = openedPfd
                renderer = openedRenderer
                activeRenderGen = gen
                main.post {
                    if (openGen.get() != gen) return@post
                    statusView.visibility = View.GONE
                    canvasView.visibility = View.VISIBLE
                    canvasView.setDocument(gen, dims)
                    updateCounter(0, count)
                }
            } catch (_: SecurityException) {
                try { openedRenderer?.close() } catch (_: Exception) {}
                try { openedPfd?.close() } catch (_: Exception) {}
                postError(gen, "This PDF is password-protected and cannot be opened.")
            } catch (_: IOException) {
                try { openedRenderer?.close() } catch (_: Exception) {}
                try { openedPfd?.close() } catch (_: Exception) {}
                postError(gen, "Could not display this PDF.")
            } catch (_: RuntimeException) {
                try { openedRenderer?.close() } catch (_: Exception) {}
                try { openedPfd?.close() } catch (_: Exception) {}
                postError(gen, "Could not display this PDF.")
            }
        }
    }

    /** Closes the currently open PDF and frees bitmaps and file descriptors. */
    fun close() {
        val gen = openGen.incrementAndGet()
        canvasView.reset(gen)
        if (!renderExecutor.isShutdown) {
            renderExecutor.execute { closeRendererLocked() }
        }
    }

    /** Called from [BrowserActivity.onDestroy] to close resources and stop the render thread. */
    fun destroy() {
        val gen = openGen.incrementAndGet()
        canvasView.reset(gen)
        if (!renderExecutor.isShutdown) {
            renderExecutor.execute { closeRendererLocked() }
            renderExecutor.shutdown()
        }
    }

    private fun postError(gen: Long, message: String) {
        main.post {
            if (openGen.get() != gen) return@post
            canvasView.visibility = View.GONE
            statusView.setTextColor(p.bad)
            statusView.text = message
            statusView.visibility = View.VISIBLE
        }
    }

    private fun closeRendererLocked() {
        activeRenderGen = -1L
        try { renderer?.close() } catch (_: Exception) {}
        renderer = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
    }

    private fun updateCounter(pageIndex: Int, pageCount: Int) {
        val text = PdfViewerMath.pageCounterText(pageIndex, pageCount)
        if (counterView.text.toString() != text) {
            counterView.text = text
            counterView.contentDescription = if (pageCount > 0) "Page ${pageIndex + 1} of $pageCount" else ""
        }
    }

    private fun build(): View {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
        }

        // Top bar matching AppLook / BrowserSettingsScreen: Back chevron, title, page counter ("3 / 40")
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(p.card)
            setPadding(dp(8), dp(6), dp(12), dp(6))
            minimumHeight = dp(56)
        }
        val back = Button(activity).apply {
            text = "‹"
            isAllCaps = false
            contentDescription = "Back"
            setTextColor(p.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            minWidth = dp(48); minimumWidth = dp(48)
            minHeight = dp(48); minimumHeight = dp(48)
            setPadding(0, 0, 0, dp(4))
            background = null
            setOnClickListener { onBack() }
        }
        titleView = TextView(activity).apply {
            text = "PDF"
            setTextColor(p.ink)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(dp(4), 0, dp(8), 0)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            isAccessibilityHeading = true
        }
        counterView = TextView(activity).apply {
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        bar.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(titleView, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(counterView, LinearLayout.LayoutParams(WRAP, WRAP))
        column.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(View(activity).apply { setBackgroundColor(p.line) }, LinearLayout.LayoutParams(MATCH, maxOf(1, dp(1))))

        val body = FrameLayout(activity).apply {
            setBackgroundColor(p.bg)
        }
        canvasView = PdfCanvasView(activity)
        statusView = TextView(activity).apply {
            setTextColor(p.dim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setTextIsSelectable(true)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        body.addView(canvasView, FrameLayout.LayoutParams(MATCH, MATCH))
        body.addView(statusView, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        column.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f))
        return column
    }

    private class RenderedPage(
        val gen: Long,
        val bitmap: Bitmap,
        val renderedWidth: Int,
    )

    private data class RenderSpec(
        val pageIndex: Int,
        val targetWidth: Int,
        val targetHeight: Int,
    )

    /**
     * Vertically scrolling, pinch-zoomable PDF page canvas that lazily renders only visible pages
     * (plus one page above and below) via the single-threaded [renderExecutor].
     */
    private inner class PdfCanvasView(context: Context) : View(context) {
        private val padPx = dp(10)
        private val gapPx = dp(10)
        private val pageFillPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val pageBorderPaint = Paint().apply {
            color = p.line
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1f, dp(1).toFloat())
        }
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dstRect = RectF()

        private var docGen = -1L
        private var pageDims: List<Pair<Int, Int>> = emptyList()
        private var layout = PdfViewerMath.Layout(emptyList(), padPx, 0, 0)
        private var scale = PdfViewerMath.MIN_SCALE
        private var scrollXPos = 0f
        private var scrollYPos = 0f
        private var lastReportedPage = -1

        private val scroller = OverScroller(context)

        private val cache = object : LruCache<Int, RenderedPage>(CACHE_MAX_BYTES) {
            override fun sizeOf(key: Int, value: RenderedPage): Int =
                maxOf(1, value.bitmap.allocationByteCount)
        }

        private val desiredLock = Any()
        private var desiredSpecs: List<RenderSpec> = emptyList()
        private val desiredVersion = AtomicLong(0L)
        private val workerRunning = AtomicBoolean(false)

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (layout.boxes.isEmpty()) return false
                    scroller.forceFinished(true)
                    val oldScale = scale
                    val newScale = (oldScale * detector.scaleFactor)
                        .coerceIn(PdfViewerMath.MIN_SCALE, PdfViewerMath.MAX_SCALE)
                    if (newScale != oldScale) {
                        val (nx, ny) = PdfViewerMath.zoomAroundFocus(
                            layout = layout,
                            oldScale = oldScale,
                            newScale = newScale,
                            scrollX = scrollXPos,
                            scrollY = scrollYPos,
                            focusX = detector.focusX,
                            focusY = detector.focusY,
                            viewWidth = width,
                            viewHeight = height,
                        )
                        scale = newScale
                        scrollXPos = nx
                        scrollYPos = ny
                        notifyPageCounter()
                        invalidate()
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    scheduleVisibleRenders()
                }
            },
        )

        private val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    scroller.forceFinished(true)
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (scaleDetector.isInProgress || layout.boxes.isEmpty()) return false
                    val (nx, ny) = PdfViewerMath.clampScroll(
                        layout = layout,
                        scale = scale,
                        viewWidth = width,
                        viewHeight = height,
                        scrollX = scrollXPos + distanceX,
                        scrollY = scrollYPos + distanceY,
                    )
                    if (nx != scrollXPos || ny != scrollYPos) {
                        scrollXPos = nx
                        scrollYPos = ny
                        notifyPageCounter()
                        scheduleVisibleRenders()
                        invalidate()
                    }
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (layout.boxes.isEmpty()) return false
                    val maxX = PdfViewerMath.maxScrollX(layout, scale, width).toInt()
                    val maxY = PdfViewerMath.maxScrollY(layout, scale, height).toInt()
                    scroller.fling(
                        scrollXPos.toInt(),
                        scrollYPos.toInt(),
                        (-velocityX).toInt(),
                        (-velocityY).toInt(),
                        0,
                        maxX,
                        0,
                        maxY,
                    )
                    postInvalidateOnAnimation()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (layout.boxes.isEmpty()) return false
                    scroller.forceFinished(true)
                    val oldScale = scale
                    val newScale = if (oldScale > 1.3f) PdfViewerMath.MIN_SCALE else 2.2f
                    val (nx, ny) = PdfViewerMath.zoomAroundFocus(
                        layout = layout,
                        oldScale = oldScale,
                        newScale = newScale,
                        scrollX = scrollXPos,
                        scrollY = scrollYPos,
                        focusX = e.x,
                        focusY = e.y,
                        viewWidth = width,
                        viewHeight = height,
                    )
                    scale = newScale
                    scrollXPos = nx
                    scrollYPos = ny
                    notifyPageCounter()
                    scheduleVisibleRenders()
                    invalidate()
                    return true
                }
            },
        )

        init {
            setBackgroundColor(p.bg)
            isFocusable = true
        }

        fun reset(gen: Long) {
            docGen = gen
            pageDims = emptyList()
            layout = PdfViewerMath.Layout(emptyList(), padPx, 0, width)
            scale = PdfViewerMath.MIN_SCALE
            scrollXPos = 0f
            scrollYPos = 0f
            lastReportedPage = -1
            scroller.forceFinished(true)
            synchronized(desiredLock) {
                desiredSpecs = emptyList()
                desiredVersion.incrementAndGet()
            }
            cache.evictAll()
            invalidate()
        }

        fun setDocument(gen: Long, dims: List<Pair<Int, Int>>) {
            docGen = gen
            pageDims = dims
            scale = PdfViewerMath.MIN_SCALE
            scrollXPos = 0f
            scrollYPos = 0f
            lastReportedPage = -1
            scroller.forceFinished(true)
            cache.evictAll()
            if (width > 0) {
                layout = PdfViewerMath.layoutPages(dims, width, padPx, gapPx)
                notifyPageCounter()
                scheduleVisibleRenders()
            }
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (pageDims.isEmpty() || w <= 0) return
            val oldTotal = layout.totalBaseHeight
            val ratioY = if (oldTotal > 0 && scale > 0f) scrollYPos / (oldTotal * scale) else 0f
            layout = PdfViewerMath.layoutPages(pageDims, w, padPx, gapPx)
            val (nx, ny) = PdfViewerMath.clampScroll(
                layout = layout,
                scale = scale,
                viewWidth = w,
                viewHeight = h,
                scrollX = scrollXPos,
                scrollY = ratioY * layout.totalBaseHeight * scale,
            )
            scrollXPos = nx
            scrollYPos = ny
            notifyPageCounter()
            scheduleVisibleRenders()
        }

        override fun computeScroll() {
            if (scroller.computeScrollOffset()) {
                val (nx, ny) = PdfViewerMath.clampScroll(
                    layout = layout,
                    scale = scale,
                    viewWidth = width,
                    viewHeight = height,
                    scrollX = scroller.currX.toFloat(),
                    scrollY = scroller.currY.toFloat(),
                )
                scrollXPos = nx
                scrollYPos = ny
                notifyPageCounter()
                scheduleVisibleRenders()
                postInvalidateOnAnimation()
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            var handled = scaleDetector.onTouchEvent(event)
            if (gestureDetector.onTouchEvent(event)) handled = true
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                performClick()
            }
            return handled || super.onTouchEvent(event)
        }

        override fun performClick(): Boolean = super.performClick()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (layout.boxes.isEmpty() || width <= 0 || height <= 0) return

            val vis = PdfViewerMath.visiblePageRange(layout, scale, scrollYPos, height)
            if (vis.isEmpty()) return

            for (i in vis) {
                val box = layout.boxes[i]
                val left = layout.padPx * scale - scrollXPos
                val top = box.baseTop * scale - scrollYPos
                val right = left + box.baseWidth * scale
                val bottom = top + box.baseHeight * scale
                dstRect.set(left, top, right, bottom)

                canvas.drawRect(dstRect, pageFillPaint)
                val cached = cache.get(i)
                if (cached != null && cached.gen == docGen && !cached.bitmap.isRecycled) {
                    canvas.drawBitmap(cached.bitmap, null, dstRect, bitmapPaint)
                }
                canvas.drawRect(dstRect, pageBorderPaint)
            }
        }

        private fun notifyPageCounter() {
            val count = layout.boxes.size
            if (count <= 0) return
            val idx = PdfViewerMath.currentPageIndex(layout, scale, scrollYPos, height)
            if (idx != lastReportedPage) {
                lastReportedPage = idx
                updateCounter(idx, count)
            }
        }

        private fun scheduleVisibleRenders() {
            if (layout.boxes.isEmpty() || width <= 0 || height <= 0) return
            val gen = docGen
            val order = PdfViewerMath.renderOrder(layout, scale, scrollYPos, height, buffer = 1)
            if (order.isEmpty()) return
            val specs = ArrayList<RenderSpec>(order.size)
            for (idx in order) {
                val box = layout.boxes[idx]
                val (tw, th) = PdfViewerMath.targetBitmapSize(
                    baseWidth = box.baseWidth,
                    baseHeight = box.baseHeight,
                    scale = scale,
                    maxWidthPx = MAX_PAGE_BITMAP_WIDTH,
                    maxHeightPx = MAX_PAGE_BITMAP_HEIGHT,
                )
                specs.add(RenderSpec(idx, tw, th))
            }
            val changed = synchronized(desiredLock) {
                if (desiredSpecs == specs) {
                    false
                } else {
                    desiredSpecs = specs
                    desiredVersion.incrementAndGet()
                    true
                }
            }
            val needsWork = changed || specs.any { needsRender(it, gen) }
            if (needsWork && workerRunning.compareAndSet(false, true) && !renderExecutor.isShutdown) {
                renderExecutor.execute { drainRenderQueue(gen) }
            }
        }

        private fun needsRender(spec: RenderSpec, expectedGen: Long): Boolean {
            val existing = cache.get(spec.pageIndex)
            return existing == null ||
                existing.gen != expectedGen ||
                existing.renderedWidth < (spec.targetWidth * 0.85f).toInt()
        }

        private fun drainRenderQueue(expectedGen: Long) {
            var processedVersion = -1L
            try {
                while (true) {
                    if (openGen.get() != expectedGen || activeRenderGen != expectedGen) return
                    val r = renderer ?: return
                    val ver: Long
                    val specs: List<RenderSpec>
                    synchronized(desiredLock) {
                        ver = desiredVersion.get()
                        specs = desiredSpecs
                    }
                    if (ver == processedVersion) return
                    var interruptedByNewVersion = false
                    for (spec in specs) {
                        if (openGen.get() != expectedGen || activeRenderGen != expectedGen) return
                        if (desiredVersion.get() != ver) {
                            interruptedByNewVersion = true
                            break
                        }
                        if (spec.pageIndex !in 0 until r.pageCount) continue
                        if (!needsRender(spec, expectedGen)) continue

                        val bmp = try {
                            Bitmap.createBitmap(spec.targetWidth, spec.targetHeight, Bitmap.Config.ARGB_8888)
                        } catch (_: OutOfMemoryError) {
                            cache.evictAll()
                            return
                        }
                        bmp.eraseColor(Color.WHITE)
                        val page = try {
                            r.openPage(spec.pageIndex)
                        } catch (_: Exception) {
                            return
                        }
                        try {
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        } catch (_: Exception) {
                            return
                        } finally {
                            page.close()
                        }
                        if (openGen.get() != expectedGen) return
                        cache.put(spec.pageIndex, RenderedPage(expectedGen, bmp, spec.targetWidth))
                        postInvalidate()
                    }
                    if (!interruptedByNewVersion) {
                        processedVersion = ver
                    }
                }
            } finally {
                workerRunning.set(false)
                // Re-kick only if desiredSpecs changed while we were finishing up
                if (openGen.get() == expectedGen && desiredVersion.get() != processedVersion) {
                    if (workerRunning.compareAndSet(false, true) && !renderExecutor.isShutdown) {
                        renderExecutor.execute { drainRenderQueue(expectedGen) }
                    }
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private companion object {
        const val CACHE_MAX_BYTES = 32 * 1024 * 1024 // 32 MiB bounded bitmap LRU cache
        const val MAX_PAGE_BITMAP_WIDTH = 1440
        const val MAX_PAGE_BITMAP_HEIGHT = 2560
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
