package de.leicraftmc.leicraftclient.client.discord

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import de.leicraftmc.leicraftclient.client.LeiCraftClient
import java.io.EOFException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Talks to the desktop Discord app's local IPC pipe and keeps the activity
 * shown there in step with what the game queues up.
 *
 * The protocol is Discord's documented IPC: each frame is an int32 little
 * endian opcode, an int32 payload length and a JSON payload, exchanged over a
 * Windows named pipe (`\\.\pipe\\discord-ipc-0..9`) or a Unix domain socket
 * (`$XDG_RUNTIME_DIR/discord-ipc-0..9`). Only the desktop app provides that
 * pipe -- Discord in a browser has no Rich Presence -- so until it shows up
 * the mod simply is "not connected" and keeps retrying in the background.
 *
 * All pipe I/O happens on this object's own threads: game-side code only
 * calls [setActivity] with the activity JSON it wants (or null to clear) and
 * never blocks on Discord. [start] spawns a pump thread that connects, sends
 * recent activity and reconnects; a reader thread per connection answers
 * Discord's pings and notices when the pipe breaks.
 *
 * Windows named pipes are full duplex -- reads and writes on one handle,
 * which `RandomAccessFile` provides, do not share state the way they would on
 * a file. Writes are serialized between the pump, the reader (its pongs) and
 * [stop]; reads run only on the one reader thread, unsynchronized.
 */
object DiscordIpc {

    /** IPC opcodes, numbered as in `discord-rpc` and the IPC documentation. */
    const val OP_HANDSHAKE: Int = 0
    const val OP_FRAME: Int = 1
    const val OP_CLOSE: Int = 2
    const val OP_PING: Int = 3
    const val OP_PONG: Int = 4

    /** Discord listens on pipes 0..9. */
    const val PIPE_COUNT: Int = 10

    private const val HEADER_BYTES = 8

    /** A payload absurdly large is a desynchronization, not an activity. */
    private const val MAX_FRAME_BYTES = 1024 * 1024

    /** How often the pump looks for fresh activity while connected. */
    private const val LOOP_MILLIS = 500L

    /** How long to wait between pipe probes while Discord is not there. */
    private const val RETRY_MILLIS = 15_000L

    private val logger = LeiCraftClient.LOGGER

    /** This process id, part of every command frame. */
    private val pid: Long by lazy { ProcessHandle.current().pid() }

    @Volatile private var running = false
    @Volatile private var appId = ""
    @Volatile private var fatal = false
    @Volatile private var announcedMissing = false

    /** The activity to show; null means "clear". */
    @Volatile private var activity: JsonObject? = null
    @Volatile private var fresh = false

    /** Guards [connection]. */
    private val lock = Any()
    private var connection: Connection? = null

    // -- game side ------------------------------------------------------------

    /**
     * Starts talking to Discord, if that is not already happening. Calling it
     * again with a changed app id reconnects.
     */
    fun start(newAppId: String) {
        if (newAppId.isBlank()) return
        appId = newAppId
        if (running) return
        running = true
        fatal = false
        announcedMissing = false
        Thread({ pumpLoop() }, "LeiCraftClient Discord RPC").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Queues the activity to show; null clears it. The next pump pass sends
     * it, and a reconnect re-sends the latest activity, so presence survives
     * Discord restarting.
     */
    fun setActivity(newActivity: JsonObject?) {
        activity = newActivity
        fresh = true
    }

    /**
     * Stops and closes. A clear is sent best effort first, so Discord drops
     * the presence instead of waiting for the pipe to time out.
     */
    fun stop() {
        running = false
        synchronized(lock) {
            connection?.let { conn ->
                runCatching { conn.pipe.sendCommand("CLEAR_ACTIVITY", null) }
                conn.close()
            }
            connection = null
            activity = null
            fresh = false
        }
    }

    // -- pump and reader ------------------------------------------------------

    private fun pumpLoop() {
        var lastAttempt = 0L
        while (running) {
            if (fatal) {
                running = false
                return
            }
            val currentAppId = appId
            // A config change reconnects right away rather than on the retry timer.
            synchronized(lock) { connection?.takeIf { it.appId != currentAppId } }?.let {
                lastAttempt = 0
                drop(it)
            }
            if (synchronized(lock) { connection } == null) {
                val now = System.currentTimeMillis()
                if (now - lastAttempt >= RETRY_MILLIS) {
                    lastAttempt = now
                    connect(currentAppId)
                }
                sleep()
                continue
            }
            if (fresh) {
                fresh = false
                val conn = synchronized(lock) { connection } ?: continue
                val current = activity
                runCatching {
                    conn.pipe.sendCommand(if (current != null) "SET_ACTIVITY" else "CLEAR_ACTIVITY", current)
                }.onFailure { drop(conn) }
            }
            sleep()
        }
    }

    /** Probes the known pipe locations and connects to the first answer. */
    private fun connect(appId: String) {
        for (path in pipePaths()) {
            if (!running) return
            val pipe = try {
                openPipe(path)
            } catch (e: IOException) {
                continue
            }
            val conn = Connection(pipe, appId)
            try {
                pipe.send(OP_HANDSHAKE, handshake(appId).toString())
            } catch (e: IOException) {
                pipe.close()
                continue
            }
            synchronized(lock) { connection = conn }
            Thread({ readLoop(conn) }, "LeiCraftClient Discord RPC reader").apply {
                isDaemon = true
                start()
            }
            // Re-show whatever the game last wanted; app id changes and
            // reconnects both want that.
            runCatching {
                val current = activity
                if (current != null) conn.pipe.sendCommand("SET_ACTIVITY", current)
            }
            announcedMissing = false
            logger.info("Discord Rich Presence connected (app {})", appId)
            return
        }
        if (announcedMissing) {
            logger.debug("Discord is not running; will keep retrying")
        } else {
            announcedMissing = true
            logger.info("Discord not detected; rich presence appears once the desktop app is running")
        }
    }

    private fun readLoop(conn: Connection) {
        try {
            while (true) {
                val frame = conn.pipe.receive() ?: break
                when (frame.opcode) {
                    OP_PING -> conn.pipe.send(OP_PONG, frame.payload)
                    OP_CLOSE -> {
                        handleClose(frame)
                        break
                    }
                    OP_FRAME -> logError(frame)
                }
            }
        } catch (e: IOException) {
            // Discord exited or the pipe broke; the pump reconnects.
        }
        drop(conn)
    }

    /** [close] is idempotent; double closes between reader, pump and stop are fine. */
    private fun drop(conn: Connection) {
        synchronized(lock) {
            if (connection === conn) {
                conn.close()
                connection = null
            }
        }
    }

    private fun sleep() {
        runCatching { Thread.sleep(LOOP_MILLIS) }
    }

    /** Logs a CLOSE frame; a rejected app id stops the retry loop for good. */
    private fun handleClose(frame: Frame) {
        val message = runCatching { JsonParser.parseString(frame.payload).asJsonObject }
            .getOrNull()
            ?.get("message")
            ?.takeIf { it.isJsonPrimitive }?.asString
        if (message != null && message.contains("client id", ignoreCase = true)) {
            fatal = true
            running = false
            logger.warn("Discord rejected the app id ({}); check discordAppId in the config", message)
        } else {
            logger.info("Discord closed the RPC pipe: {}", message ?: "(unknown reason)")
        }
    }

    private fun logError(frame: Frame) {
        val root = runCatching { JsonParser.parseString(frame.payload).asJsonObject }.getOrNull() ?: return
        if ("ERROR" == root.get("evt")?.takeIf { it.isJsonPrimitive }?.asString) {
            val message = root.getAsJsonObject("data")?.get("message")?.asString
            logger.warn("Discord rejected the activity: {}", message ?: root)
        }
    }

    // -- frames ---------------------------------------------------------------

    data class Frame(val opcode: Int, val payload: String)

    /** The handshake: protocol version 1 under this client id. */
    fun handshake(appId: String): JsonObject = JsonObject().apply {
        addProperty("v", 1)
        addProperty("client_id", appId)
    }

    /** A command frame, `SET_ACTIVITY` or `CLEAR_ACTIVITY`; [activity] rides in `args`. */
    fun command(cmd: String, activity: JsonObject?, nonce: String, pid: Long): JsonObject = JsonObject().apply {
        addProperty("nonce", nonce)
        addProperty("cmd", cmd)
        add("args", JsonObject().apply {
            addProperty("pid", pid)
            activity?.let { add("activity", it) }
        })
    }

    /** Header plus payload, with both ints little endian. */
    fun encodeFrame(opcode: Int, payload: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(opcode).putInt(payload.size).put(payload)
        return buffer.array()
    }

    /** Parses an encoded frame; null when it is short or clipped. */
    fun decodeFrame(frame: ByteArray): Frame? {
        if (frame.size < HEADER_BYTES) return null
        val header = ByteBuffer.wrap(frame, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val opcode = header.int
        val length = header.int
        if (length < 0 || frame.size - HEADER_BYTES < length) return null
        return Frame(opcode, String(frame, HEADER_BYTES, length, StandardCharsets.UTF_8))
    }

    // -- pipes ----------------------------------------------------------------

    /**
     * Where Discord's pipe lives: `\\.\pipe\discord-ipc-0..9` on Windows; on
     * Unix, `discord-ipc-0..9` under the runtime dir, falling back to the temp
     * dirs, exactly the search the official client libraries do.
     */
    fun pipePaths(
        osName: String = System.getProperty("os.name") ?: "",
        env: (String) -> String? = System::getenv,
    ): List<String> {
        if (osName.lowercase().contains("win")) {
            return (0 until PIPE_COUNT).map { "\\\\.\\pipe\\discord-ipc-$it" }
        }
        val dirs = listOf("XDG_RUNTIME_DIR", "TMPDIR", "TMP", "TEMP")
            .mapNotNull { env(it) }
            .map { it.trim().trimEnd('/') }
            .plus("/tmp")
            .filter { it.isNotEmpty() }
            .distinct()
        return dirs.flatMap { dir -> (0 until PIPE_COUNT).map { "$dir/discord-ipc-$it" } }
    }

    private fun openPipe(path: String): Pipe =
        if (path.startsWith("\\\\")) WindowsPipe(path) else UnixPipe(path)

    /** One connection worth of pipe, blocking reads and writes. */
    private interface Pipe {
        fun send(opcode: Int, payload: String)
        fun receive(): Frame?
        fun close()
    }

    private fun Pipe.sendCommand(cmd: String, activity: JsonObject?) {
        send(OP_FRAME, command(cmd, activity, nonce(), pid).toString())
    }

    private fun nonce(): String = UUID.randomUUID().toString()

    private class Connection(val pipe: Pipe, val appId: String) {
        fun close() = pipe.close()
    }

    private class WindowsPipe(path: String) : Pipe {
        private val file = RandomAccessFile(path, "rw")

        override fun send(opcode: Int, payload: String) = synchronized(this) {
            file.write(encodeFrame(opcode, payload.toByteArray(StandardCharsets.UTF_8)))
        }

        override fun receive(): Frame? {
            val header = ByteArray(HEADER_BYTES)
            try {
                file.readFully(header)
                val length = lengthOf(header)
                val payload = ByteArray(length)
                file.readFully(payload)
                return Frame(opcodeOf(header), String(payload, StandardCharsets.UTF_8))
            } catch (e: EOFException) {
                return null
            }
        }

        override fun close() {
            synchronized(this) { runCatching { file.close() } }
        }
    }

    private class UnixPipe(path: String) : Pipe {
        private val channel = SocketChannel.open(StandardProtocolFamily.UNIX)

        init {
            channel.connect(UnixDomainSocketAddress.of(path))
        }

        override fun send(opcode: Int, payload: String) = synchronized(this) {
            val buffer = ByteBuffer.wrap(encodeFrame(opcode, payload.toByteArray(StandardCharsets.UTF_8)))
            while (buffer.hasRemaining()) channel.write(buffer)
        }

        override fun receive(): Frame? {
            val header = ByteBuffer.allocate(HEADER_BYTES)
            try {
                if (!readFully(header)) return null
                header.flip()
                val length = lengthOf(header.array())
                val payload = ByteBuffer.allocate(length)
                if (!readFully(payload)) return null
                return Frame(opcodeOf(header.array()), String(payload.array(), StandardCharsets.UTF_8))
            } catch (e: IOException) {
                return null
            }
        }

        private fun readFully(buffer: ByteBuffer): Boolean {
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) return false
            }
            return true
        }

        override fun close() {
            synchronized(this) { runCatching { channel.close() } }
        }
    }

    private fun lengthOf(header: ByteArray): Int {
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val length = buffer.getInt(4)
        if (length < 0 || length > MAX_FRAME_BYTES) throw IOException("implausible frame length $length")
        return length
    }

    private fun opcodeOf(header: ByteArray): Int = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
}