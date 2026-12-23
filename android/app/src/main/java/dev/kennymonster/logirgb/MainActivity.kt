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
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var usbManager: UsbManager
    private lateinit var status: TextView
    private var connection: UsbDeviceConnection? = null
    private val permissionAction = "dev.kennymonster.logirgb.USB_PERMISSION"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != permissionAction) return
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (device != null && granted) inspectDevice(device)
            else status.text = "USB permission was not granted."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        status = TextView(this).apply {
            textSize = 16f
            text = "Connect your Logitech G515 using USB-C, then scan."
        }
        val scan = Button(this).apply {
            text = "Scan USB devices"
            setOnClickListener { scanDevices() }
        }
        layout.addView(scan)
        layout.addView(status)
        setContentView(ScrollView(this).apply { addView(layout) })
        registerReceiver(usbReceiver, IntentFilter(permissionAction), Context.RECEIVER_NOT_EXPORTED)
        scanDevices()
    }

    private fun scanDevices() {
        val devices = usbManager.deviceList.values.toList()
        if (devices.isEmpty()) {
            status.text = "No USB devices detected. Check the USB-C connection and adapter."
            return
        }
        val g515 = devices.firstOrNull { it.vendorId == 0x046D && it.productId == 0xC358 }
        if (g515 == null) {
            status.text = devices.joinToString("\n\n") {
                "USB device: ${it.deviceName}\nVID:PID %04X:%04X".format(it.vendorId, it.productId)
            } + "\n\nG515 TKL not found (expected 046D:C358)."
            return
        }
        status.text = "Logitech G515 TKL detected (046D:C358).\nRequesting USB permission…"
        if (usbManager.hasPermission(g515)) inspectDevice(g515) else {
            val intent = PendingIntent.getBroadcast(
                this, 0, Intent(permissionAction).setPackage(packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(g515, intent)
        }
    }

    private fun inspectDevice(device: UsbDevice) {
        connection?.close()
        val opened = usbManager.openDevice(device)
        if (opened == null) {
            status.text = "G515 detected, but Android could not open the USB device."
            return
        }
        val details = StringBuilder("G515 TKL detected!\nUSB: 046D:C358\n")
        details.append("Interfaces: ${device.interfaceCount}\n")
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            details.append("\nInterface $i: class=${intf.interfaceClass}, subclass=${intf.interfaceSubclass}\n")
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                details.append("  Endpoint ${ep.address}: ")
                details.append(if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT")
                details.append(", type=${ep.type}, maxPacket=${ep.maxPacketSize}\n")
            }
        }
        val hidInterface = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
        if (hidInterface == null) {
            details.append("\nNo HID interface exposed to Android.")
            opened.close()
        } else if (opened.claimInterface(hidInterface, true)) {
            connection = opened
            details.append("\nHID interface claimed successfully.")
            details.append("\nNext step: implement HID++ 2.0 report transport.")
        } else {
            details.append("\nAndroid could not claim the HID interface.")
            opened.close()
        }
        status.text = details.toString()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: IllegalArgumentException) {}
        connection?.close()
        connection = null
        super.onDestroy()
    }
}
