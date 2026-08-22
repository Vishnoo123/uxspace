package com.uxspace.glasses

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build

/**
 * Finds the VITURE glasses on USB and opens a connection to them.
 *
 * The glasses expose two things over USB-C: a DisplayPort video stream (handled elsewhere)
 * and a USB device for control + IMU. The native SDK needs a file descriptor for that USB
 * device — obtained here from [UsbDeviceConnection.getFileDescriptor] — plus the product id.
 */
class GlassesUsb(
    private val context: Context,
    private val onOpened: (device: UsbDevice, connection: UsbDeviceConnection) -> Unit,
    private val onDenied: () -> Unit,
) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private var registered = false

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val device = intent.usbDevice() ?: return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val connection = if (granted) usbManager.openDevice(device) else null
            if (connection != null) onOpened(device, connection) else onDenied()
        }
    }

    /**
     * The connected VITURE glasses' USB device, or `null` if none is attached.
     *
     * A model this build knows wins over an unknown one, so a familiar pair of
     * glasses is still preferred when something else on the same vendor id is
     * plugged in as well.
     */
    fun find(): UsbDevice? {
        val candidates = usbManager.deviceList.values.filter(::isVitureDevice)
        return candidates.firstOrNull(::isKnownModel) ?: candidates.firstOrNull()
    }

    /**
     * Open [device], requesting USB permission if needed. The result is delivered to
     * `onOpened` / `onDenied` — synchronously if permission is already held, otherwise after
     * the user answers the system dialog.
     */
    fun open(device: UsbDevice) {
        registerReceiver()
        if (usbManager.hasPermission(device)) {
            val connection = usbManager.openDevice(device)
            if (connection != null) onOpened(device, connection) else onDenied()
            return
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName),
            flags,
        )
        usbManager.requestPermission(device, pending)
    }

    fun release() {
        if (registered) {
            runCatching { context.unregisterReceiver(permissionReceiver) }
            registered = false
        }
    }

    private fun registerReceiver() {
        if (registered) return
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(permissionReceiver, filter)
        }
        registered = true
    }

    @Suppress("DEPRECATION")
    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.uxspace.USB_PERMISSION"

        /** VITURE's USB vendor id. */
        private const val VITURE_VID = 0x35CA

        /**
         * Known glasses product ids, kept for documentation and for preferring a
         * familiar model when several VITURE devices are attached.
         *
         * Not used as an allow-list. Upstream filtered on exactly this set, which
         * silently rejected a Pro 2 XR (`0x1301`) even though the manifest's
         * device filter matches on vendor id alone — the glasses were attached,
         * the display worked, and head tracking stayed off with nothing but
         * "no VITURE glasses found on USB" to go on. Every new model would have
         * needed a code change to be recognised.
         */
        private val KNOWN_GLASSES_PIDS = setOf(
            0x1011, 0x1013, 0x1015, 0x1017, 0x101B, // Viture One / Lite
            0x1019, 0x101D,                         // Viture Pro
            0x1301,                                 // Viture Pro 2 XR
            0x1121, 0x1131, 0x1141, 0x1151,         // Luma / Luma Pro
            0x1101, 0x1104,                         // Luma Ultra
            0x1201, 0x1211,                         // Beast
        )

        /**
         * VITURE product ids that are not glasses and must not be opened as such.
         * The Beast ships a separate USB audio device on the same vendor id
         * (`35ca:1102`, "VITURE Microphone"); claiming its interface would fail
         * and take the real device's turn with it.
         */
        private val NON_GLASSES_PIDS = setOf(0x1102)

        /**
         * Any VITURE device that is not known to be something else. The driver
         * decides whether it can speak to it, which is the honest place for that
         * decision — it knows the protocol, this class only knows the bus.
         */
        fun isVitureDevice(device: UsbDevice): Boolean =
            device.vendorId == VITURE_VID && device.productId !in NON_GLASSES_PIDS

        /** True for a model this build has actually been seen to work with. */
        fun isKnownModel(device: UsbDevice): Boolean =
            device.vendorId == VITURE_VID && device.productId in KNOWN_GLASSES_PIDS

        /** Whether VITURE glasses are currently attached over USB. */
        fun isConnected(context: Context): Boolean {
            val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: return false
            return usb.deviceList.values.any(::isVitureDevice)
        }

        /**
         * The USB product id of the attached glasses, or 0 for none.
         *
         * Which pair it is decides the field of view, and the field of view
         * cannot be worked out any other way: there is no sensor pointed at the
         * virtual image and nothing on the wire that reports it. The id is the
         * only thing that says which lenses are in front of somebody's eyes.
         *
         * Logged on every connection even when unrecognised, because the ids of
         * the models nobody here has plugged in are exactly what the driver's
         * table is missing.
         */
        fun attachedProductId(context: Context): Int {
            val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: return 0
            return usb.deviceList.values.firstOrNull(::isVitureDevice)?.productId ?: 0
        }
    }
}
