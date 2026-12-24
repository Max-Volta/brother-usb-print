package com.custom.brotherusbprint

import android.content.*
import android.graphics.*
import android.hardware.usb.*
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var statusTv: TextView
    private lateinit var detailTv: TextView
    private lateinit var modeHintTv: TextView
    private lateinit var permBtn: Button
    private lateinit var testBtn: Button
    private lateinit var pickBtn: Button
    private lateinit var toolsBox: LinearLayout
    private lateinit var previewIv: ImageView
    private lateinit var layoutTv: TextView
    private lateinit var widthBar: SeekBar
    private lateinit var tileSw: SwitchCompat
    private lateinit var mirrorSw: SwitchCompat
    private lateinit var rotateSw: SwitchCompat
    private lateinit var cutSw: SwitchCompat
    private lateinit var printImgBtn: Button

    private var sourceBmp: Bitmap? = null
    private var previewBmp: Bitmap? = null
    private var busy = false
    private var reg = false
    private val exec = Executors.newSingleThreadExecutor()

    private val pickImg = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) loadImage(uri)
    }

    private val usbRx = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbPrinterTransport.ACTION_USB_PERMISSION) {
                val d = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                val ok = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) ||
                    (d != null && usbManager.hasPermission(d))
                toast(if (ok) "USB permission granted." else "USB permission denied.")
            }
            refreshStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()
        handleUsbIntent(intent)
        refreshStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
        refreshStatus()
    }

    override fun onStart() { super.onStart(); registerRx(); refreshStatus() }
    override fun onStop() { super.onStop(); unregisterRx() }

    override fun onDestroy() {
        super.onDestroy()
        exec.shutdownNow()
        previewIv.setImageDrawable(null)
        previewBmp?.recycle()
        sourceBmp?.recycle()
    }

    private fun lp(w: Int = -1, h: Int = -2, mt: Int = 0, mb: Int = 0, me: Int = 0, wt: Float = 0f) =
        LinearLayout.LayoutParams(w, h, wt).apply { topMargin = mt; bottomMargin = mb; marginEnd = me }

    private fun btn(t: String, click: () -> Unit) = Button(this).apply { text = t; setOnClickListener { click() } }

    private fun sw(t: String, on: Boolean = false, cb: (Boolean) -> Unit) =
        SwitchCompat(this).apply { text = t; isChecked = on; setOnCheckedChangeListener { _, v -> cb(v) } }

    private fun tv(t: String = "", sp: Float = 14f, bold: Boolean = false) = TextView(this).apply {
        text = t
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun toast(m: String, long: Boolean = false) =
        Toast.makeText(this, m, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(18); setPadding(p, p, p, p)
        }
        statusTv = tv(sp = 15f, bold = true).apply { setPadding(0, dp(8), 0, dp(2)) }
        detailTv = tv(sp = 13f).apply { setPadding(0, 0, 0, dp(12)) }
        val photoOn = PrintModePrefs.isPhotoDitherEnabled(this)
        val ditherSw = sw("Photo / Grayscale Mode", photoOn) {
            PrintModePrefs.setPhotoDitherEnabled(this, it); updateModeHint(it)
        }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setTypeface(typeface, Typeface.BOLD) }
        modeHintTv = tv(sp = 12f).apply { setPadding(0, dp(2), 0, dp(14)) }
        updateModeHint(photoOn)

        permBtn = btn("Request USB Permission") {
            val d = UsbPrinterTransport.findSupportedPrinters(usbManager).firstOrNull()
            if (d == null) toast("No USB printer detected.") else UsbPrinterTransport.requestPermission(this, usbManager, d)
        }
        val settingsBtn = btn("Open Android Print Settings") { startActivity(Intent(Settings.ACTION_PRINT_SETTINGS)) }
        testBtn = btn("Print Test Page") { printTestPage() }
        val div = View(this).apply { setBackgroundColor(Color.rgb(210, 210, 210)) }
        pickBtn = btn("Pick Image or Logo to Print") { pickImg.launch("image/*") }

        toolsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        previewIv = ImageView(this).apply {
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.rgb(235, 235, 235)); val p = dp(8); setPadding(p, p, p, p)
        }
        layoutTv = tv(sp = 14f, bold = true).apply { setPadding(0, 0, 0, dp(6)) }
        widthBar = SeekBar(this).apply {
            max = 75; progress = 35
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { refreshPreview() }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(10)) }
        for ((lbl, pr) in listOf("2.5\" ACEO" to 20, "4.0\"" to 35, "6.0\"" to 55, "Max" to 75)) {
            val b = btn(lbl) { widthBar.progress = pr; refreshPreview() }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) }
            presets.addView(b, lp(0, -2, me = dp(4), wt = 1f))
        }
        tileSw = sw("Tile to Fill 8.5×11 Page") { refreshPreview() }
        mirrorSw = sw("Mirror (Flip Horizontal)") { refreshPreview() }
        rotateSw = sw("Rotate 90°") { refreshPreview() }
        cutSw = sw("Dashed Cut Lines") { refreshPreview() }
        printImgBtn = btn("Print Image Sheet") { printImageSheet() }

        toolsBox.addView(previewIv, lp(-1, dp(340), mt = dp(6), mb = dp(10)))
        toolsBox.addView(layoutTv, lp())
        toolsBox.addView(widthBar, lp())
        toolsBox.addView(presets, lp())
        toolsBox.addView(tileSw, lp())
        toolsBox.addView(mirrorSw, lp())
        toolsBox.addView(rotateSw, lp())
        toolsBox.addView(cutSw, lp())
        toolsBox.addView(printImgBtn, lp(mt = dp(12)))

        root.addView(tv("Brother HL-2240 USB Print", 20f, true))
        root.addView(statusTv)
        root.addView(detailTv)
        root.addView(ditherSw, lp())
        root.addView(modeHintTv, lp())
        root.addView(permBtn, lp(mb = dp(10)))
        root.addView(settingsBtn, lp(mb = dp(10)))
        root.addView(testBtn, lp(mb = dp(10)))
        root.addView(div, lp(-1, dp(1), mt = dp(8), mb = dp(14)))
        root.addView(tv("Image & Logo Sizer / Tiler (8.5\" × 11\")", 17f, true).apply { setPadding(0, 0, 0, dp(8)) })
        root.addView(pickBtn, lp(mb = dp(10)))
        root.addView(toolsBox, lp())
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun cfg() = ImageSheetComposer.SheetConfig(
        ((0.5f + widthBar.progress * 0.1f) * 10f).roundToInt() / 10f,
        tileSw.isChecked, mirrorSw.isChecked, rotateSw.isChecked, cutSw.isChecked
    )

    private fun loadImage(uri: Uri) {
        pickBtn.isEnabled = false; pickBtn.text = "Loading image..."
        exec.execute {
            val bmp = try { ImageSheetComposer.loadNormalizedBitmap(this, uri) } catch (_: Throwable) { null }
            runOnUiThread {
                pickBtn.isEnabled = !busy; pickBtn.text = "Pick Different Image / Logo"
                if (bmp == null) { toast("Could not load selected image."); return@runOnUiThread }
                sourceBmp?.recycle(); sourceBmp = bmp
                toolsBox.visibility = View.VISIBLE
                refreshPreview(); refreshStatus()
            }
        }
    }

    private fun refreshPreview() {
        val src = sourceBmp ?: return
        val c = cfg()
        val l = ImageSheetComposer.computeLayout(src, c)
        layoutTv.text = String.format(
            Locale.US, "Tile: %.2f\" × %.2f\"  |  Grid: %d × %d (%d %s)",
            l.tileWidthIn, l.tileHeightIn, l.cols, l.rows, l.totalCopies, if (l.totalCopies == 1) "copy" else "copies"
        )
        val next = ImageSheetComposer.renderSheet(src, c, 50, true)
        previewIv.setImageBitmap(next)
        previewBmp?.recycle(); previewBmp = next
    }

    private fun printImageSheet() {
        val src = sourceBmp ?: return
        val dev = readyDevice() ?: return
        val c = cfg(); val dither = PrintModePrefs.isPhotoDitherEnabled(this)
        setBusy(true, false)
        exec.execute {
            val sheet = ImageSheetComposer.renderSheet(src, c, ImageSheetComposer.PRINT_DPI, false)
            try {
                val pcl = PclRasterEncoder.encode(sheet, PclRasterEncoder.PAPER_SIZE_LETTER, dither)
                UsbPrinterTransport.sendPayload(usbManager, dev, pcl)
                val n = ImageSheetComposer.computeLayout(src, c).totalCopies
                runOnUiThread { toast("Sent ${n}× (${pcl.size / 1024} KB — ${if (dither) "Photo" else "Logo"} mode).", true) }
            } catch (t: Throwable) {
                runOnUiThread { toast("Print failed: ${t.message}", true) }
            } finally {
                sheet.recycle(); runOnUiThread { setBusy(false, false) }
            }
        }
    }

    private fun printTestPage() {
        val dev = readyDevice() ?: return
        val dither = PrintModePrefs.isPhotoDitherEnabled(this)
        setBusy(true, true)
        exec.execute {
            val bmp = makeTestPage(dev, dither)
            try {
                val pcl = PclRasterEncoder.encode(bmp, PclRasterEncoder.PAPER_SIZE_LETTER, dither)
                UsbPrinterTransport.sendPayload(usbManager, dev, pcl)
                runOnUiThread { toast("Test page sent (${pcl.size / 1024} KB).", true) }
            } catch (t: Throwable) {
                runOnUiThread { toast("Test print failed: ${t.message}", true) }
            } finally {
                bmp.recycle(); runOnUiThread { setBusy(false, true) }
            }
        }
    }

    private fun readyDevice(): UsbDevice? {
        val d = UsbPrinterTransport.findSupportedPrinters(usbManager).firstOrNull()
        if (d == null) { toast("No USB printer connected."); refreshStatus(); return null }
        if (!usbManager.hasPermission(d)) { UsbPrinterTransport.requestPermission(this, usbManager, d); return null }
        return d
    }

    private fun setBusy(b: Boolean, isTest: Boolean) {
        busy = b; pickBtn.isEnabled = !b
        testBtn.text = if (b && isTest) "Printing Test Page..." else "Print Test Page"
        printImgBtn.text = if (b && !isTest) "Printing Image Sheet..." else "Print Image Sheet"
        refreshStatus()
    }

    private fun updateModeHint(photo: Boolean) {
        modeHintTv.text = if (photo) "Active: Photo / Grayscale Mode — smooth halftones for photos & PDFs."
        else "Active: Solid Black / Logo Mode — razor-sharp 100% solid fills, zero dots."
        modeHintTv.setTextColor(if (photo) Color.rgb(21, 101, 192) else Color.rgb(55, 71, 79))
    }

    private fun handleUsbIntent(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val d = IntentCompat.getParcelableExtra(i, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
        if (UsbPrinterTransport.isSupportedPrinter(d) && !usbManager.hasPermission(d)) {
            UsbPrinterTransport.requestPermission(this, usbManager, d)
        }
    }

    private fun refreshStatus() {
        val d = UsbPrinterTransport.findSupportedPrinters(usbManager).firstOrNull()
        if (d == null) {
            statusTv.text = "Status: Printer Not Detected"; statusTv.setTextColor(Color.rgb(180, 35, 24))
            detailTv.text = "Connect Brother HL-2240 (04F9:0045) via USB OTG and power it on."
            permBtn.isEnabled = false; testBtn.isEnabled = false; printImgBtn.isEnabled = false
            return
        }
        val ok = usbManager.hasPermission(d)
        val rdy = ok && UsbPrinterTransport.findPrinterBulkOut(d) != null && !busy
        statusTv.text = if (ok) "Status: Ready (${UsbPrinterTransport.displayNameFor(d)})" else "Status: Permission Required"
        statusTv.setTextColor(if (ok) Color.rgb(18, 128, 56) else Color.rgb(181, 108, 0))
        detailTv.text = String.format(Locale.US, "VID/PID: 0x%04X / 0x%04X  •  %s", d.vendorId, d.productId, d.deviceName)
        permBtn.isEnabled = !ok && !busy; testBtn.isEnabled = rdy; printImgBtn.isEnabled = rdy && sourceBmp != null
    }

    private fun makeTestPage(dev: UsbDevice, dither: Boolean): Bitmap {
        val w = 2550; val h = 3300
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp).apply { drawColor(Color.WHITE) }
        val st = Paint().apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 10f }
        c.drawRect(150f, 150f, w - 150f, h - 150f, st)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 96f; typeface = Typeface.DEFAULT_BOLD }
        val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 52f; typeface = Typeface.MONOSPACE }
        c.drawText("BROTHER USB PRINT TEST PAGE", 240f, 340f, tp)
        c.drawLine(240f, 410f, w - 240f, 410f, st)
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        var y = 460f
        for (line in listOf("Device: ${UsbPrinterTransport.displayNameFor(dev)}", "Mode:   ${if (dither) "Photo / Grayscale" else "Solid Black / Logo"}", "Time:   $ts")) {
            y += 85f; c.drawText(line, 240f, y, bp)
        }
        val shades = intArrayOf(0, 64, 128, 192, 224)
        val sw = (w - 480f) / shades.size
        val fl = Paint().apply { style = Paint.Style.FILL }
        val top = y + 120f
        for (i in shades.indices) { fl.color = Color.rgb(shades[i], shades[i], shades[i]); c.drawRect(240f + i * sw, top, 240f + (i + 1) * sw, top + 120f, fl) }
        c.drawRect(240f, top, w - 240f, top + 120f, st)
        return bmp
    }

    private fun registerRx() {
        if (reg) return
        val f = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbPrinterTransport.ACTION_USB_PERMISSION)
        }
        ContextCompat.registerReceiver(this, usbRx, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        reg = true
    }

    private fun unregisterRx() {
        if (!reg) return
        try { unregisterReceiver(usbRx) } catch (_: IllegalArgumentException) {}
        reg = false
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
