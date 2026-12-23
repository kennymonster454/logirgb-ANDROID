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
import android.hardware.usb.UsbRequest
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/** Android USB-host HID++ 2.0 controller for the wired Logitech G515 TKL. */
class MainActivity : Activity() {
    private data class LightingCluster(val index: Int, val effectIndexes: Map<Int, Int>)

    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private lateinit var colorInput: EditText
    private lateinit var controls: LinearLayout
    private val worker = Executors.newSingleThreadExecutor()
    private var connection: UsbDeviceConnection? = null
    private var hidInterface: UsbInterface? = null
    private var input: UsbEndpoint? = null
    private var inputRequest: UsbRequest? = null
    private var clusters = emptyList<LightingCluster>()
    private var hostControlClaimed = false
    private var rgbFeature = 0
    private var profileFeature = 0
    private val deviceIndex = 0xFF
    private val softwareId = 0x0E
    private val permissionAction = "dev.kennymonster.logirgb.USB_PERMISSION"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permissionAction) return
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (device != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                connectAndDiscover(device)
            } else show("USB permission was not granted.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 24)
        }
        status = TextView(this).apply {
            textSize = 16f
            text = "Connect the wired G515 TKL, then scan USB."
        }
        colorInput = EditText(this).apply {
            hint = "Hex color, e.g. FF8000"
            setSingleLine(true)
            setText("FF8000")
        }
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(Button(this).apply {
            text = "Scan / connect G515"
            setOnClickListener { scanDevices() }
        })
        root.addView(status)
        root.addView(TextView(this).apply { text = "Color for lighting effects (RRGGBB)" })
        root.addView(colorInput)
        root.addView(Button(this).apply {
            text = "Apply static color"
            setOnClickListener { applySelectedEffect(0x01) }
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
            show(devices.joinToString("\n") {
                "%04X:%04X  %s".format(it.vendorId, it.productId, it.deviceName)
            } + "\n\nG515 TKL not found. Expected USB ID 046D:C358.")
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
                show("Android found the G515 but could not open it. Reconnect the USB cable.")
                return@execute
            }

            var chosen: UsbInterface? = null
            var inEp: UsbEndpoint? = null
            // The G515 has several HID interfaces. Its HID++ vendor interface
            // declares a 20-byte interrupt IN report (ID 0x11).
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass != UsbConstants.USB_CLASS_HID) continue
                val candidate = (0 until intf.endpointCount)
                    .map { intf.getEndpoint(it) }
                    .firstOrNull {
                        it.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                            it.direction == UsbConstants.USB_DIR_IN &&
                            it.maxPacketSize >= 20
                    }
                if (candidate != null) {
                    chosen = intf
                    inEp = candidate
                    break
                }
            }
            if (chosen == null || inEp == null || !opened.claimInterface(chosen, true)) {
                opened.close()
                show("G515 detected, but its 20-byte HID++ interrupt interface was not available.")
                return@execute
            }

            val reader = UsbRequest()
            if (!reader.initialize(opened, inEp)) {
                opened.releaseInterface(chosen)
                opened.close()
                show("Could not initialize the G515 USB input request.")
                return@execute
            }
            connection = opened
            hidInterface = chosen
            input = inEp
            inputRequest = reader

            show("G515 USB interface connected. Discovering HID++ features…")
            try {
                rgbFeature = featureIndex(0x8071)
                if (rgbFeature == 0) throw IllegalStateException("RGBEffects (0x8071) is not supported.")
                val deviceInfo = transact(rgbFeature, 0, 0xFF, 0xFF, 0x00)
                val clusterCount = deviceInfo[2].toInt() and 0xFF
                if (clusterCount < 1) throw IllegalStateException("The keyboard reported no RGB clusters.")

                val found = mutableListOf<LightingCluster>()
                val descriptions = mutableListOf<String>()
                for (cluster in 0 until clusterCount) {
                    val info = transact(rgbFeature, 0, cluster, 0xFF, 0x00)
                    // 0x8071 cluster-info response: effectsNumber is response byte 4.
                    val effectCount = info[4].toInt() and 0xFF
                    val effectIndexes = linkedMapOf<Int, Int>()
                    val effectNames = mutableListOf<String>()
                    for (i in 0 until effectCount) {
                        val effect = transact(rgbFeature, 0, cluster, i, 0x00)
                        val effectId = ((effect[2].toInt() and 0xFF) shl 8) or
                            (effect[3].toInt() and 0xFF)
                        effectIndexes[effectId] = i
                        effectNames.add(effectName(effectId))
                    }
                    if (effectIndexes.containsKey(0x0001)) {
                        found.add(LightingCluster(cluster, effectIndexes))
                    }
                    descriptions.add("Cluster $cluster: " + effectNames.joinToString())
                }
                if (found.isEmpty()) throw IllegalStateException("No fixed/static color effect was listed.")
                clusters = found
                show("G515 ready. " + found.size + " RGB cluster(s). " + descriptions.joinToString("; "))
                runOnUiThread { addLightingButtons() }
            } catch (e: Exception) {
                show("USB connected, but HID++ discovery failed: " + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun effectName(id: Int): String = when (id) {
        0x0000 -> "Off"
        0x0001 -> "Static"
        0x000A -> "Breathing"
        0x0015 -> "Color cycle"
        0x0016 -> "Wave"
        0x0017 -> "Ripple"
        else -> "Effect 0x%04X".format(id)
    }

    private fun featureIndex(featureId: Int): Int {
        val reply = transact(0x00, 0, (featureId shr 8) and 0xFF, featureId and 0xFF)
        return reply[0].toInt() and 0xFF
    }

    /**
     * HID++ is carried in HID reports. The G515 declares a 19-byte Output
     * payload for report ID 0x11 but does not require an interrupt OUT pipe.
     * Send Output with HID class SET_REPORT on endpoint zero; receive the
     * interrupt IN report asynchronously with UsbRequest.
     */
    @Synchronized
    private fun transact(feature: Int, function: Int, vararg params: Int): ByteArray {
        val conn = connection ?: throw IllegalStateException("USB connection is closed.")
        val inEndpoint = input ?: throw IllegalStateException("No HID++ IN endpoint.")
        val intf = hidInterface ?: throw IllegalStateException("No HID++ interface.")
        val reader = inputRequest ?: throw IllegalStateException("No HID++ input request.")
        require(params.size <= 16) { "Too many HID++ parameters." }

        val request = ByteArray(20)
        request[0] = 0x11
        request[1] = deviceIndex.toByte()
        request[2] = feature.toByte()
        request[3] = ((function shl 4) or (softwareId and 0x0F)).toByte()
        params.forEachIndexed { index, value -> request[4 + index] = value.toByte() }

        // SET_REPORT wValue = (Output report type 2 << 8) | report ID 0x11.
        // The report ID is carried in wValue, so control data is bytes 1..19.
        val outputData = request.copyOfRange(1, request.size)
        val wrote = conn.controlTransfer(
            0x21, 0x09, 0x0200 or 0x11, intf.id,
            outputData, 0, outputData.size, 1200
        )
        if (wrote != outputData.size) {
            throw IllegalStateException("HID SET_REPORT failed ($wrote/\${outputData.size} bytes).")
        }

        val expectedFunction = request[3].toInt() and 0xFF
        val deadline = System.currentTimeMillis() + 2500
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1).toInt()
            val buffer = ByteBuffer.allocateDirect(inEndpoint.maxPacketSize)
            if (!reader.queue(buffer)) throw IllegalStateException("Could not queue HID++ interrupt read.")
            val completed = conn.requestWait(minOf(remaining, 700).toLong())
            if (completed == null) {
                reader.cancel()
                try { conn.requestWait(100) } catch (_: Exception) { }
                continue
            }
            if (completed !== reader) continue
            val count = buffer.position()
            if (count < 6) continue
            buffer.flip()
            val frame = ByteArray(count)
            buffer.get(frame)
            if ((frame[0].toInt() and 0xFF) != 0x11 ||
                (frame[1].toInt() and 0xFF) != deviceIndex) continue

            val responseFeature = frame[2].toInt() and 0xFF
            val responseFunction = frame[3].toInt() and 0xFF
            if (responseFeature == 0xFF &&
                responseFunction == feature &&
                (frame[4].toInt() and 0xFF) == expectedFunction) {
                throw IllegalStateException("HID++ device error 0x%02X".format(frame[5].toInt() and 0xFF))
            }
            if (responseFeature == feature && responseFunction == expectedFunction) {
                return ByteArray(16).also {
                    System.arraycopy(frame, 4, it, 0, minOf(16, count - 4))
                }
            }
        }
        throw IllegalStateException(
            "Timed out waiting for HID++ reply (feature 0x%02X, function %d).".format(feature, function)
        )
    }

    private fun addLightingButtons() {
        controls.removeAllViews()
        controls.addView(TextView(this).apply { text = "Quick colors"; textSize = 18f })
        val colors = listOf(
            "Red" to 0xFF0000, "Green" to 0x00FF00, "Blue" to 0x0000FF,
            "Purple" to 0x8000FF, "Orange" to 0xFF8000, "White" to 0xFFFFFF
        )
        for ((name, color) in colors) {
            controls.addView(Button(this).apply {
                text = name
                setOnClickListener { applyStaticColor(color) }
            }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        controls.addView(TextView(this).apply { text = "Lighting effects"; textSize = 18f })
        val effects = listOf(
            "Off" to 0x0000, "Static color" to 0x0001, "Breathing" to 0x000A,
            "Color cycle" to 0x0015, "Wave" to 0x0016, "Ripple" to 0x0017
        )
        for ((name, id) in effects) {
            controls.addView(Button(this).apply {
                text = name
                setOnClickListener { applySelectedEffect(id) }
            }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun selectedColor(): Int? {
        val raw = colorInput.text.toString().trim().removePrefix("#")
        if (raw.length != 6 || raw.any { it.digitToIntOrNull(16) == null }) {
            show("Enter exactly six hexadecimal digits, such as FF8000.")
            return null
        }
        return raw.toInt(16)
    }

    private fun applyStaticColor(color: Int) = applyEffect(0x0001, color)

    private fun applySelectedEffect(effectId: Int) {
        val color = selectedColor() ?: return
        applyEffect(effectId, color)
    }

    private fun claimHostLightingControl() {
        if (hostControlClaimed) return
        profileFeature = featureIndex(0x8101)
        if (profileFeature == 0) {
            throw IllegalStateException("ProfileManagement (0x8101) was not found.")
        }
        // Hardware-tested G515 host-mode sequence.
        transact(profileFeature, 6, 0x05)
        transact(rgbFeature, 5, 0x01, 0x03, 0x04)
        hostControlClaimed = true
    }

    private fun applyEffect(effectId: Int, color: Int) {
        worker.execute {
            try {
                if (connection == null || rgbFeature == 0 || clusters.isEmpty()) {
                    throw IllegalStateException("Connect the G515 first.")
                }
                claimHostLightingControl()
                for (cluster in clusters) {
                    val effectIndex = cluster.effectIndexes[effectId]
                        ?: throw IllegalStateException("The G515 did not advertise \${effectName(effectId)}.")
                    val params = effectParameters(effectId, color)
                    // fn1: cluster, effect index, 10 parameters, persistence/power byte 0x01.
                    val payload = intArrayOf(cluster.index, effectIndex) + params + intArrayOf(0x01)
                    transact(rgbFeature, 1, *payload)
                }
                show("Applied \${effectName(effectId)} to the G515.")
            } catch (e: Exception) {
                show("Could not change lighting: " + (e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun effectParameters(effectId: Int, color: Int): IntArray {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return when (effectId) {
            0x0000 -> IntArray(10)
            0x0001 -> intArrayOf(r, g, b, 0x02, 0, 0, 0, 0, 0, 0)
            // G515 0x0A: RGB at 0..2, period at 3..4, intensity at 6.
            0x000A -> intArrayOf(r, g, b, 0x0B, 0xB8, 0, 100, 0, 0, 0)
            // 0x15: saturation at 1, period at 6..7, intensity at 8.
            0x0015 -> intArrayOf(0, 0xFF, 0, 0, 0, 0, 0x07, 0xD0, 100, 0)
            // 0x16 adds direction at byte 9; 1 is horizontal.
            0x0016 -> intArrayOf(0, 0xFF, 0, 0, 0, 0, 0x07, 0xD0, 100, 1)
            // 0x17: RGB at 0..2, saturation at 3, period at 6..7.
            0x0017 -> intArrayOf(r, g, b, 0xFF, 0, 0, 0, 0x32, 0, 0)
            else -> throw IllegalArgumentException("Unsupported G515 effect.")
        }
    }

    private fun closeConnection() {
        try {
            inputRequest?.cancel()
            inputRequest?.close()
            val old = connection
            if (old != null) {
                hidInterface?.let { old.releaseInterface(it) }
                old.close()
            }
        } catch (_: Exception) { }
        connection = null
        hidInterface = null
        input = null
        inputRequest = null
        clusters = emptyList()
        rgbFeature = 0
        profileFeature = 0
        hostControlClaimed = false
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: IllegalArgumentException) { }
        worker.execute { closeConnection() }
        worker.shutdown()
        super.onDestroy()
    }
}
