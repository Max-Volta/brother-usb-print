package com.custom.brotherusbprint

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object PclRasterEncoder {

    const val PAPER_SIZE_LETTER = 2
    const val PAPER_SIZE_A4 = 26

    // PCL 5 logical page hardware origin at 300 DPI on Brother HL-2240:
    // 0.25" (75 px) from left/right edge, 0.167" / 4.2mm (50 px) from top/bottom edge.
    private const val LEFT_OFFSET_PX = 75
    private const val TOP_OFFSET_PX = 50

    private val PJL_HEADER =
        "\u001B%-12345X@PJL\r\n@PJL ENTER LANGUAGE = PCL\r\n".toByteArray(Charsets.US_ASCII)
    private val PCL_RESET = "\u001BE".toByteArray(Charsets.US_ASCII)
    private val PCL_RASTER_END = "\u001B*rC".toByteArray(Charsets.US_ASCII)
    private val FORM_FEED = byteArrayOf(0x0C)
    private val PJL_EXIT = "\u001B%-12345X".toByteArray(Charsets.US_ASCII)

    fun encode(
        bitmap: Bitmap,
        paperSizeCode: Int = PAPER_SIZE_LETTER
    ): ByteArray {
        return encodePage(
            bitmap = bitmap,
            paperSizeCode = paperSizeCode,
            includeJobHeader = true,
            includeJobFooter = true
        )
    }

    fun encodePage(
        bitmap: Bitmap,
        paperSizeCode: Int = PAPER_SIZE_LETTER,
        includeJobHeader: Boolean = true,
        includeJobFooter: Boolean = true
    ): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        require(width > 0 && height > 0) { "Bitmap dimensions must be positive." }

        val startX = if (width > LEFT_OFFSET_PX * 2) LEFT_OFFSET_PX else 0
        val printableWidth = width - (startX * 2)
        val startY = if (height > TOP_OFFSET_PX * 2) TOP_OFFSET_PX else 0
        val printableHeight = height - (startY * 2)

        val rowByteCount = (printableWidth + 7) ushr 3
        val rowCommandHeader = "\u001B*b${rowByteCount}W".toByteArray(Charsets.US_ASCII)
        val estimatedSize = 256 + printableHeight * (rowCommandHeader.size + rowByteCount)
        val out = ByteArrayOutputStream(estimatedSize)

        if (includeJobHeader) {
            out.write(PJL_HEADER)
            out.write(PCL_RESET)
        }

        val pageSetup = buildString {
            append("\u001B&l").append(paperSizeCode).append('A')
            append("\u001B&l0L")
            append("\u001B&l0E")
            append("\u001B&a0L")
            append("\u001B&u300D")
            append("\u001B*p0x0Y")
            append("\u001B*t300R")
            append("\u001B*b0M")
            append("\u001B*r1A")
        }.toByteArray(Charsets.US_ASCII)
        out.write(pageSetup)

        val rowPixels = IntArray(printableWidth)
        val rowBytes = ByteArray(rowByteCount)

        for (y in startY until (startY + printableHeight)) {
            bitmap.getPixels(rowPixels, 0, printableWidth, startX, y, printableWidth, 1)
            rowBytes.fill(0)

            for (x in 0 until printableWidth) {
                val pixel = rowPixels[x]
                val a = (pixel ushr 24) and 0xFF
                val r = (pixel ushr 16) and 0xFF
                val g = (pixel ushr 8) and 0xFF
                val b = pixel and 0xFF

                val effR: Int
                val effG: Int
                val effB: Int
                if (a == 0xFF) {
                    effR = r
                    effG = g
                    effB = b
                } else {
                    val invA = 255 - a
                    effR = (r * a + 255 * invA) / 255
                    effG = (g * a + 255 * invA) / 255
                    effB = (b * a + 255 * invA) / 255
                }

                val luminance = (77 * effR + 150 * effG + 29 * effB) ushr 8
                if (luminance < 128) {
                    val byteIdx = x ushr 3
                    val bitMask = 0x80 ushr (x and 7)
                    rowBytes[byteIdx] = (rowBytes[byteIdx].toInt() or bitMask).toByte()
                }
            }

            out.write(rowCommandHeader)
            out.write(rowBytes)
        }

        out.write(PCL_RASTER_END)
        out.write(FORM_FEED)

        if (includeJobFooter) {
            out.write(PCL_RESET)
            out.write(PJL_EXIT)
        }

        return out.toByteArray()
    }
}

object UsbPrinterTransport {

    const val BROTHER_VENDOR_ID = 1273
    const val HL2240_PRODUCT_ID = 69      // 0x0045 (Brother HL-2240 series)
    private const val HL2240_ALT_PRODUCT_ID = 42 // 0x002A
    const val PRINTER_SUBCLASS = 1
    const val ACTION_USB_PERMISSION = "com.custom.brotherusbprint.USB_PERMISSION"

    private const val CHUNK_SIZE_BYTES = 16384
    private const val TRANSFER_TIMEOUT_MS = 5000

    data class PrinterEndpoint(
        val usbInterface: UsbInterface,
        val bulkOutEndpoint: UsbEndpoint
    )

    fun isBrotherHl2240(device: UsbDevice): Boolean {
        return device.vendorId == BROTHER_VENDOR_ID &&
            (device.productId == HL2240_PRODUCT_ID || device.productId == HL2240_ALT_PRODUCT_ID)
    }

    fun isSupportedPrinter(device: UsbDevice): Boolean {
        if (isBrotherHl2240(device)) {
            return findPrinterBulkOut(device) != null
        }
        return findPrinterBulkOut(device, requireSubclassOne = true) != null
    }

    fun findSupportedPrinters(usbManager: UsbManager): List<UsbDevice> {
        return usbManager.deviceList.values
            .filter { isSupportedPrinter(it) }
            .sortedByDescending { isBrotherHl2240(it) }
    }

    fun findPrinterBulkOut(
        device: UsbDevice,
        requireSubclassOne: Boolean = false
    ): PrinterEndpoint? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            val classMatches = intf.interfaceClass == UsbConstants.USB_CLASS_PRINTER
            val subclassMatches = !requireSubclassOne || intf.interfaceSubclass == PRINTER_SUBCLASS
            if (!classMatches || !subclassMatches) continue

            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                if (ep.direction == UsbConstants.USB_DIR_OUT &&
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK
                ) {
                    return PrinterEndpoint(intf, ep)
                }
            }
        }
        return null
    }

    fun createPermissionPendingIntent(context: Context): PendingIntent {
        val explicitIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
        return PendingIntent.getBroadcast(context, 0, explicitIntent, flags)
    }

    fun requestPermission(context: Context, usbManager: UsbManager, device: UsbDevice) {
        usbManager.requestPermission(device, createPermissionPendingIntent(context))
    }

    fun displayNameFor(device: UsbDevice): String {
        return when {
            isBrotherHl2240(device) -> "Brother HL-2240 (USB)"
            !device.productName.isNullOrBlank() -> "${device.productName} (USB)"
            else -> "USB Printer (${String.format(Locale.US, "%04X:%04X", device.vendorId, device.productId)})"
        }
    }

    @Throws(IOException::class)
    fun openSession(
        usbManager: UsbManager,
        device: UsbDevice,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        block: (writeChunked: (ByteArray) -> Unit) -> Unit
    ) {
        if (!usbManager.hasPermission(device)) {
            throw IOException("Missing USB permission for ${displayNameFor(device)}")
        }

        val target = findPrinterBulkOut(device)
            ?: throw IOException("No USB Printer Class BULK OUT endpoint found on device.")

        val connection = usbManager.openDevice(device)
            ?: throw IOException("Failed to open USB device connection.")

        var claimed = false
        try {
            claimed = connection.claimInterface(target.usbInterface, true)
            if (!claimed) {
                throw IOException("Failed to claim USB printer interface.")
            }

            block { payload ->
                var offset = 0
                while (offset < payload.size) {
                    if (cancelled.get()) {
                        throw JobCancelledException()
                    }
                    val length = minOf(CHUNK_SIZE_BYTES, payload.size - offset)
                    val transferred = connection.bulkTransfer(
                        target.bulkOutEndpoint,
                        payload,
                        offset,
                        length,
                        TRANSFER_TIMEOUT_MS
                    )
                    if (transferred < 0) {
                        throw IOException(
                            "USB bulkTransfer failed at offset $offset / ${payload.size} (code=$transferred)."
                        )
                    }
                    if (transferred == 0) {
                        throw IOException("USB bulkTransfer timed out with 0 bytes written.")
                    }
                    offset += transferred
                }
            }
        } finally {
            if (claimed) {
                connection.releaseInterface(target.usbInterface)
            }
            connection.close()
        }
    }

    @Throws(IOException::class)
    fun sendPayload(
        usbManager: UsbManager,
        device: UsbDevice,
        payload: ByteArray,
        cancelled: AtomicBoolean = AtomicBoolean(false)
    ) {
        openSession(usbManager, device, cancelled) { writeChunked ->
            writeChunked(payload)
        }
    }

    class JobCancelledException : IOException("Print job cancelled by user.")
}
