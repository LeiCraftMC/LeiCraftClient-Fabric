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
 * calls [start] and [setActivity] with the activity JSON it wants (or null to
 * clear) -- and [stop], which only flips flags, so a wedged Discord pipe can
 * never hang the caller. One pump thread runs while started; it connects,
 * sends fresh activity, drops connections Discord never answers and exits
 * once stopped, and [start] spawns a fresh one. A reader thread per
 * connection answers Discord's pings and notices when the pipe breaks; the
 * handshake reply is what marks the connection alive, so a pipe that only
 * opens but never answers does not count as connected.
 *
 * Windows named pipes are full duplex -- reads and writes on one handle,
 * which `RandomAccessFile` provides, do not share state the way they would on
 * a file. But the handle is synchronous: a read parked waiting for Discord
 * makes every concurrent write wait behind it for good, so the reader naps
 * until `length()` shows bytes buffered and only reads what is there. Writes
 * are serialized between the pump, the reader (its pongs) and the teardown
 * thread; reads run only on the one reader thread, unsynchronized. A pipe is
 * never closed under [lock], since a close waits behind a parked write.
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

    /** How long Discord may take to answer the handshake before the pipe counts as half open. */
    private const val HANDSHAKE_TIMEOUT_MILLIS = 2_000L

    /** How long the Windows reader naps between checks for buffered frames. */
    private const val POLL_MILLIS = 50L

    /** Discord's documented CLOSE code for an invalid client id (4004 is an invalid version). */
    private const val REJECTED_APP_ID_CLOSE_CODE: Int = 4000

    private val logger = LeiCraftClient.LOGGER

    /** This process id, part of every command frame. */
    private val pid: Long by lazy { ProcessHandle.current().pid() }

    @Volatile private var running = false
    @Volatile private var appId = ""

    /** The app id Discord rejected; [start] refuses it for the rest of the session. */
    @Volatile private var rejectedAppId: String? = null
    @Volatile private var announcedMissing = false

    /** The activity to show; null means "clear". */
    @Volatile private var activity: JsonObject? = null
    @Volatile private var fresh = false

    /** Guards [connection]. */
    private val lock = Any()
    private var connection: Connection? = null

    /** The pump thread while started; guarded by this object's monitor. */
    @Volatile private var pump: Thread? = null

    // -- game side ------------------------------------------------------------

    /**
     * Starts talking to Discord, if that is not already happening. An id
     * Discord rejected stays rejected, so the periodic refresh does not
     * restart the reject loop.
     */
    fun start(newAppId: String) {
        if (newAppId.isBlank() || newAppId == rejectedAppId) return
        appId = newAppId
        running = true
        ensurePump()
    }

    @Synchronized
    private fun ensurePump() {
        if (pump?.isAlive == true) return
        Thread({ pumpLoop() }, "LeiCraftClient Discord RPC").apply {
            isDaemon = true
            start()
            pump = this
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
     * Stops and closes. From the calling thread this is only flag flips: a
     * pipe write can park for good on a wedged Discord, so the clear and the
     * close run on a throwaway thread and never hang the caller -- which is
     * the render thread when the options screen toggles the setting.
     */
    fun stop() {
        running = false
        activity = null
        fresh = false
        teardownAsync()
    }

    /** Takes the connection out and clears and closes it off to the side. */
    private fun teardownAsync() {
        val conn = synchronized(lock) {
            val taken = connection
            connection = null
            taken
        } ?: return
        Thread({
            // Best effort: with the clear Discord drops the presence right
            // away, and on the pipe break otherwise.
            runCatching { conn.pipe.sendCommand("CLEAR_ACTIVITY", null) }
            conn.close()
        }, "LeiCraftClient Discord RPC teardown").apply {
            isDaemon = true
            start()
        }
    }

    // -- pump and reader ------------------------------------------------------

    private fun pumpLoop() {
        var lastAttempt = 0L
        while (true) {
            if (!pumping()) {
                // Stopped or rejected: drop a leftover connection and exit.
                // Under ensurePump's monitor, so a start() racing this either
                // keeps this loop going or spawns a fresh one.
                teardownAsync()
                synchronized(this) {
                    if (!pumping()) {
                        pump = null
                        return
                    }
                }
                continue
            }
            val conn = synchronized(lock) { connection }
            if (conn == null) {
                val now = System.currentTimeMillis()
                if (now - lastAttempt >= RETRY_MILLIS) {
                    lastAttempt = now
                    connect(appId)
                }
            } else if (!conn.ready) {
                // The pipe opened but Discord never answered the handshake; a
                // half-open pipe would swallow every write, so drop it and
                // try again later.
                if (System.currentTimeMillis() - conn.openedAt > HANDSHAKE_TIMEOUT_MILLIS) {
                    lastAttempt = System.currentTimeMillis()
                    logger.info("Discord did not answer the handshake; will retry")
                    drop(conn)
                }
            } else if (fresh) {
                fresh = false
                val current = activity
                logger.debug("Presence update: {}", current)
                runCatching {
                    conn.pipe.sendCommand(if (current != null) "SET_ACTIVITY" else "CLEAR_ACTIVITY", current)
                }.onFailure { drop(conn) }
            }
            sleep()
        }
    }

    /** Whether the pump has work: started, under an id Discord has not rejected. */
    private fun pumping(): Boolean = running && appId != rejectedAppId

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
            // A stop() that lands mid-probe would otherwise resurrect the
            // connection right after teardown, so publish under the lock only
            // while still running.
            val published = synchronized(lock) {
                if (running) {
                    connection = conn
                    true
                } else {
                    false
                }
            }
            if (!published) {
                pipe.close()
                return
            }
            Thread({ readLoop(conn) }, "LeiCraftClient Discord RPC reader").apply {
                isDaemon = true
                start()
            }
            announcedMissing = false
            // Whether Discord is really there shows in the reader, when it
            // answers the handshake.
            logger.debug("Opened Discord IPC pipe {}", path)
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
                if (frame.opcode == OP_CLOSE) {
                    handleClose(conn, frame)
                    break
                }
                alive(conn)
                when (frame.opcode) {
                    OP_PING -> conn.pipe.send(OP_PONG, frame.payload)
                    OP_FRAME -> logFrame(frame)
                }
            }
        } catch (e: IOException) {
            // Discord exited or the pipe broke; the pump reconnects.
        }
        drop(conn)
    }

    /** The first frame back proves the handshake went through; only then does the pump send activity. */
    private fun alive(conn: Connection) {
        if (conn.ready) return
        conn.ready = true
        // A new connection means Discord is showing nothing yet.
        fresh = true
        logger.info("Discord Rich Presence connected (app {})", conn.appId)
    }

    /**
     * Closes [conn] if it is still the connection, outside [lock]: a close
     * waits behind a write parked on a wedged pipe, and [stop] must never
     * wait on that.
     */
    private fun drop(conn: Connection) {
        val owned = synchronized(lock) {
            (connection === conn).also { if (it) connection = null }
        }
        if (owned) conn.close()
    }

    private fun sleep() {
        runCatching { Thread.sleep(LOOP_MILLIS) }
    }

    /** Logs a CLOSE frame; a rejected app id stops the pump for the rest of the session. */
    private fun handleClose(conn: Connection, frame: Frame) {
        val root = runCatching { JsonParser.parseString(frame.payload).asJsonObject }.getOrNull()
        val message = root?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
        // The close code is the contract; the message wording is Discord's to change.
        val code = root?.get("code")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }
        if (code == REJECTED_APP_ID_CLOSE_CODE) {
            rejectedAppId = conn.appId
            logger.warn("Discord rejected the app id ({}); check discordAppId in the config", message ?: "close code $code")
        } else {
            logger.info("Discord closed the RPC pipe: {}", message ?: "(unknown reason)")
        }
    }

    /** Logs the answers Discord sends back: rejections at warn, command acks at debug. */
    private fun logFrame(frame: Frame) {
        val root = runCatching { JsonParser.parseString(frame.payload).asJsonObject }.getOrNull() ?: return
        val evt = root.get("evt")?.takeIf { it.isJsonPrimitive }?.asString
        if (evt == "ERROR") {
            val message = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            logger.warn("Discord rejected the activity: {}", message ?: root)
        } else {
            // A SET_ACTIVITY ack is the proof the presence is really live.
            logger.debug("Discord RPC answer: {}", frame.payload)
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

    /** Parses an encoded frame; null when it is short, clipped or implausible. */
    fun decodeFrame(frame: ByteArray): Frame? {
        if (frame.size < HEADER_BYTES) return null
        val length = runCatching { lengthOf(frame) }.getOrNull() ?: return null
        if (frame.size - HEADER_BYTES < length) return null
        return Frame(opcodeOf(frame), String(frame, HEADER_BYTES, length, StandardCharsets.UTF_8))
    }

    // -- pipes ----------------------------------------------------------------

    /**
     * Where Discord's pipe lives: `\\.\pipe\discord-ipc-0..9` on Windows; on
     * Unix, `discord-ipc-0..9` under the Flatpak runtime dir, the runtime dir
     * itself, then the temp dirs -- exactly the search the official client
     * libraries do.
     */
    fun pipePaths(
        osName: String = System.getProperty("os.name") ?: "",
        env: (String) -> String? = System::getenv,
    ): List<String> {
        if (osName.lowercase().contains("win")) {
            return (0 until PIPE_COUNT).map { "\\\\.\\pipe\\discord-ipc-$it" }
        }
        val runtimeDir = env("XDG_RUNTIME_DIR")?.trim()?.trimEnd('/').orEmpty()
        val dirs = buildList {
            // The Flatpak sandbox exposes Discord's pipes under its app dir,
            // and the official client libraries look there first.
            if (runtimeDir.isNotEmpty()) {
                add("$runtimeDir/app/com.discordapp.Discord")
                add(runtimeDir)
            }
            addAll(listOf("TMPDIR", "TMP", "TEMP").mapNotNull { env(it)?.trim()?.trimEnd('/') })
            add("/tmp")
        }.filter { it.isNotEmpty() }.distinct()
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

    /** One connection; [ready] flips once Discord answers, so a half-open pipe never looks connected. */
    private class Connection(val pipe: Pipe, val appId: String) {
        @Volatile var ready = false
        val openedAt = System.currentTimeMillis()

        fun close() = pipe.close()
    }

    /**
     * The synchronous handle Windows hands `RandomAccessFile` serializes its
     * I/O: a read parked waiting for Discord makes every concurrent write
     * wait behind it for good -- verified against a live Discord -- and the
     * reader would otherwise sit in `readFully` for most of its life. So it
     * naps until `length()`, which on a named pipe reports the bytes waiting,
     * shows data, and reads only that much, which returns immediately. A
     * frame is gathered chunk by chunk, since one bigger than the pipe's
     * buffer is never buffered whole. [close] flips [closed] before it waits
     * for a parked write, so a napping reader stops within one nap instead of
     * leaking behind a handle close.
     */
    private class WindowsPipe(path: String) : Pipe {
        private val file = RandomAccessFile(path, "rw")

        @Volatile private var closed = false

        override fun send(opcode: Int, payload: String) = synchronized(this) {
            file.write(encodeFrame(opcode, payload.toByteArray(StandardCharsets.UTF_8)))
        }

        override fun receive(): Frame? {
            try {
                val header = ByteArray(HEADER_BYTES)
                if (!readBuffered(header)) return null
                val payload = ByteArray(lengthOf(header))
                if (!readBuffered(payload)) return null
                return Frame(opcodeOf(header), String(payload, StandardCharsets.UTF_8))
            } catch (e: EOFException) {
                return null
            }
        }

        /** Fills [buffer] from what the pipe has buffered, napping while it has nothing; false once [close] ran. */
        private fun readBuffered(buffer: ByteArray): Boolean {
            var filled = 0
            while (filled < buffer.size) {
                if (closed) return false
                val waiting = file.length()
                if (waiting <= 0) {
                    runCatching { Thread.sleep(POLL_MILLIS) }
                    continue
                }
                val read = file.read(buffer, filled, minOf(waiting, (buffer.size - filled).toLong()).toInt())
                if (read < 0) throw EOFException()
                filled += read
            }
            return !closed
        }

        override fun close() {
            closed = true
            synchronized(this) { runCatching { file.close() } }
        }
    }

    private class UnixPipe(path: String) : Pipe {
        private val channel = SocketChannel.open(StandardProtocolFamily.UNIX)

        init {
            try {
                channel.connect(UnixDomainSocketAddress.of(path))
            } catch (t: Throwable) {
                // Probes fail every 15 seconds while Discord is away; without
                // this the socket fd leaks on each one.
                runCatching { channel.close() }
                throw t
            }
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