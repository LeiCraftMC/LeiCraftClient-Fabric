package de.leicraftmc.leicraftclient.client.discord

import com.google.gson.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscordIpcTest {

    // -- frames ---------------------------------------------------------------

    @Test
    fun `frames round-trip`() {
        val payload = """{"nonce":"abc","cmd":"SET_ACTIVITY"}"""
        val bytes = DiscordIpc.encodeFrame(DiscordIpc.OP_FRAME, payload.toByteArray())
        val frame = DiscordIpc.decodeFrame(bytes)!!

        assertEquals(DiscordIpc.OP_FRAME, frame.opcode)
        assertEquals(payload, frame.payload)
        // little endian: opcode first, then the payload length
        assertEquals(DiscordIpc.OP_FRAME.toByte(), bytes[0])
        assertEquals(0.toByte(), bytes[3])
        assertEquals(payload.length.toByte(), bytes[4])
    }

    @Test
    fun `a short, clipped or implausible frame is rejected`() {
        assertNull(DiscordIpc.decodeFrame("1234567".toByteArray()))
        val bytes = DiscordIpc.encodeFrame(DiscordIpc.OP_FRAME, "abc".toByteArray())
        bytes[4] = 10 // header promises a longer payload than it has
        assertNull(DiscordIpc.decodeFrame(bytes))
        bytes[7] = -1 // a negative length is a desynchronization, not data
        assertNull(DiscordIpc.decodeFrame(bytes))
        bytes[7] = 1 // so is an absurdly large one
        assertNull(DiscordIpc.decodeFrame(bytes))
    }

    // -- payloads -------------------------------------------------------------

    @Test
    fun `the handshake carries the protocol version and client id`() {
        val handshake = DiscordIpc.handshake("1006")
        assertEquals(1, handshake.get("v").asInt)
        assertEquals("1006", handshake.get("client_id").asString)
    }

    @Test
    fun `a command carries nonce, pid and activity`() {
        val activity = PresencePayload.activity(
            PresencePayload.Content(details = "Playing Hypixel", state = null, startSeconds = 1000),
        )
        val command = DiscordIpc.command("SET_ACTIVITY", activity, "nonce-1", 4242)

        assertEquals("nonce-1", command.get("nonce").asString)
        assertEquals("SET_ACTIVITY", command.get("cmd").asString)
        val args = command.getAsJsonObject("args")
        assertEquals(4242, args.get("pid").asLong)
        assertEquals(activity, args.get("activity").asJsonObject)
    }

    @Test
    fun `a clear command carries no activity`() {
        val command = DiscordIpc.command("CLEAR_ACTIVITY", null, "nonce-1", 4242)
        assertEquals("CLEAR_ACTIVITY", command.get("cmd").asString)
        assertEquals(4242, command.getAsJsonObject("args").get("pid").asLong)
        assertFalse(command.getAsJsonObject("args").has("activity"))
    }

    // -- pipe discovery ---------------------------------------------------------

    @Test
    fun `windows pipes are named pipes 0 to 9`() {
        val paths = DiscordIpc.pipePaths("Windows 11 Pro", { null })
        assertEquals((0..9).map { "\\\\.\\pipe\\discord-ipc-$it" }, paths)
    }

    @Test
    fun `unix pipes prefer the flatpak dir, then the runtime dir, then tmp`() {
        val paths = DiscordIpc.pipePaths("Linux", { key -> if (key == "XDG_RUNTIME_DIR") "/run/user/1000" else null })
        assertEquals(
            (0..9).map { "/run/user/1000/app/com.discordapp.Discord/discord-ipc-$it" } +
                (0..9).map { "/run/user/1000/discord-ipc-$it" } +
                (0..9).map { "/tmp/discord-ipc-$it" },
            paths,
        )
    }

    @Test
    fun `unix pipes fall back to the temp dirs, then tmp`() {
        val paths = DiscordIpc.pipePaths("Mac OS X", { key -> if (key == "TMPDIR") "/var/folders/T/" else null })
        assertEquals(
            (0..9).map { "/var/folders/T/discord-ipc-$it" } + (0..9).map { "/tmp/discord-ipc-$it" },
            paths,
        )
        val bare = DiscordIpc.pipePaths("Linux", { null })
        assertEquals((0..9).map { "/tmp/discord-ipc-$it" }, bare)
    }

    @Test
    fun `empty and blank env values are ignored`() {
        val paths = DiscordIpc.pipePaths("Linux", { key -> if (key == "XDG_RUNTIME_DIR") "   " else null })
        assertEquals((0..9).map { "/tmp/discord-ipc-$it" }, paths)
    }

    // -- json helpers ------------------------------------------------------------

    @Test
    fun `encoded frames parse as json`() {
        val bytes = DiscordIpc.encodeFrame(
            DiscordIpc.OP_FRAME,
            DiscordIpc.handshake("42").toString().toByteArray(Charsets.UTF_8),
        )
        val parsed = JsonParser.parseString(DiscordIpc.decodeFrame(bytes)!!.payload).asJsonObject
        assertEquals("42", parsed.get("client_id").asString)
    }
}