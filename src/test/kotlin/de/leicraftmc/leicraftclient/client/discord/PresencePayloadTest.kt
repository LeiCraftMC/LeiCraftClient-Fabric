package de.leicraftmc.leicraftclient.client.discord

import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PresencePayloadTest {

    private fun build(content: PresencePayload.Content) = PresencePayload.activity(content)

    private fun buttons(activity: JsonObject) = activity.getAsJsonArray("buttons") ?: error("no buttons")
    private fun assets(activity: JsonObject) = activity.getAsJsonObject("assets") ?: error("no assets")

    @Test
    fun `a full presence builds the activity fields`() {
        val activity = build(
            PresencePayload.Content(
                details = "Playing Hypixel",
                state = "12 of 100 players",
                startSeconds = 1000,
                largeImage = "leicraft",
                largeText = "LeiCraft Client 2.0.0",
                buttons = listOf(
                    PresencePayload.Button("View Profile", "https://client.leicraftmc.de/players/Steve"),
                    PresencePayload.Button("Download Client", "https://client.leicraftmc.de/download"),
                ),
            ),
        )
        assertEquals("Playing Hypixel", activity.get("details").asString)
        assertEquals("12 of 100 players", activity.get("state").asString)
        assertEquals(1000, activity.getAsJsonObject("timestamps").get("start").asLong)
        assertEquals("leicraft", assets(activity).get("large_image").asString)
        assertEquals("LeiCraft Client 2.0.0", assets(activity).get("large_text").asString)
        val buttons = buttons(activity)
        assertEquals(2, buttons.size())
        assertEquals("View Profile", buttons[0].asJsonObject.get("label").asString)
        assertEquals("https://client.leicraftmc.de/players/Steve", buttons[0].asJsonObject.get("url").asString)
        assertEquals("Download Client", buttons[1].asJsonObject.get("label").asString)
    }

    @Test
    fun `blank text and missing pieces are left out`() {
        val activity = build(PresencePayload.Content(details = null, state = "   ", startSeconds = null))
        assertFalse(activity.has("details"))
        assertFalse(activity.has("state"))
        assertFalse(activity.has("timestamps"))
        assertFalse(activity.has("assets"))
        assertFalse(activity.has("buttons"))
    }

    @Test
    fun `one-character text is left out`() {
        // Discord rejects the whole activity over a one-character state.
        val activity = build(PresencePayload.Content(details = "Playing Singleplayer", state = " A ", startSeconds = null, largeText = "x"))
        assertEquals("Playing Singleplayer", activity.get("details").asString)
        assertFalse(activity.has("state"))
        assertFalse(activity.has("assets"))
        assertEquals("AB", build(PresencePayload.Content(details = null, state = "AB", startSeconds = null)).get("state").asString)
    }

    @Test
    fun `text fields are cut to the limit`() {
        val long = "x".repeat(300)
        val activity = build(
            PresencePayload.Content(
                details = long,
                state = long,
                startSeconds = null,
                largeText = long,
            ),
        )
        assertEquals(PresencePayload.MAX_TEXT_LENGTH, activity.get("details").asString.length)
        assertEquals(PresencePayload.MAX_TEXT_LENGTH, activity.get("state").asString.length)
        assertEquals(PresencePayload.MAX_TEXT_LENGTH, assets(activity).get("large_text").asString.length)
    }

    @Test
    fun `cutting never splits a surrogate pair`() {
        // The emoji's two chars straddle the limit, so it is dropped whole.
        val text = "x".repeat(PresencePayload.MAX_TEXT_LENGTH - 1) + "😀" + "tail"
        val label = "y".repeat(PresencePayload.MAX_LABEL_LENGTH - 1) + "😀"
        val activity = build(
            PresencePayload.Content(
                details = text,
                state = null,
                startSeconds = null,
                buttons = listOf(PresencePayload.Button(label, "https://example.org")),
            ),
        )
        assertEquals("x".repeat(PresencePayload.MAX_TEXT_LENGTH - 1), activity.get("details").asString)
        assertEquals("y".repeat(PresencePayload.MAX_LABEL_LENGTH - 1), buttons(activity)[0].asJsonObject.get("label").asString)
    }

    @Test
    fun `there are at most two buttons`() {
        val activity = build(
            PresencePayload.Content(
                details = "d",
                state = null,
                startSeconds = null,
                buttons = (1..3).map { PresencePayload.Button("Label $it", "https://example.org/$it") },
            ),
        )
        val buttons = buttons(activity)
        assertEquals(PresencePayload.MAX_BUTTONS, buttons.size())
        assertEquals("Label 1", buttons[0].asJsonObject.get("label").asString)
    }

    @Test
    fun `a non-http URL is dropped`() {
        val activity = build(
            PresencePayload.Content(
                details = "d",
                state = null,
                startSeconds = null,
                buttons = listOf(
                    PresencePayload.Button("FTP", "ftp://example.org"),
                    PresencePayload.Button("Keep", "https://example.org"),
                ),
            ),
        )
        val buttons = buttons(activity)
        assertEquals(1, buttons.size())
        assertEquals("Keep", buttons[0].asJsonObject.get("label").asString)
    }

    @Test
    fun `button labels are cut, not dropped`() {
        val activity = build(
            PresencePayload.Content(
                details = "d",
                state = null,
                startSeconds = null,
                buttons = listOf(
                    PresencePayload.Button("y".repeat(100), "https://example.org"),
                    PresencePayload.Button("  ", "https://example.org"),
                ),
            ),
        )
        val buttons = buttons(activity)
        assertEquals(1, buttons.size())
        assertEquals(PresencePayload.MAX_LABEL_LENGTH, buttons[0].asJsonObject.get("label").asString.length)
    }

    @Test
    fun `an overlong URL is dropped`() {
        val longUrl = "https://example.org/${"p".repeat(PresencePayload.MAX_URL_LENGTH)}"
        val activity = build(
            PresencePayload.Content(
                details = "d",
                state = null,
                startSeconds = null,
                buttons = listOf(PresencePayload.Button("Too long", longUrl)),
            ),
        )
        assertFalse(activity.has("buttons"))
    }

    @Test
    fun `a blank large text alone leaves assets out`() {
        val activity = build(
            PresencePayload.Content(details = "d", state = null, startSeconds = null, largeText = "   "),
        )
        assertFalse(activity.has("assets"))
    }

    @Test
    fun `an uppercase URL scheme is accepted`() {
        val activity = build(
            PresencePayload.Content(
                details = "d",
                state = null,
                startSeconds = null,
                buttons = listOf(PresencePayload.Button("Site", "HTTPS://client.leicraftmc.de")),
            ),
        )
        assertEquals("HTTPS://client.leicraftmc.de", buttons(activity)[0].asJsonObject.get("url").asString)
    }
}