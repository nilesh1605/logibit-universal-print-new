package com.logibit.universalprint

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
import android.os.Build
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shared USB Printer Class permission, identification and transfer utilities. */
internal object UsbTransport {
    private const val TAG = "LogibitPrint"
    private const val ACTION_USB_PERMISSION = "com.logibit.universalprint.USB_PERMISSION"

    /**
     * Resolve the currently attached device and retry transient openDevice(null)
     * results. Android can deliver permission for a device object just as the OTG
     * connection is reconnecting; use the live device from deviceList each time.
     */
    private fun openDeviceWithRetry(manager: UsbManager, requested: UsbDevice): UsbDeviceConnection {
        var lastWasNull = false
        for (attempt in 1..4) {
            val live = manager.deviceList.values.firstOrNull {
                it.deviceName == requested.deviceName ||
                    (it.vendorId == requested.vendorId && it.productId == requested.productId)
            }
            if (live == null) {
                lastWasNull = true
                Log.w(TAG, "USB printer not present in device list (attempt $attempt/4)")
            } else if (!manager.hasPermission(live)) {
                throw IllegalStateException("USB access permission is no longer available. Unplug and reconnect the printer, then approve access.")
            } else {
                try {
                    val connection = manager.openDevice(live)
                    if (connection != null) {
                        Log.i(TAG, "USB device opened on attempt $attempt/4")
                        return connection
                    }
                    lastWasNull = true
                    Log.w(TAG, "UsbManager.openDevice returned null (attempt $attempt/4)")
                } catch (t: SecurityException) {
                    throw IllegalStateException("Android revoked USB access while opening the printer. Reconnect and approve the USB prompt.", t)
                }
            }
            if (attempt < 4) Thread.sleep(350L * attempt)
        }
        val detail = if (lastWasNull) {
            "Android still could not open the USB device after 4 attempts. Unplug the OTG adapter, reconnect the printer, close other printer apps, and try again."
        } else {
            "The USB printer disconnected while opening. Check the OTG cable and reconnect."
        }
        throw IllegalStateException(detail)
    }

    fun openWithPermission(context: Context, manager: UsbManager, device: UsbDevice): UsbDeviceConnection {
        if (manager.hasPermission(device)) {
            return openDeviceWithRetry(manager, device)
        }
        val latch = CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == ACTION_USB_PERMISSION) {
                    granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    latch.countDown()
                }
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") context.registerReceiver(receiver, filter)
        try {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(
                context, device.deviceId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            manager.requestPermission(device, pending)
            if (!latch.await(45, TimeUnit.SECONDS)) {
                throw IllegalStateException("USB permission request timed out. Unlock your phone and approve the USB access prompt.")
            }
            if (!granted) throw IllegalStateException("USB printer permission was denied.")
        } finally {
            try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        }
        // Permission can be granted while the OTG device is briefly re-enumerating.
        // Re-resolve the live device and retry openDevice instead of failing immediately.
        return openDeviceWithRetry(manager, device)
    }

    fun findPrinterInterfaceAndBulkOut(device: UsbDevice): Pair<UsbInterface, UsbEndpoint> {
        val printerInterface = (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER }
            ?: throw IllegalStateException("No USB Printer Class interface was found on this device.")
        val outEndpoint = (0 until printerInterface.endpointCount).map { printerInterface.getEndpoint(it) }
            .firstOrNull {
                it.direction == UsbConstants.USB_DIR_OUT &&
                    it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
            }
            ?: throw IllegalStateException("The USB printer has no bulk OUT endpoint.")
        return printerInterface to outEndpoint
    }

    /** IEEE-1284 Device ID control request (USB Printer Class GET_DEVICE_ID). */
    fun readIeee1284Id(connection: UsbDeviceConnection, intf: UsbInterface): String {
        val header = ByteArray(2)
        val n = connection.controlTransfer(0xA1, 0, 0, intf.id, header, 2, 1500)
        if (n < 2) return ""
        val length = ((header[0].toInt() and 0xff) shl 8) or (header[1].toInt() and 0xff)
        if (length < 2 || length > 4096) return ""
        val data = ByteArray(length)
        val got = connection.controlTransfer(0xA1, 0, 0, intf.id, data, length, 1500)
        return if (got > 2) String(data, 2, got - 2, Charsets.US_ASCII).trim('\u0000', ' ') else ""
    }

    fun commandLanguages(deviceId: String): List<String> =
        Regex("CMD:([^;]+)", RegexOption.IGNORE_CASE).find(deviceId)
            ?.groupValues?.get(1)?.split(',', ' ')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()

    /**
     * USB Printer Class GET_PORT_STATUS: bit 5 = paper empty, bit 4 = selected,
     * bit 3 = not-error. If a device does not implement status, permit the
     * bounded data transfer; if it reports a real fault, do not blindly send.
     */
    private fun waitForPrinterReady(connection: UsbDeviceConnection, intf: UsbInterface) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val status = ByteArray(1)
        var lastStatus: Int? = null
        while (System.nanoTime() < deadline) {
            val count = connection.controlTransfer(0xA1, 1, 0, intf.id, status, 1, 1000)
            if (count != 1) {
                Log.i(TAG, "Printer does not provide USB port status; continuing with bounded transfer")
                return
            }
            val value = status[0].toInt() and 0xff
            lastStatus = value
            val selected = (value and 0x10) != 0
            val noError = (value and 0x08) != 0
            val paperPresent = (value and 0x20) == 0
            // Some printer firmware reports the USB paper-empty bit inaccurately,
            // even when paper is loaded. Do not block the job on this advisory bit:
            // the printer can accept the data and hold it until paper is available.
            if (selected && noError) {
                if (!paperPresent) Log.w(TAG, "USB status reports paper empty; continuing because this bit can be unreliable")
                return
            }
            if (!noError) {
                throw IllegalStateException("Printer reports an error. Check its status light, paper path, and any paper jam. USB transfer was not started.")
            }
            Thread.sleep(200)
        }
        val value = lastStatus
        if (value == null) return
        val issue = when {
            (value and 0x20) != 0 -> "Printer reports paper empty. Add paper and clear the printer's error light."
            (value and 0x08) == 0 -> "Printer reports an error. Clear the printer's error light or paper jam."
            (value and 0x10) == 0 -> "Printer is not selected/ready. Check its power and status light."
            else -> "Printer did not become ready."
        }
        throw IllegalStateException("$issue USB transfer was not started.")
    }

    /** Issue USB Printer Class SOFT_RESET to clear endpoint stalls and queued USB data. */
    private fun softReset(connection: UsbDeviceConnection, intf: UsbInterface): Boolean {
        return try {
            val result = connection.controlTransfer(0x21, 2, 0, intf.id, null, 0, 2000)
            Log.w(TAG, "USB printer soft-reset request returned $result")
            result >= 0
        } catch (t: Throwable) {
            Log.w(TAG, "USB printer soft reset failed", t)
            false
        }
    }
    /**
     * Bounded USB transfer. The interface is always released, including on timeout/error.
     * Reuses the original payload rather than allocating a new byte array for every chunk.
     */
    fun sendJob(
        connection: UsbDeviceConnection,
        printerInterface: UsbInterface,
        outEndpoint: UsbEndpoint,
        payload: ByteArray
    ) {
        require(payload.isNotEmpty()) { "The printer payload is empty." }
        if (!connection.claimInterface(printerInterface, true)) {
            throw IllegalStateException("Could not claim the USB printer interface. Close other apps using this printer and retry.")
        }
        try {
            waitForPrinterReady(connection, printerInterface)
            Log.i(TAG, "Sending ${payload.size} bytes over USB")
            var offset = 0
            var consecutiveTimeouts = 0
            var resetRetryUsed = false
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
            while (offset < payload.size) {
                if (System.nanoTime() >= deadline) {
                    throw IllegalStateException("USB transfer timed out at byte $offset of ${payload.size}.")
                }
                val length = minOf(4 * 1024, payload.size - offset)
                val sent = connection.bulkTransfer(outEndpoint, payload, offset, length, 5_000)
                if (sent <= 0) {
                    consecutiveTimeouts++
                    if (consecutiveTimeouts >= 3) {
                        if (offset == 0 && !resetRetryUsed) {
                            resetRetryUsed = true
                            Log.w(TAG, "USB stalled before sending data; resetting printer interface and retrying once")
                            softReset(connection, printerInterface)
                            waitForPrinterReady(connection, printerInterface)
                            consecutiveTimeouts = 0
                            continue
                        }
                        // If any bytes have already been accepted, do not resend the
                        // whole document automatically: that could duplicate/garble pages.
                        if (offset > 0) softReset(connection, printerInterface)
                        throw IllegalStateException(
                            "USB printer stopped accepting data at byte $offset of ${payload.size}. " +
                                "The USB interface was reset. Retry the job after checking printer status and OTG power."
                        )
                    }
                    Thread.sleep(100L * consecutiveTimeouts)
                    continue
                }
                consecutiveTimeouts = 0
                offset += sent
            }
            Log.i(TAG, "USB transfer finished: $offset bytes")
        } finally {
            try {
                connection.releaseInterface(printerInterface)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not release USB printer interface", t)
            }
        }
    }
}
