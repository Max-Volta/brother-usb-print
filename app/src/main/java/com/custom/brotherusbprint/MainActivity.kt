package com.custom.brotherusbprint

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var statusTextView: TextView
    private lateinit var detailTextView: TextView
    private lateinit var requestPermissionButton: Button
    private lateinit var openPrintSettingsButton: Button
    private lateinit var printTestPageButton: Button

    private val testPrintExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var receiverRegistered = false

    private val usbEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsbStatus()
                }
                UsbPrinterTransport.ACTION_USB_PERMISSION -> {
                    val device = IntentCompat.getParcelableExtra(
                        intent,
                        UsbManager.EXTRA_DEVICE,
                        UsbDevice::class.java
                    )
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED,
                        false
                    ) || (device != null && usbManager.hasPermission(device))
                    val message = if (granted) {
                        "USB permission granted."
                    } else {
                        "USB permission denied."
                    }
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                    refreshUsbStatus()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        buildUi()
        handleUsbIntent(intent)
        refreshUsbStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
        refreshUsbStatus()
    }

    override fun onStart() {
        super.onStart()
        registerUsbReceiver()
        refreshUsbStatus()
    }

    override fun onStop() {
        super.onStop()
        unregisterUsbReceiver()
    }

    override fun onDestroy() {
        super.onDestroy()
        testPrintExecutor.shutdownNow()
    }

    private fun buildUi() {
        val pad = dp(20)
        val gap = dp(12)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val titleView = TextView(this).apply {
            text = "Brother HL-2240 USB Print Service"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
        }

        statusTextView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, gap, 0, dp(4))
        }

        detailTextView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(20))
        }

        requestPermissionButton = Button(this).apply {
            text = "Request USB Permission"
            setOnClickListener {
                val device = UsbPrinterTransport.findSupportedPrinters(usbManager).firstOrNull()
                if (device == null) {
                    Toast.makeText(
                        this@MainActivity,
                        "No supported USB printer detected.",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    UsbPrinterTransport.requestPermission(this@MainActivity, usbManager, device)
                }
            }
        }

        openPrintSettingsButton = Button(this).apply {
            text = "Open Android Print Settings"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
            }
        }

        printTestPageButton = Button(this).apply {
            text = "Print Test Page"
            setOnClickListener {
                triggerTestPagePrint()
            }
        }

        val buttonParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = gap
        }

        root.addView(titleView)
        root.addView(statusTextView)
        root.addView(detailTextView)
        root.addView(requestPermissionButton, buttonParams)
        root.addView(openPrintSettingsButton, buttonParams)
        root.addView(printTestPageButton, buttonParams)

        val scrollView = ScrollView(this).apply {
            addView(root)
        }
        setContentView(scrollView)
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device = IntentCompat.getParcelableExtra(
            intent,
            UsbManager.EXTRA_DEVICE,
            UsbDevice::class.java
        ) ?: return

        if (UsbPrinterTransport.isSupportedPrinter(device) && !usbManager.hasPermission(device)) {
            UsbPrinterTransport.requestPermission(this, usbManager, device)
        }
    }

    private fun refreshUsbStatus() {
        val device = UsbPrinterTransport.findSupportedPrinters(usbManager).firstOrNull()
        if (device == null) {
            statusTextView.text = "Status: Printer Not Detected"
            statusTextView.setTextColor(Color.rgb(180, 35, 24))
            detailTextView.text =
                "Connect a Brother HL-2240 (VID 04F9 / PID 002A) or USB Printer Class " +
                "device via USB OTG and power it on."
            requestPermissionButton.isEnabled = false
            printTestPageButton.isEnabled = false
            return
        }

        val hasPerm = usbManager.hasPermission(device)
        val endpoint = UsbPrinterTransport.findPrinterBulkOut(device)
        val isExactModel = UsbPrinterTransport.isBrotherHl2240(device)

        statusTextView.text = if (hasPerm) {
            "Status: Ready (${UsbPrinterTransport.displayNameFor(device)})"
        } else {
            "Status: Detected — Permission Required"
        }
        statusTextView.setTextColor(
            if (hasPerm) Color.rgb(18, 128, 56) else Color.rgb(181, 108, 0)
        )

        detailTextView.text = buildString {
            appendLine("Match Type: ${if (isExactModel) "Brother HL-2240 (Exact VID/PID)" else "USB Printer Class Fallback"}")
            appendLine("Device Path: ${device.deviceName}")
            appendLine(
                "VID / PID: 0x${String.format(Locale.US, "%04X", device.vendorId)} (${device.vendorId}) / " +
                    "0x${String.format(Locale.US, "%04X", device.productId)} (${device.productId})"
            )
            appendLine(
                "Bulk-OUT Endpoint: ${
                    if (endpoint != null) {
                        "IF#${endpoint.usbInterface.id}, EP 0x${
                            String.format(Locale.US, "%02X", endpoint.bulkOutEndpoint.address)
                        } (maxPacket=${endpoint.bulkOutEndpoint.maxPacketSize})"
                    } else {
                        "Not found"
                    }
                }"
            )
            append("USB Permission: ${if (hasPerm) "Granted" else "Not granted"}")
        }

        requestPermissionButton.isEnabled = !hasPerm
        printTestPageButton.isEnabled = hasPerm && endpoint != null
    }

    private fun triggerTestPagePrint() {
        val device = UsbPrinterTransport.findSupportedPrinters(usbManager).firstOrNull()
        if (device == null) {
            Toast.makeText(this, "No USB printer connected.", Toast.LENGTH_SHORT).show()
            refreshUsbStatus()
            return
        }
        if (!usbManager.hasPermission(device)) {
            UsbPrinterTransport.requestPermission(this, usbManager, device)
            return
        }

        printTestPageButton.isEnabled = false
        printTestPageButton.text = "Printing Test Page..."

        testPrintExecutor.execute {
            val bitmap = createTestPageBitmap(device)
            try {
                val pclData = PclRasterEncoder.encode(
                    bitmap = bitmap,
                    paperSizeCode = PclRasterEncoder.PAPER_SIZE_LETTER
                )
                UsbPrinterTransport.sendPayload(usbManager, device, pclData)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Test page sent (${pclData.size / 1024} KB PCL raster).",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Test print failed: ${t.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                bitmap.recycle()
                runOnUiThread {
                    printTestPageButton.text = "Print Test Page"
                    refreshUsbStatus()
                }
            }
        }
    }

    private fun createTestPageBitmap(device: UsbDevice): Bitmap {
        val width = 2550
        val height = 3300
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val borderPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        canvas.drawRect(150f, 150f, width - 150f, height - 150f, borderPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 96f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 52f
            typeface = Typeface.MONOSPACE
        }

        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        var y = 340f
        canvas.drawText("BROTHER USB PRINT TEST PAGE", 240f, y, titlePaint)
        y += 120f
        canvas.drawLine(240f, y - 50f, width - 240f, y - 50f, borderPaint)

        val lines = listOf(
            "Service:    com.custom.brotherusbprint",
            "Device:     ${UsbPrinterTransport.displayNameFor(device)}",
            "USB IDs:    VID=0x${String.format(Locale.US, "%04X", device.vendorId)} PID=0x${String.format(Locale.US, "%04X", device.productId)}",
            "Resolution: 300 x 300 DPI (2550 x 3300 px)",
            "Protocol:   PJL + PCL 5 Uncompressed 1-bit Raster",
            "Timestamp:  $timestamp"
        )
        for (line in lines) {
            y += 85f
            canvas.drawText(line, 240f, y, bodyPaint)
        }

        val fillPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        val barTop = y + 140f
        canvas.drawRect(240f, barTop, width - 240f, barTop + 80f, fillPaint)

        val gridTop = barTop + 160f
        val cellSize = 60f
        for (row in 0 until 8) {
            for (col in 0 until 34) {
                if ((row + col) % 2 == 0) {
                    val left = 240f + col * cellSize
                    val top = gridTop + row * cellSize
                    canvas.drawRect(left, top, left + cellSize, top + cellSize, fillPaint)
                }
            }
        }

        return bitmap
    }

    private fun registerUsbReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbPrinterTransport.ACTION_USB_PERMISSION)
        }
        ContextCompat.registerReceiver(
            this,
            usbEventReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    private fun unregisterUsbReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(usbEventReceiver)
        } catch (_: IllegalArgumentException) {
        }
        receiverRegistered = false
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
