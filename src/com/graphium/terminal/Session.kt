package com.graphium.terminal

/** One shell session: an emulator fed by a termd connection. UI thread only. */
class Session(val id: Int, private val onUpdate: (Session) -> Unit) {
    var exitCode: Int? = null
    var error: String? = null
    val emulator = TerminalEmulator(24, 80, { send(it.toByteArray()) }, { onUpdate(this) })
    private val client = TermdClient(
        onData = { data, len -> emulator.feed(data, len) },
        onExit = { code ->
            exitCode = code
            val msg = "\r\n[session ended, exit $code]\r\n".toByteArray()
            emulator.feed(msg, msg.size)
        },
        onError = {
            error = it
            val msg = "\r\n[$it]\r\n".toByteArray()
            emulator.feed(msg, msg.size)
        },
    )

    fun start() = client.start(emulator.rows, emulator.cols)

    fun send(bytes: ByteArray) {
        if (exitCode == null && error == null) client.write(bytes)
    }

    fun resize(rows: Int, cols: Int) {
        emulator.resize(rows, cols)
        client.resize(rows, cols)
    }

    fun close() = client.close()
}
