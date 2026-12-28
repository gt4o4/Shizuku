package moe.shizuku.manager.adb

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The port of wireless debugging on this phone, found by trying: adbd asks the kernel for any port, and Android
 * tells an app neither that nor, without a network, where to look.
 */
object AdbPort {

    /** The ports that Linux hands out by itself. */
    private val range = 32768..60999
    private val local = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private const val WORKERS = 4

    /** A quarter of a second where it is on, two seconds where nothing says so. */
    fun find(): Int? {
        val found = LinkedBlockingQueue<Int>()
        taken().forEach { port ->
            thread(name = "adb-port-$port") { if (isWirelessDebugging(port)) found.put(port) }
        }
        return found.poll(2, TimeUnit.SECONDS)
    }

    /** A port that somebody has cannot be had again. To ask that is ten times as fast as to knock at each. */
    private fun taken(): List<Int> {
        val taken = ConcurrentLinkedQueue<Int>()
        (0 until WORKERS).map { worker ->
            thread(name = "adb-ports-$worker") {
                for (port in range.first + worker..range.last step WORKERS) {
                    val socket = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
                    try {
                        Os.bind(socket, local, port)
                    } catch (used: ErrnoException) {
                        taken.add(port)
                    } finally {
                        Os.close(socket)
                    }
                }
            }
        }.forEach { it.join() }
        return taken.toList()
    }

    /** adbd's first word there is "encrypt first", which nothing else says to one that greets it as adb does. */
    private fun isWirelessDebugging(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(local, port), 500)
            socket.soTimeout = 1500
            socket.getOutputStream().write(
                AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::").toByteArray()
            )
            val answer = ByteArray(4)
            var got = 0
            while (got < 4) {
                val n = socket.getInputStream().read(answer, got, 4 - got)
                if (n < 0) return false
                got += n
            }
            ByteBuffer.wrap(answer).order(ByteOrder.LITTLE_ENDIAN).int == AdbProtocol.A_STLS
        }
    } catch (silent: Exception) {
        false
    }
}
