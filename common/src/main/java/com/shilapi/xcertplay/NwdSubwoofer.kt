package com.shilapi.xcertplay

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * Subwoofer level of NWD head units, chosen on an ESP32 at one of the head unit's USB ports.
 *
 * The ESP32 (for example the VW Touch Adapter equalizer bridge) prints `@SUB <0..15>` lines on its
 * CP210x USB serial port. DiPlay sets that level the way the head unit's DSP app does
 * (com.nwd.dsp, Output -> Sub): `IKernelFeature.setNewDspAudio(8, [crossover mode, 1, level])` on
 * the bound service com.nwd.kernel/.service.KernelService. The kernel forwards it to the MCU and
 * also updates the outputs that follow the sub. Confirmed by ear on an Eonon DQ2611S (Android 12,
 * CarkitKernelService) in December 2026. It runs while DiPlay runs; the head unit closes DiPlay in
 * the background.
 */
internal object NwdSubwoofer {
    const val KERNEL_PACKAGE = "com.nwd.kernel"
    private const val KERNEL_ACTION = "com.nwd.kernel.service.KernelService"
    private const val DESCRIPTOR = "com.nwd.kernel.aidl.IKernelFeature"
    /** `IKernelFeature.Stub.TRANSACTION_setNewDspAudio(byte, byte[])` of CarkitKernelService. */
    private const val TX_SET_NEW_DSP_AUDIO = 46
    private const val TYPE_OUTPUT_LEVEL: Byte = 8
    /** Settings.System key of the active crossover preset; the DSP app sends it as the first byte. */
    private const val CROSSOVER_MODE = "fenpin_mode"
    private const val TAG = "DiPlay-NwdSub"

    private var appContext: Context? = null
    private var kernel: IBinder? = null
    private var kernelBound = false
    private var reader: Cp210xLineReader? = null
    private var receiverRegistered = false
    private var pendingLevel: Int? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            synchronized(this@NwdSubwoofer) {
                val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
                if (descriptor != DESCRIPTOR) {
                    // Another firmware may number its transactions differently: never guess.
                    Log.w(TAG, "kernel service has interface $descriptor, subwoofer control stays off")
                    return
                }
                kernel = binder
                val level = pendingLevel ?: return
                pendingLevel = null
                sendLocked(level)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(this@NwdSubwoofer) { kernel = null }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> closeReaderIfGone(context)
                // Attached, or the permission dialog was answered: open the port if it is allowed now.
                else -> start(context)
            }
        }
    }

    fun available(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(KERNEL_PACKAGE, 0) }.isSuccess

    /** DiPlay started, or the ESP32 was plugged in: listen to it when the setting is on. */
    @Synchronized
    fun start(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!AirPlayPersistence.loadNwdSubwoofer(ctx) || !available(ctx)) {
            stopLocked()
            return
        }
        registerReceiverLocked(ctx)
        bindKernelLocked(ctx)
        openReaderLocked(ctx)
    }

    /** CarPlay stops and the process may end with it. */
    @Synchronized
    fun stop() = stopLocked()

    /** The driver switched the setting: start or stop listening now. */
    fun onSettingChanged(context: Context) = start(context)

    private fun stopLocked() {
        reader?.close()
        reader = null
        pendingLevel = null
        val ctx = appContext ?: return
        if (kernelBound) runCatching { ctx.unbindService(connection) }
        kernelBound = false
        kernel = null
        if (receiverRegistered) runCatching { ctx.unregisterReceiver(usbReceiver) }
        receiverRegistered = false
    }

    private fun registerReceiverLocked(ctx: Context) {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(permissionAction(ctx))
        }
        // The system sends attach and detach; the receiver only re-checks state, so a forged
        // broadcast cannot open a port DiPlay has no permission for.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            ctx.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun bindKernelLocked(ctx: Context) {
        if (kernelBound) return
        kernelBound = runCatching {
            ctx.bindService(Intent(KERNEL_ACTION).setPackage(KERNEL_PACKAGE), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!kernelBound) Log.w(TAG, "kernel service not bound")
    }

    private fun openReaderLocked(ctx: Context) {
        if (reader != null) return
        val usb = ctx.getSystemService(UsbManager::class.java) ?: return
        val device = usb.deviceList.values.firstOrNull(Cp210xLineReader::matches) ?: return
        if (!usb.hasPermission(device)) {
            val intent = Intent(permissionAction(ctx)).setPackage(ctx.packageName)
            usb.requestPermission(device, PendingIntent.getBroadcast(ctx, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            return
        }
        val usbConnection = usb.openDevice(device) ?: return
        reader = Cp210xLineReader.open(device, usbConnection, ::onLevel, ::onReaderStopped)
        Log.i(TAG, if (reader != null) "listening to ${device.deviceName}" else "port not opened")
    }

    @Synchronized
    private fun closeReaderIfGone(context: Context) {
        val current = reader ?: return
        val usb = context.getSystemService(UsbManager::class.java) ?: return
        if (usb.deviceList.values.none { it.deviceName == current.device.deviceName }) {
            current.close()
            reader = null
        }
    }

    @Synchronized
    private fun onReaderStopped(stopped: Cp210xLineReader) {
        if (reader === stopped) reader = null
    }

    /** A `@SUB` line arrived on the reader thread. */
    @Synchronized
    private fun onLevel(level: Int) {
        if (kernel == null) {
            // Sent once the service connects; only the newest level matters.
            pendingLevel = level
            appContext?.let(::bindKernelLocked)
            return
        }
        sendLocked(level)
    }

    private fun sendLocked(level: Int) {
        val binder = kernel ?: return
        val ctx = appContext ?: return
        val mode = runCatching { Settings.System.getInt(ctx.contentResolver, CROSSOVER_MODE, 0) }.getOrDefault(0)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeByte(TYPE_OUTPUT_LEVEL)
            data.writeByteArray(NwdSubwooferLines.command(mode, level))
            binder.transact(TX_SET_NEW_DSP_AUDIO, data, reply, 0)
            reply.readException()
            Log.i(TAG, "subwoofer level $level")
        } catch (e: Exception) {
            Log.w(TAG, "level $level not sent: ${e.javaClass.simpleName}")
            kernel = null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun permissionAction(ctx: Context) = "${ctx.packageName}.NWD_SUBWOOFER_USB_PERMISSION"
}

/** Splits the ESP32's serial output into lines and picks the `@SUB <level>` commands. */
internal class NwdSubwooferLines {
    private val line = StringBuilder()
    private var overflow = false

    /** Levels of the complete `@SUB` lines in the first [length] bytes, oldest first. */
    fun feed(bytes: ByteArray, length: Int): List<Int> {
        var levels: MutableList<Int>? = null
        for (i in 0 until length.coerceAtMost(bytes.size)) {
            val c = bytes[i].toInt() and 0xFF
            when {
                c == '\n'.code -> {
                    if (!overflow) parse(line)?.let { (levels ?: ArrayList<Int>(1).also { l -> levels = l }).add(it) }
                    line.setLength(0)
                    overflow = false
                }
                c == '\r'.code -> Unit
                line.length >= MAX_LINE -> overflow = true
                else -> line.append(c.toChar())
            }
        }
        return levels ?: emptyList()
    }

    companion object {
        const val MAX_LEVEL = 15
        private const val SUB_CHANNEL: Byte = 1
        private const val PREFIX = "@SUB "
        /** The ESP32 also logs; a longer line is noise and is dropped up to its end. */
        private const val MAX_LINE = 160

        /** The level of a `@SUB <0..15>` line, or null for any other line. */
        fun parse(line: CharSequence): Int? {
            val text = line.trim()
            if (!text.startsWith(PREFIX)) return null
            return text.substring(PREFIX.length).trim().toIntOrNull()?.takeIf { it in 0..MAX_LEVEL }
        }

        /** `setNewDspAudio` data of the DSP app's Sub slider: crossover mode, channel 1, level. */
        fun command(mode: Int, level: Int): ByteArray =
            byteArrayOf(mode.toByte(), SUB_CHANNEL, level.coerceIn(0, MAX_LEVEL).toByte())
    }
}

/**
 * A Silicon Labs CP210x USB serial port (the CP2102 of ESP32 dev boards) at 115200 baud 8N1,
 * read on its own thread. DTR and RTS stay untouched: on ESP32 boards they drive EN and IO0,
 * and changing them would reset the board.
 */
internal class Cp210xLineReader private constructor(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val input: UsbEndpoint,
    private val onLevel: (Int) -> Unit,
    private val onStopped: (Cp210xLineReader) -> Unit,
) {
    @Volatile private var running = true
    private val thread = Thread(::readLoop, "DiPlay-NwdSubSerial")

    /** Ends the reader; closing the connection also ends a read that is waiting. Never blocks. */
    fun close() {
        running = false
        connection.close()
    }

    private fun readLoop() {
        val lines = NwdSubwooferLines()
        val buffer = ByteArray(BUFFER_BYTES)
        var quickFailures = 0
        while (running) {
            val started = SystemClock.elapsedRealtime()
            val count = connection.bulkTransfer(input, buffer, buffer.size, READ_TIMEOUT_MILLIS)
            if (count < 0) {
                // A timeout waits; a detached or broken port fails at once, again and again.
                quickFailures = if (SystemClock.elapsedRealtime() - started < READ_TIMEOUT_MILLIS / 2) quickFailures + 1 else 0
                if (quickFailures >= MAX_QUICK_FAILURES) break
                continue
            }
            quickFailures = 0
            for (level in lines.feed(buffer, count)) onLevel(level)
        }
        running = false
        onStopped(this)
    }

    companion object {
        private const val VENDOR_SILABS = 0x10C4
        private const val PRODUCT_CP210X = 0xEA60
        private const val REQUEST_TYPE_OUT = 0x41
        private const val IFC_ENABLE = 0x00
        private const val SET_LINE_CTL = 0x03
        private const val SET_BAUDRATE = 0x1E
        private const val UART_ENABLE = 0x0001
        private const val LINE_8N1 = 0x0800
        private const val BAUD = 115_200
        private const val CONTROL_TIMEOUT_MILLIS = 1_000
        private const val READ_TIMEOUT_MILLIS = 250
        private const val BUFFER_BYTES = 512
        private const val MAX_QUICK_FAILURES = 20

        fun matches(device: UsbDevice): Boolean = device.vendorId == VENDOR_SILABS && device.productId == PRODUCT_CP210X

        /** Configures the port and starts reading; null (and [connection] closed) when that fails. */
        fun open(
            device: UsbDevice,
            connection: UsbDeviceConnection,
            onLevel: (Int) -> Unit,
            onStopped: (Cp210xLineReader) -> Unit,
        ): Cp210xLineReader? {
            val ready = runCatching {
                val usbInterface = device.getInterface(0)
                if (!connection.claimInterface(usbInterface, true)) return@runCatching null
                val input = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint).firstOrNull {
                    it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN
                } ?: return@runCatching null
                val index = usbInterface.id
                val baud = byteArrayOf(BAUD.toByte(), (BAUD shr 8).toByte(), (BAUD shr 16).toByte(), (BAUD shr 24).toByte())
                val configured = control(connection, IFC_ENABLE, UART_ENABLE, index, null) &&
                    control(connection, SET_LINE_CTL, LINE_8N1, index, null) &&
                    control(connection, SET_BAUDRATE, 0, index, baud)
                if (configured) input else null
            }.getOrNull()
            if (ready == null) {
                connection.close()
                return null
            }
            return Cp210xLineReader(device, connection, ready, onLevel, onStopped).also { it.thread.start() }
        }

        private fun control(connection: UsbDeviceConnection, request: Int, value: Int, index: Int, data: ByteArray?): Boolean =
            connection.controlTransfer(REQUEST_TYPE_OUT, request, value, index, data, data?.size ?: 0, CONTROL_TIMEOUT_MILLIS) >= 0
    }
}
