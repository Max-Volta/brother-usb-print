package com.custom.brotherusbprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import kotlin.math.max
import kotlin.math.roundToInt

object ImageSheetComposer {

    const val PAGE_WIDTH_IN = 8.5f
    const val PAGE_HEIGHT_IN = 11.0f
    const val PRINT_DPI = 300

    // Safe printable margins calibrated for Brother HL-2240 (allows 3x3 = 9 ACEO 2.5"x3.5" cards)
    private const val SAFE_MARGIN_X_IN = 0.25f
    private const val SAFE_MARGIN_Y_IN = 0.16f
    private const val TILE_GAP_IN = 0.05f

    data class SheetConfig(
        val widthInches: Float = 4.0f,
        val tileToFill: Boolean = false,
        val mirrorHorizontal: Boolean = false,
        val rotate90: Boolean = false,
        val showCutLines: Boolean = false
    )

    data class SheetLayout(
        val tileWidthIn: Float,
        val tileHeightIn: Float,
        val cols: Int,
        val rows: Int,
        val originXIn: Float,
        val originYIn: Float,
        val gapIn: Float
    ) {
        val totalCopies: Int get() = cols * rows
    }

    fun loadNormalizedBitmap(context: Context, uri: Uri, maxEdgePx: Int = 2550): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        val maxDim = max(bounds.outWidth, bounds.outHeight)
        while ((maxDim / sampleSize) > maxEdgePx * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val exifRotation = readExifRotation(context, uri)
        if (exifRotation == 0f) return decoded

        val matrix = Matrix().apply { postRotate(exifRotation) }
        val rotated = Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, matrix, true
        )
        if (rotated !== decoded) {
            decoded.recycle()
        }
        return rotated
    }

    private fun readExifRotation(context: Context, uri: Uri): Float {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                when (exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    fun computeLayout(source: Bitmap, config: SheetConfig): SheetLayout {
        val printableW = PAGE_WIDTH_IN - (SAFE_MARGIN_X_IN * 2f)
        val printableH = PAGE_HEIGHT_IN - (SAFE_MARGIN_Y_IN * 2f)

        val srcW = if (config.rotate90) source.height.toFloat() else source.width.toFloat()
        val srcH = if (config.rotate90) source.width.toFloat() else source.height.toFloat()
        val aspect = srcH / srcW

        var tileW = config.widthInches.coerceIn(0.5f, printableW)
        var tileH = tileW * aspect
        if (tileH > printableH) {
            tileH = printableH
            tileW = (tileH / aspect).coerceAtMost(printableW)
        }

        val cols: Int
        val rows: Int
        val gap: Float
        if (config.tileToFill) {
            gap = TILE_GAP_IN
            cols = ((printableW + gap) / (tileW + gap)).toInt().coerceAtLeast(1)
            rows = ((printableH + gap) / (tileH + gap)).toInt().coerceAtLeast(1)
        } else {
            gap = 0f
            cols = 1
            rows = 1
        }

        val gridW = cols * tileW + (cols - 1) * gap
        val gridH = rows * tileH + (rows - 1) * gap
        val originX = (PAGE_WIDTH_IN - gridW) / 2f
        val originY = (PAGE_HEIGHT_IN - gridH) / 2f

        return SheetLayout(
            tileWidthIn = tileW,
            tileHeightIn = tileH,
            cols = cols,
            rows = rows,
            originXIn = originX,
            originYIn = originY,
            gapIn = gap
        )
    }

    fun renderSheet(
        source: Bitmap,
        config: SheetConfig,
        dpi: Int,
        drawPaperBorder: Boolean = false
    ): Bitmap {
        val pageW = (PAGE_WIDTH_IN * dpi).roundToInt()
        val pageH = (PAGE_HEIGHT_IN * dpi).roundToInt()
        val sheet = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.WHITE)

        val layout = computeLayout(source, config)
        val tileWpx = layout.tileWidthIn * dpi
        val tileHpx = layout.tileHeightIn * dpi
        val gapPx = layout.gapIn * dpi
        val originXpx = layout.originXIn * dpi
        val originYpx = layout.originYIn * dpi

        val bw = source.width.toFloat()
        val bh = source.height.toFloat()
        val effW = if (config.rotate90) bh else bw
        val effH = if (config.rotate90) bw else bh
        val scaleX = tileWpx / effW
        val scaleY = tileHpx / effH

        val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val cutPaint = if (config.showCutLines) {
            val dash = max(4f, dpi * 0.06f)
            Paint().apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeWidth = max(1f, dpi / 150f)
                pathEffect = DashPathEffect(floatArrayOf(dash, dash), 0f)
            }
        } else {
            null
        }

        val matrix = Matrix()
        for (r in 0 until layout.rows) {
            for (c in 0 until layout.cols) {
                val left = originXpx + c * (tileWpx + gapPx)
                val top = originYpx + r * (tileHpx + gapPx)

                matrix.reset()
                matrix.postTranslate(-bw / 2f, -bh / 2f)
                if (config.rotate90) {
                    matrix.postRotate(90f)
                }
                if (config.mirrorHorizontal) {
                    matrix.postScale(-1f, 1f)
                }
                matrix.postScale(scaleX, scaleY)
                matrix.postTranslate(left + tileWpx / 2f, top + tileHpx / 2f)

                canvas.drawBitmap(source, matrix, imgPaint)
                if (cutPaint != null) {
                    canvas.drawRect(left, top, left + tileWpx, top + tileHpx, cutPaint)
                }
            }
        }

        if (drawPaperBorder) {
            val borderPaint = Paint().apply {
                color = Color.rgb(180, 180, 180)
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }
            canvas.drawRect(1f, 1f, pageW - 2f, pageH - 2f, borderPaint)
        }

        return sheet
    }
}
