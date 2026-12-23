package dev.kennymonster.logirgb

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Native Android USB-host implementation of the small HID++ 2.0 subset
 * needed by the wired G515 TKL. The original Go transport is Linux hidraw;
 * this implementation uses Android's public USB Host API instead.
 */
class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private lateinit var colorInput: EditText
    private lateinit var controls: LinearLayout
    private val worker = Executors.newSingleThreadExecutor()
    private var connection: UsbDeviceConnection? = null
    private var hidInterface: UsbInterface? = null
    private var input: UsbEndpoint? = null
    private var output: UsbEndpoint? = null
    private var deviceIndex = 0xFF
    private var softwareId = 0x0E
    private var rgbFeature = 0
    private var zoneCount = 0
    private var staticEffectIndex = -1
    private val permissionAction = "dev.kennymonster.logirgb.USB_PERMISSION"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permissionAction) return
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (device != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                connectAndDiscover(device)
            } else {
                show("USB permission was not granted.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 24)
        }
        status = TextView(this).apply { textSize = 16f; text = "Connect the wired G515 TKL, then scan USB." }
        colorInput = EditText(this).apply {
            hint = "Hex color, e.g. FF8000"
            setSingleLine(true)
            setText("FF8000")
        }
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(Button(this).apply { text = "Scan / connect G515"; setOnClickListener { scanDevices() } })
        root.addView(status)
        root.addView(TextView(this).apply { text = "Custom color (RRGGBB)" })
        root.addView(colorInput)
        root.addView(Button(this).apply {
            text = "Apply custom color"
            setOnClickListener { applyColorFromField() }
        })
        root.addView(controls)
        setContentView(ScrollView(this).apply { addView(root) })
        registerReceiver(usbReceiver, IntentFilter(permissionAction), Context.RECEIVER_NOT_EXPORTED)
        scanDevices()
    }

    private fun show(message: String) {
        runOnUiThread { status.text = message }
    }

    private fun scanDevices() {
        val devices = usbManager.deviceList.values.toList()
        if (devices.isEmpty()) {
            show("No USB devices detected. Check the USB-C adapter and keyboard cable.")
            return
        }
        val g515 = devices.firstOrNull { it.vendorId == 0x046D && it.productId == 0xC358 }
        if (g515 == null) {
            show(devices.joinToString("\n") { "%04X:%04X  %s".format(it.vendorId, it.productId, it.deviceName) } +
                "\n\nG515 TKL not found. Expected USB ID 046D:C358.")
            return
        }
        if (usbManager.hasPermission(g515)) connectAndDiscover(g515) else {
            show("G515 found. Waiting for Android USB permission…")
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(permissionAction).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(g515, pi)
        }
    }

    private fun connectAndDiscover(device: UsbDevice) {
        worker.execute {
            closeConnection()
            val opened = usbManager.openDevice(device)
            if (opened == null) {
                show("Android found the G515 but could not open it. Try reconnecting the USB cable.")
                return@execute
            }
            var chosen: UsbInterface? = null
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass != UsbConstants.USB_CLASS_HID) continue
                for (j in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(j)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                    }
                }
                if (inEp != null && outEp != null) { chosen = intf; break }
            }
            if (chosen == null || inEp == null || outEp == null || !opened.claimInterface(chosen, true)) {
                opened.close()
                show("G515 detected, but Android did not expose a usable HID interrupt IN/OUT pair.\n" +
                    "This device/adapter may require a different USB interface.")
                return@execute
            }
            connection = opened
            hidInterface = chosen
            input = inEp
            output = outEp
            show("G515 connected. Discovering HID++ 2.0 RGB features…")
            try {
                val featureReply = transact(0x00, 0x00, 0x80, 0x71)
                rgbFeature = featureReply[0].toInt() and 0xFF
                if (rgbFeature == 0) throw IllegalStateException("Keyboard did not advertise RGBEffects (0x8071).")
                val zones = transact(rgbFeature, 0x00, 0xFF, 0xFF, 0x00)
                zoneCount = zones[2].toInt() and 0xFF
                if (zoneCount < 1) throw IllegalStateException("No controllable RGB zones were reported.")
                val zoneInfo = transact(rgbFeature, 0x00, 0x00, 0xFF, 0x00)
                val effectCount = zoneInfo[4].toInt() and 0xFF
                staticEffectIndex = -1
                val effects = mutableListOf<String>()
                for (i in 0 until effectCount) {
                    val e = transact(rgbFeature, 0x00, 0x00, i, 0x00)
                    val id = ((e[2].toInt() and 0xFF) shl 8) or (e[3].toInt() and 0xFF)
                    effects.add("0x%04X".format(id))
                    if (id == 0x0001) staticEffectIndex = i
                }
                if (staticEffectIndex < 0) throw IllegalStateException("The keyboard did not list the static RGB effect.")
                show("G515 ready! HID++ RGBEffects found. Zones: $zoneCount. Effects: ${effects.joinToString()}.")
                runOnUiThread { addColorButtons() }
            } catch (e: Exception) {
                show("USB connected, but HID++ discovery failed: ${e.message}\n" +
                    "Keep the keyboard connected directly and try Scan / connect again.")
            }
        }
    }

    /**
     * HID++ long-report transaction. Request layout:
     * 11, device-index, feature-index, function|software-id, 16 parameter bytes.
     */
    @Synchronized
    private fun transact(feature: Int, function: Int, vararg params: Int): ByteArray {
        val conn = connection ?: throw IllegalStateException("USB connection is closed.")
        val inEndpoint = input ?: throw IllegalStateException("No HID IN endpoint.")
        val outEndpoint = output ?: throw IllegalStateException("No HID OUT endpoint.")
        val request = ByteArray(20)
        request[0] = 0x11
        request[1] = deviceIndex.toByte()
        request[2] = feature.toByte()
        request[3] = ((function shl 4) or (softwareId and 0x0F)).toByte()
        for (i in params.indices) {
            if (i >= 16) throw IllegalArgumentException("Too many HID++ parameters.")
            request[4 + i] = params[i].toByte()
        }
        val wrote = conn.bulkTransfer(outEndpoint, request, request.size, 1000)
        if (wrote < 0) throw IllegalStateException("USB HID write failed (code $wrote).")
        val buffer = ByteArray(64)
        val deadline = System.currentTimeMillis() + 2200
        while (System.currentTimeMillis() < deadline) {
            val n = conn.bulkTransfer(inEndpoint, buffer, buffer.size, 350)
            if (n < 4) continue
            val report = buffer.copyOf(n)
            if ((report[1].toInt() and 0xFF) != deviceIndex) continue
            val feat = report[2].toInt() and 0xFF
            val fn = report[3].toInt() and 0xFF
            if (feat == 0xFF && n >= 6 && (report[3].toInt() and 0xFF) == feature &&
                (report[4].toInt() and 0xFF) == (request[3].toInt() and 0xFF)) {
                throw IllegalStateException("HID++ device error 0x%02X".format(report[5].toInt() and 0xFF))
            }
            if (feat == feature && fn == (request[3].toInt() and 0xFF)) {
                return ByteArray(16).also { System.arraycopy(report, 4, it, 0, minOf(16, n - 4)) }
            }
        }
        throw IllegalStateException("Timed out waiting for HID++ reply (feature 0x%02X, function %d).".format(feature, function))
    }

    private fun addColorButtons() {
        controls.removeAllViews()
        val colors = listOf(
            "Red" to 0xFF0000, "Green" to 0x00FF00, "Blue" to 0x0000FF,
            "Purple" to 0x8000FF, "Orange" to 0xFF8000, "White" to 0xFFFFFF,
            "Off" to 0x000000
        )
        controls.addView(TextView(this).apply { text = "Quick colors"; textSize = 18f })
        for ((name, color) in colors) {
            controls.addView(Button(this).apply {
                text = name
                setOnClickListener { applyStaticColor(color) }
            }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun applyColorFromField() {
        val raw = colorInput.text.toString().trim().removePrefix("#")
        val color = raw.toLongOrNull(16)
        if (color == null || raw.length != 6) {
            show("Enter exactly six hexadecimal digits, such as FF8000.")
            return
        }
        applyStaticColor(color.toInt())
    }

    private fun applyStaticColor(color: Int) {
        worker.execute {
            try {
                if (connection == null || rgbFeature == 0 || staticEffectIndex < 0) {
                    throw IllegalStateException("Connect the G515 first.")
                }
                // G515 RGBEffects SetZoneEffect: zone, effect index, 10-byte
                // parameter block, persistence/host flag. The static effect
                // stores RGB in bytes 0..2 and expects byte 3 = 0x02.
                for (zone in 0 until zoneCount) {
                    transact(rgbFeature, 0x01, zone, staticEffectIndex,
                        (color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF,
                        0x02, 0, 0, 0, 0, 0, 0x01)
                }
                show("Applied #${"%06X".format(color)} to all $zoneCount G515 lighting zone(s).")
            } catch (e: Exception) {
                show("Could not change lighting: ${e.message}")
            }
        }
    }

    private fun closeConnection() {
        try {
            val old = connection
            if (old != null) {
                hidInterface?.let { old.releaseInterface(it) }
                old.close()
            }
        } catch (_: Exception) {}
        connection = null
        hidInterface = null
        input = null
        output = null
        rgbFeature = 0
        zoneCount = 0
        staticEffectIndex = -1
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: IllegalArgumentException) {}
        worker.execute { closeConnection() }
        worker.shutdown()
        super.onDestroy()
    }
}
