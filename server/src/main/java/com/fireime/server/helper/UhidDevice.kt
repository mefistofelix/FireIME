package com.fireime.server.helper

import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One virtual HID device backed by its own /dev/uhid file descriptor.
 * Must run with access to /dev/uhid (the adb "shell" user has it via the uhid group).
 */
class UhidDevice(
    val id: Int,
    kind: Int,
    name: String,
    uniq: String,
    private val onOutput: (Int, ByteArray) -> Unit,
) {
    companion object {
        private const val UHID_DESTROY = 1
        private const val UHID_OUTPUT = 6
        private const val UHID_GET_REPORT = 9
        private const val UHID_GET_REPORT_REPLY = 10
        private const val UHID_CREATE2 = 11
        private const val UHID_INPUT2 = 12
        private const val UHID_SET_REPORT = 13
        private const val UHID_SET_REPORT_REPLY = 14
        private const val EVENT_SIZE = 4376
        private const val EIO = 5
    }

    private val fd: FileDescriptor = Os.open("/dev/uhid", OsConstants.O_RDWR or OsConstants.O_CLOEXEC, 0)
    @Volatile private var alive = true
    private val writeLock = Any()

    init {
        val spec = HidDescriptors.spec(kind)
        val b = ByteBuffer.allocate(EVENT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(UHID_CREATE2)
        putFixed(b, name, 128)
        putFixed(b, "fireime/$id", 64)
        putFixed(b, uniq, 64)
        b.putShort(spec.descriptor.size.toShort())
        b.putShort(spec.bus.toShort())
        b.putInt(spec.vendor)
        b.putInt(spec.product)
        b.putInt(spec.version)
        b.putInt(0)
        b.put(spec.descriptor)
        write(b.array(), EVENT_SIZE)
        Thread({ readLoop() }, "uhid-$id").apply { isDaemon = true }.start()
    }

    private fun putFixed(b: ByteBuffer, s: String, size: Int) {
        val raw = s.toByteArray(Charsets.UTF_8)
        val n = minOf(raw.size, size - 1)
        b.put(raw, 0, n)
        b.position(b.position() + (size - n))
    }

    private fun write(data: ByteArray, len: Int) {
        synchronized(writeLock) {
            var off = 0
            while (off < len) off += Os.write(fd, data, off, len - off)
        }
    }

    fun input(report: ByteArray) {
        if (!alive) return
        val b = ByteBuffer.allocate(6 + report.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(UHID_INPUT2)
        b.putShort(report.size.toShort())
        b.put(report)
        write(b.array(), b.capacity())
    }

    fun destroy() {
        if (!alive) return
        alive = false
        try {
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(UHID_DESTROY)
            write(b.array(), 4)
        } catch (_: Exception) {
        }
        try { Os.close(fd) } catch (_: Exception) {}
    }

    private fun readLoop() {
        val buf = ByteArray(EVENT_SIZE)
        val pfd = StructPollfd().apply { fd = this@UhidDevice.fd; events = OsConstants.POLLIN.toShort() }
        while (alive) {
            try {
                if (Os.poll(arrayOf(pfd), 500) <= 0) continue
                val n = Os.read(fd, buf, 0, EVENT_SIZE)
                if (n < 4) continue
                val b = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
                when (b.getInt(0)) {
                    UHID_OUTPUT -> {
                        val size = b.getShort(4 + 4096).toInt() and 0xFFFF
                        onOutput(id, buf.copyOfRange(4, 4 + size.coerceAtMost(4096)))
                    }
                    UHID_GET_REPORT -> {
                        val reqId = b.getInt(4)
                        val r = ByteBuffer.allocate(4 + 4 + 2 + 2).order(ByteOrder.LITTLE_ENDIAN)
                        r.putInt(UHID_GET_REPORT_REPLY); r.putInt(reqId); r.putShort(EIO.toShort()); r.putShort(0)
                        write(r.array(), r.capacity())
                    }
                    UHID_SET_REPORT -> {
                        val reqId = b.getInt(4)
                        val r = ByteBuffer.allocate(4 + 4 + 2).order(ByteOrder.LITTLE_ENDIAN)
                        r.putInt(UHID_SET_REPORT_REPLY); r.putInt(reqId); r.putShort(0)
                        write(r.array(), r.capacity())
                    }
                }
            } catch (e: Exception) {
                if (alive) System.err.println("uhid $id read error: $e")
                break
            }
        }
    }
}
