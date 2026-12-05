package com.shosho.videodownloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.shosho.videodownloader.core.TrimRange
import kotlin.math.abs

/**
 * Interactive visual trimmer timeline:
 * - Renders a horizontal strip of video thumbnails spanning [0, durationMs].
 * - Shades regions outside [trimRange.startMs, trimRange.endMs].
 * - Provides draggable start and end handles (non-crossing, min 500ms selection).
 * - Provides a separate draggable playhead needle for scrubbing without exporting.
 */
class TrimTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onTrimChanging(range: TrimRange, previewPositionMs: Long)
        fun onTrimChanged(range: TrimRange)
        fun onScrubbing(positionMs: Long)
        fun onScrubFinished(positionMs: Long)
    }

    var listener: Listener? = null

    private var durationMs: Long = 0L
    private var trimRange: TrimRange = TrimRange(0L, 0L)
    private var playheadMs: Long = 0L
    private var thumbnails: List<Bitmap> = emptyList()
    private var statusMessage: String? = "Loading thumbnails…"

    private enum class DragTarget { NONE, START, END, PLAYHEAD }
    private var dragTarget = DragTarget.NONE

    private val density = resources.displayMetrics.density
    private val handleVisualWidth = 14f * density
    private val handleTouchSlop = 28f * density
    private val verticalPad = 8f * density
    private val borderStroke = 3f * density
    private val cornerRadius = 6f * density

    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E1E1E")
    }
    private val dimPaint = Paint().apply {
        color = Color.argb(175, 0, 0, 0)
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0078D7")
        style = Paint.Style.FILL
    }
    private val accentBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2998FF")
        style = Paint.Style.STROKE
        strokeWidth = borderStroke
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2.5f * density
    }
    private val playheadCapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val statusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0B0B0")
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val srcRect = Rect()
    private val dstRect = RectF()
    private val trackRect = RectF()

    fun setTimelineData(durationMs: Long, range: TrimRange, playheadMs: Long) {
        this.durationMs = durationMs.coerceAtLeast(0L)
        this.trimRange = if (this.durationMs > 0L) range.clampedTo(this.durationMs) else TrimRange(0L, 0L)
        this.playheadMs = playheadMs.coerceIn(0L, this.durationMs)
        invalidate()
    }

    fun setPlayheadMs(positionMs: Long) {
        if (dragTarget == DragTarget.PLAYHEAD) return
        val clamped = positionMs.coerceIn(0L, durationMs)
        if (clamped != playheadMs) {
            playheadMs = clamped
            invalidate()
        }
    }

    fun setThumbnailState(state: ThumbnailStripLoader.State) {
        when (state) {
            ThumbnailStripLoader.State.Idle -> {
                thumbnails = emptyList()
                statusMessage = "Open a video to preview its timeline"
            }
            is ThumbnailStripLoader.State.Loading -> {
                thumbnails = state.partial
                statusMessage = if (state.partial.isEmpty()) "Loading thumbnails…" else null
            }
            is ThumbnailStripLoader.State.Ready -> {
                thumbnails = state.bitmaps
                statusMessage = null
            }
            is ThumbnailStripLoader.State.Error -> {
                thumbnails = emptyList()
                statusMessage = state.message
            }
        }
        invalidate()
    }

    private fun trackLeft(): Float = paddingLeft + handleVisualWidth
    private fun trackRight(): Float = (width - paddingRight - handleVisualWidth).coerceAtLeast(trackLeft() + 1f)
    private fun trackWidth(): Float = (trackRight() - trackLeft()).coerceAtLeast(1f)

    private fun msToX(ms: Long): Float {
        if (durationMs <= 0L) return trackLeft()
        val fraction = (ms.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0)
        return (trackLeft() + fraction * trackWidth()).toFloat()
    }

    private fun xToMs(x: Float): Long {
        if (durationMs <= 0L) return 0L
        val fraction = ((x - trackLeft()) / trackWidth()).coerceIn(0f, 1f)
        return (fraction * durationMs).toLong()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = trackLeft()
        val right = trackRight()
        val top = paddingTop + verticalPad
        val bottom = (height - paddingBottom - verticalPad).coerceAtLeast(top + 1f)
        trackRect.set(left, top, right, bottom)

        // Track background
        canvas.drawRoundRect(trackRect, cornerRadius, cornerRadius, trackBgPaint)

        // Thumbnails
        val usableThumbs = thumbnails.filter { !it.isRecycled }
        if (usableThumbs.isNotEmpty()) {
            val slotCount = usableThumbs.size.coerceAtLeast(1)
            val slotW = trackRect.width() / slotCount
            usableThumbs.forEachIndexed { idx, bmp ->
                val slotLeft = left + idx * slotW
                val slotRight = if (idx == slotCount - 1) right else (slotLeft + slotW)
                dstRect.set(slotLeft, top, slotRight, bottom)
                // Center-crop bitmap into slot
                val bmpRatio = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
                val dstRatio = dstRect.width() / dstRect.height().coerceAtLeast(1f)
                if (bmpRatio > dstRatio) {
                    val cropW = (bmp.height * dstRatio).toInt().coerceIn(1, bmp.width)
                    val offset = (bmp.width - cropW) / 2
                    srcRect.set(offset, 0, offset + cropW, bmp.height)
                } else {
                    val cropH = (bmp.width / dstRatio).toInt().coerceIn(1, bmp.height)
                    val offset = (bmp.height - cropH) / 2
                    srcRect.set(0, offset, bmp.width, offset + cropH)
                }
                canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
            }
        } else if (!statusMessage.isNullOrBlank()) {
            val cy = (top + bottom) / 2f - (statusTextPaint.descent() + statusTextPaint.ascent()) / 2f
            canvas.drawText(statusMessage!!, (left + right) / 2f, cy, statusTextPaint)
        }

        if (durationMs <= 0L) return

        val startX = msToX(trimRange.startMs)
        val endX = msToX(trimRange.endMs)

        // Shade trimmed-out regions
        if (startX > left) {
            canvas.drawRect(left, top, startX, bottom, dimPaint)
        }
        if (endX < right) {
            canvas.drawRect(endX, top, right, bottom, dimPaint)
        }

        // Active selection border (top & bottom bars)
        canvas.drawLine(startX, top + borderStroke / 2f, endX, top + borderStroke / 2f, accentBorderPaint)
        canvas.drawLine(startX, bottom - borderStroke / 2f, endX, bottom - borderStroke / 2f, accentBorderPaint)

        // Start handle (left of startX)
        val startHandleRect = RectF(startX - handleVisualWidth, top, startX, bottom)
        canvas.drawRoundRect(startHandleRect, cornerRadius, cornerRadius, accentPaint)
        drawGrip(canvas, startHandleRect.centerX(), top, bottom)

        // End handle (right of endX)
        val endHandleRect = RectF(endX, top, endX + handleVisualWidth, bottom)
        canvas.drawRoundRect(endHandleRect, cornerRadius, cornerRadius, accentPaint)
        drawGrip(canvas, endHandleRect.centerX(), top, bottom)

        // Playhead needle
        val playX = msToX(playheadMs)
        canvas.drawLine(playX, paddingTop.toFloat(), playX, (height - paddingBottom).toFloat(), playheadPaint)
        canvas.drawCircle(playX, paddingTop + 4f * density, 4f * density, playheadCapPaint)
    }

    private fun drawGrip(canvas: Canvas, cx: Float, top: Float, bottom: Float) {
        val mid = (top + bottom) / 2f
        val halfH = ((bottom - top) * 0.22f).coerceAtLeast(6f * density)
        canvas.drawLine(cx, mid - halfH, cx, mid + halfH, gripPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (durationMs <= 0L || !isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val x = event.x
                val startHandleCenter = msToX(trimRange.startMs) - handleVisualWidth / 2f
                val endHandleCenter = msToX(trimRange.endMs) + handleVisualWidth / 2f
                val distStart = abs(x - startHandleCenter)
                val distEnd = abs(x - endHandleCenter)

                dragTarget = when {
                    distStart <= handleTouchSlop && distStart <= distEnd -> DragTarget.START
                    distEnd <= handleTouchSlop -> DragTarget.END
                    else -> DragTarget.PLAYHEAD
                }
                handleMove(x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragTarget != DragTarget.NONE) {
                    handleMove(event.x)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                when (dragTarget) {
                    DragTarget.START, DragTarget.END -> listener?.onTrimChanged(trimRange)
                    DragTarget.PLAYHEAD -> listener?.onScrubFinished(playheadMs)
                    DragTarget.NONE -> Unit
                }
                dragTarget = DragTarget.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleMove(x: Float) {
        val targetMs = xToMs(x)
        when (dragTarget) {
            DragTarget.START -> {
                val updated = trimRange.withStart(targetMs, durationMs)
                if (updated != trimRange) {
                    trimRange = updated
                    playheadMs = updated.startMs
                    invalidate()
                    listener?.onTrimChanging(updated, updated.startMs)
                }
            }
            DragTarget.END -> {
                val updated = trimRange.withEnd(targetMs, durationMs)
                if (updated != trimRange) {
                    trimRange = updated
                    playheadMs = updated.endMs
                    invalidate()
                    listener?.onTrimChanging(updated, updated.endMs)
                }
            }
            DragTarget.PLAYHEAD -> {
                // Keep scrubbing responsive across the selection (or full timeline if tapped outside)
                val clamped = targetMs.coerceIn(trimRange.startMs, trimRange.endMs)
                if (clamped != playheadMs) {
                    playheadMs = clamped
                    invalidate()
                    listener?.onScrubbing(clamped)
                }
            }
            DragTarget.NONE -> Unit
        }
    }
}
