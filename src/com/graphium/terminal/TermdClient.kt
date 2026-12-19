package com.graphium.terminal

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors

/** Talks to the termd daemon over /dev/socket/termd. One client is one shell session. */
class TermdClient(
    private val onData: (ByteArray, Int) -> Unit,
    private val onExit: (Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    private var socket: LocalSocket? = null
    private var out: OutputStream? = null
    @Volatile private var closed = false

    fun start(rows: Int, cols: Int, term: String = "xterm-256color", command: String = "") {
        Thread({
            try {
                val s = LocalSocket(LocalSocket.SOCKET_STREAM)
                s.connect(LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.RESERVED))
                socket = s
                out = s.outputStream
                val termBytes = term.toByteArray()
                val cmdBytes = command.toByteArray()
                val open = ByteArray(4 + termBytes.size + 1 + cmdBytes.size)
                open[0] = (rows shr 8).toByte(); open[1] = rows.toByte()
                open[2] = (cols shr 8).toByte(); open[3] = cols.toByte()
                termBytes.copyInto(open, 4)
                open[4 + termBytes.size] = 0
                if (cmdBytes.isNotEmpty()) cmdBytes.copyInto(open, 4 + termBytes.size + 1)
                sendFrame('O', open)
                readLoop(DataInputStream(s.inputStream))
            } catch (e: IOException) {
                if (!closed) main.post { onError(e.message ?: "connection failed") }
            }
        }, "termd-reader").start()
    }

    private fun readLoop(input: DataInputStream) {
        while (!closed) {
            val type = input.read()
            if (type < 0) {
                if (!closed) main.post { onError("connection closed") }
                return
            }
            val len = (input.read() shl 8) or input.read()
            val payload = ByteArray(len)
            input.readFully(payload)
            when (type.toChar()) {
                'D' -> main.post { if (!closed) onData(payload, len) }
                'X' -> {
                    val code = ((payload[0].toInt() and 0xff) shl 24) or ((payload[1].toInt() and 0xff) shl 16) or
                        ((payload[2].toInt() and 0xff) shl 8) or (payload[3].toInt() and 0xff)
                    main.post { if (!closed) onExit(code) }
                    return
                }
                'E' -> {
                    val msg = String(payload)
                    main.post { if (!closed) onError(msg) }
                    return
                }
            }
        }
    }

    private fun sendFrame(type: Char, payload: ByteArray) {
        val o = out ?: return
        val frame = ByteArray(3 + payload.size)
        frame[0] = type.code.toByte()
        frame[1] = (payload.size shr 8).toByte()
        frame[2] = payload.size.toByte()
        payload.copyInto(frame, 3)
        o.write(frame)
        o.flush()
    }

    fun write(bytes: ByteArray) {
        var off = 0
        while (off < bytes.size) {
            val n = minOf(4096, bytes.size - off)
            val chunk = bytes.copyOfRange(off, off + n)
            off += n
            writer.execute {
                try { sendFrame('D', chunk) } catch (_: IOException) {}
            }
        }
    }

    fun resize(rows: Int, cols: Int) {
        val p = byteArrayOf((rows shr 8).toByte(), rows.toByte(), (cols shr 8).toByte(), cols.toByte())
        writer.execute {
            try { sendFrame('R', p) } catch (_: IOException) {}
        }
    }

    fun close() {
        closed = true
        writer.execute { try { socket?.close() } catch (_: IOException) {} }
        writer.shutdown()
    }

    companion object {
        const val SOCKET_NAME = "termd"

        /**
         * Runs a one-shot non-interactive shell command through termd (as uid=2000 shell) and
         * returns stdout/stderr on the main thread, or null if termd is disabled/unreachable.
         */
        fun runOneShot(command: String, onDone: (String?) -> Unit) {
            val outBuf = StringBuilder()
            var finished = false
            val main = Handler(Looper.getMainLooper())
            lateinit var client: TermdClient
            val timeout = Runnable {
                if (!finished) {
                    finished = true
                    client.close()
                    onDone(outBuf.toString().ifEmpty { null })
                }
            }
            client = TermdClient(
                onData = { data, len ->
                    if (!finished) outBuf.append(String(data, 0, len, Charsets.UTF_8))
                },
                onExit = {
                    if (!finished) {
                        finished = true
                        main.removeCallbacks(timeout)
                        client.close()
                        onDone(outBuf.toString())
                    }
                },
                onError = {
                    if (!finished) {
                        finished = true
                        main.removeCallbacks(timeout)
                        client.close()
                        onDone(null)
                    }
                },
            )
            main.postDelayed(timeout, 4_000L)
            client.start(rows = 24, cols = 200, term = "dumb", command = command)
        }
    }
}
