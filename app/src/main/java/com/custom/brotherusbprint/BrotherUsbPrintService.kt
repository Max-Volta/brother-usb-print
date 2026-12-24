package com.custom.brotherusbprint

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintJobId
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class BrotherUsbPrintService : PrintService() {

    companion object {
        private const val TAG = "BrotherUsbPrintService"
        private const val TARGET_DPI = 300
        private const val LETTER_WIDTH_PX = 2550
        private const val LETTER_HEIGHT_PX = 3300
        private const val PERMISSION_WAIT_SECONDS = 30L
    }

    private lateinit var usbManager: UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val printExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val activeJobFlags = ConcurrentHashMap<PrintJobId, AtomicBoolean>()

    override fun onCreate() {
        super.onCreate()
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
    }

    override fun onDestroy() {
        super.onDestroy()
        activeJobFlags.values.forEach { it.set(true) }
        activeJobFlags.clear()
        printExecutor.shutdownNow()
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        return UsbPrinterDiscoverySession()
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        val jobId = printJob.id
        if (jobId != null) {
            activeJobFlags[jobId]?.set(true)
        }
        if (printJob.isQueued || printJob.isBlocked) {
            printJob.cancel()
            if (jobId != null) {
                activeJobFlags.remove(jobId)
            }
        }
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        val jobId = printJob.id ?: run {
            printJob.fail("Missing print job ID.")
            return
        }
        val info = printJob.info
        val printerLocalId = info.printerId?.localId
        val mediaSize = info.attributes.mediaSize ?: PrintAttributes.MediaSize.NA_LETTER
        val copies = info.copies.coerceAtLeast(1)
        val requestedPages = info.pages

        val sourcePfd = printJob.document.data
        if (sourcePfd == null) {
            printJob.fail("Print document stream is unavailable.")
            return
        }

        if (!printJob.start()) {
            try {
                sourcePfd.close()
            } catch (_: IOException) {
            }
            return
        }

        val cancelledFlag = AtomicBoolean(false)
        activeJobFlags[jobId] = cancelledFlag

        printExecutor.execute {
            executePrintJob(
                printJob = printJob,
                jobId = jobId,
                printerLocalId = printerLocalId,
                sourcePfd = sourcePfd,
                mediaSize = mediaSize,
                copies = copies,
                requestedPages = requestedPages,
                cancelledFlag = cancelledFlag
            )
        }
    }

    private fun executePrintJob(
        printJob: PrintJob,
        jobId: PrintJobId,
        printerLocalId: String?,
        sourcePfd: ParcelFileDescriptor,
        mediaSize: PrintAttributes.MediaSize,
        copies: Int,
        requestedPages: Array<PageRange>?,
        cancelledFlag: AtomicBoolean
    ) {
        var tempPdfFile: File? = null
        try {
            val device = resolveTargetDevice(printerLocalId)
                ?: throw IOException("No Brother HL-2240 or USB printer connected.")

            if (!ensureUsbPermission(device, cancelledFlag)) {
                throw IOException(
                    "USB permission denied. Open Brother USB Print to authorize the printer."
                )
            }

            if (cancelledFlag.get()) {
                throw UsbPrinterTransport.JobCancelledException()
            }

            val useDithering = PrintModePrefs.isPhotoDitherEnabled(this)

            val pdfFile = File.createTempFile("brother_job_", ".pdf", cacheDir)
            tempPdfFile = pdfFile
            sourcePfd.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { input ->
                    FileOutputStream(pdfFile).use { output ->
                        input.copyTo(output, bufferSize = 16384)
                    }
                }
            }

            val paperSizeCode = if (mediaSize.id == PrintAttributes.MediaSize.ISO_A4.id) {
                PclRasterEncoder.PAPER_SIZE_A4
            } else {
                PclRasterEncoder.PAPER_SIZE_LETTER
            }

            val targetWidthPx: Int
            val targetHeightPx: Int
            if (mediaSize.id == PrintAttributes.MediaSize.NA_LETTER.id) {
                targetWidthPx = LETTER_WIDTH_PX
                targetHeightPx = LETTER_HEIGHT_PX
            } else {
                targetWidthPx = ((mediaSize.widthMils / 1000.0) * TARGET_DPI).roundToInt()
                    .coerceAtLeast(300)
                targetHeightPx = ((mediaSize.heightMils / 1000.0) * TARGET_DPI).roundToInt()
                    .coerceAtLeast(300)
            }

            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { seekablePfd ->
                PdfRenderer(seekablePfd).use { renderer ->
                    val pageIndices = expandPageRanges(requestedPages, renderer.pageCount)
                    if (pageIndices.isEmpty()) {
                        throw IOException("Document contains no printable pages.")
                    }

                    val totalPagesToSend = pageIndices.size * copies
                    var sentPageCounter = 0

                    UsbPrinterTransport.openSession(usbManager, device, cancelledFlag) { writeChunked ->
                        for (copyIndex in 0 until copies) {
                            for (pageIndex in pageIndices) {
                                if (cancelledFlag.get()) {
                                    throw UsbPrinterTransport.JobCancelledException()
                                }

                                sentPageCounter++
                                val isFirstPage = sentPageCounter == 1
                                val isLastPage = sentPageCounter == totalPagesToSend

                                val bitmap = renderPdfPageToBitmap(
                                    renderer = renderer,
                                    pageIndex = pageIndex,
                                    targetWidth = targetWidthPx,
                                    targetHeight = targetHeightPx
                                )
                                val pclBytes = try {
                                    PclRasterEncoder.encodePage(
                                        bitmap = bitmap,
                                        paperSizeCode = paperSizeCode,
                                        includeJobHeader = isFirstPage,
                                        includeJobFooter = isLastPage,
                                        useDithering = useDithering
                                    )
                                } finally {
                                    bitmap.recycle()
                                }

                                writeChunked(pclBytes)
                            }
                        }
                    }
                }
            }

            finishJobOnMainThread(jobId, printJob, cancelled = false, error = null)
        } catch (_: UsbPrinterTransport.JobCancelledException) {
            Log.i(TAG, "Print job $jobId cancelled.")
            finishJobOnMainThread(jobId, printJob, cancelled = true, error = null)
        } catch (t: Throwable) {
            Log.e(TAG, "Print job $jobId failed", t)
            finishJobOnMainThread(
                jobId = jobId,
                printJob = printJob,
                cancelled = false,
                error = t.message ?: "USB printing error"
            )
        } finally {
            try {
                sourcePfd.close()
            } catch (_: IOException) {
            }
            tempPdfFile?.delete()
        }
    }

    private fun finishJobOnMainThread(
        jobId: PrintJobId,
        printJob: PrintJob,
        cancelled: Boolean,
        error: String?
    ) {
        mainHandler.post {
            activeJobFlags.remove(jobId)
            if (printJob.isCompleted || printJob.isCancelled || printJob.isFailed) {
                return@post
            }
            when {
                cancelled -> printJob.cancel()
                error != null -> printJob.fail(error)
                else -> printJob.complete()
            }
        }
    }

    private fun renderPdfPageToBitmap(
        renderer: PdfRenderer,
        pageIndex: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        renderer.openPage(pageIndex).use { page ->
            val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)

            val scaleX = targetWidth.toFloat() / page.width.toFloat()
            val scaleY = targetHeight.toFloat() / page.height.toFloat()
            val scale = minOf(scaleX, scaleY)
            val dx = (targetWidth - page.width * scale) / 2f
            val dy = (targetHeight - page.height * scale) / 2f

            val matrix = Matrix().apply {
                postScale(scale, scale)
                postTranslate(dx, dy)
            }

            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            return bitmap
        }
    }

    private fun expandPageRanges(ranges: Array<PageRange>?, totalPages: Int): List<Int> {
        if (totalPages <= 0) return emptyList()
        if (ranges.isNullOrEmpty() || ranges.any { it == PageRange.ALL_PAGES }) {
            return (0 until totalPages).toList()
        }
        val result = ArrayList<Int>()
        for (range in ranges) {
            val start = range.start.coerceIn(0, totalPages - 1)
            val end = range.end.coerceIn(start, totalPages - 1)
            for (p in start..end) {
                result.add(p)
            }
        }
        return result
    }

    private fun resolveTargetDevice(localId: String?): UsbDevice? {
        val printers = UsbPrinterTransport.findSupportedPrinters(usbManager)
        if (localId != null) {
            printers.firstOrNull { buildLocalId(it) == localId }?.let { return it }
        }
        return printers.firstOrNull()
    }

    private fun ensureUsbPermission(device: UsbDevice, cancelledFlag: AtomicBoolean): Boolean {
        if (usbManager.hasPermission(device)) return true

        val latch = CountDownLatch(1)
        val granted = AtomicBoolean(false)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != UsbPrinterTransport.ACTION_USB_PERMISSION) return
                val extraDevice = IntentCompat.getParcelableExtra(
                    intent,
                    UsbManager.EXTRA_DEVICE,
                    UsbDevice::class.java
                )
                if (extraDevice == null || extraDevice.deviceName == device.deviceName) {
                    val isGranted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED,
                        false
                    ) || usbManager.hasPermission(device)
                    granted.set(isGranted)
                    latch.countDown()
                }
            }
        }

        val filter = IntentFilter(UsbPrinterTransport.ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(
            this,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        return try {
            UsbPrinterTransport.requestPermission(this, usbManager, device)
            var waited = 0L
            while (waited < PERMISSION_WAIT_SECONDS && !cancelledFlag.get()) {
                if (latch.await(1L, TimeUnit.SECONDS)) break
                waited++
            }
            granted.get() || usbManager.hasPermission(device)
        } finally {
            try {
                unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private fun buildLocalId(device: UsbDevice): String {
        return "usb_${device.vendorId}_${device.productId}_${device.deviceId}"
    }

    private fun buildPrinterInfo(device: UsbDevice): PrinterInfo {
        val printerId = generatePrinterId(buildLocalId(device))
        val capabilities = PrinterCapabilitiesInfo.Builder(printerId)
            .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, true)
            .addMediaSize(PrintAttributes.MediaSize.ISO_A4, false)
            .addResolution(
                PrintAttributes.Resolution("300dpi", "300 DPI", TARGET_DPI, TARGET_DPI),
                true
            )
            .setColorModes(
                PrintAttributes.COLOR_MODE_MONOCHROME,
                PrintAttributes.COLOR_MODE_MONOCHROME
            )
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()

        return PrinterInfo.Builder(
            printerId,
            UsbPrinterTransport.displayNameFor(device),
            PrinterInfo.STATUS_IDLE
        )
            .setDescription(
                "USB OTG (${String.format(Locale.US, "%04X:%04X", device.vendorId, device.productId)})"
            )
            .setCapabilities(capabilities)
            .build()
    }

    private inner class UsbPrinterDiscoverySession : PrinterDiscoverySession() {

        private var receiverRegistered = false
        private val knownPrinterIds = HashSet<PrinterId>()

        private val usbReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED,
                    UsbManager.ACTION_USB_DEVICE_DETACHED,
                    UsbPrinterTransport.ACTION_USB_PERMISSION -> refreshPrinters()
                }
            }
        }

        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
            registerUsbReceiver()
            refreshPrinters()
        }

        override fun onStopPrinterDiscovery() {
            unregisterUsbReceiver()
        }

        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {
            refreshPrinters()
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            refreshPrinters()
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) {
        }

        override fun onDestroy() {
            unregisterUsbReceiver()
            knownPrinterIds.clear()
        }

        private fun refreshPrinters() {
            val devices = UsbPrinterTransport.findSupportedPrinters(usbManager)
            val currentPrinters = devices.map { buildPrinterInfo(it) }
            val currentIds = currentPrinters.map { it.id }.toSet()

            val removedIds = knownPrinterIds.filter { it !in currentIds }
            if (removedIds.isNotEmpty()) {
                removePrinters(removedIds)
                knownPrinterIds.removeAll(removedIds.toSet())
            }

            if (currentPrinters.isNotEmpty()) {
                addPrinters(currentPrinters)
                knownPrinterIds.addAll(currentIds)
            }
        }

        private fun registerUsbReceiver() {
            if (receiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(UsbPrinterTransport.ACTION_USB_PERMISSION)
            }
            ContextCompat.registerReceiver(
                this@BrotherUsbPrintService,
                usbReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }

        private fun unregisterUsbReceiver() {
            if (!receiverRegistered) return
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: IllegalArgumentException) {
            }
            receiverRegistered = false
        }
    }
}
