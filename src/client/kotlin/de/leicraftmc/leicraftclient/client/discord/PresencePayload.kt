package de.leicraftmc.leicraftclient.client.discord

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Builds the Discord activity payload for one game state.
 *
 * Discord rejects the whole activity when a field is out of range -- a state
 * of one character or over 128, a third button, a non-http URL -- and answers
 * the pipe with an ERROR dispatch instead of fixing it up. So everything is
 * clamped here: text is cut to the limits or left out when too short, and
 * buttons Discord would refuse are dropped.
 *
 * Pure JSON building with no Minecraft types, so it is unit-tested on a plain
 * JVM.
 */
object PresencePayload {

    /** Discord's activity field limits, from the rich presence docs. */
    const val MIN_TEXT_LENGTH: Int = 2
    const val MAX_TEXT_LENGTH: Int = 128
    const val MAX_BUTTONS: Int = 2
    const val MAX_LABEL_LENGTH: Int = 32
    const val MAX_URL_LENGTH: Int = 512

    /** One rich presence button, shown under the activity. */
    data class Button(val label: String, val url: String)

    /** A presence's worth of content; [RichPresence] fills it from the game. */
    data class Content(
        val details: String?,
        val state: String?,
        /**
         * When the activity started, in Unix epoch **seconds** (the IPC
         * protocol takes seconds, unlike the bot API, which takes milliseconds
         * -- sending `System.currentTimeMillis` here shows the elapsed time as
         * decades).
         */
        val startSeconds: Long?,
        /** Rich presence art asset key, uploaded in the Discord developer portal. */
        val largeImage: String? = null,
        val largeText: String? = null,
        val buttons: List<Button> = emptyList(),
    )

    fun activity(content: Content): JsonObject = JsonObject().apply {
        cut(content.details)?.let { addProperty("details", it) }
        cut(content.state)?.let { addProperty("state", it) }
        if (content.startSeconds != null) {
            add("timestamps", JsonObject().apply { addProperty("start", content.startSeconds) })
        }
        // Guard on the cut values, so a blank large text cannot produce an
        // empty assets object.
        val largeText = cut(content.largeText)
        if (content.largeImage != null || largeText != null) {
            add("assets", JsonObject().apply {
                content.largeImage?.let { addProperty("large_image", it) }
                largeText?.let { addProperty("large_text", it) }
            })
        }
        val buttons = buttons(content.buttons)
        if (buttons.size() > 0) add("buttons", buttons)
    }

    /**
     * The buttons Discord accepts: at most [MAX_BUTTONS], each with a label
     * of at most [MAX_LABEL_LENGTH] characters and an http(s) URL of at most
     * [MAX_URL_LENGTH].
     */
    private fun buttons(buttons: List<Button>): JsonArray = JsonArray().apply {
        for (button in buttons) {
            if (size() >= MAX_BUTTONS) break
            val label = button.label.trim()
            val url = button.url.trim()
            if (label.isEmpty() || url.length > MAX_URL_LENGTH) continue
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) continue
            add(
                JsonObject().apply {
                    addProperty("label", label.clamp(MAX_LABEL_LENGTH))
                    addProperty("url", url)
                },
            )
        }
    }

    /**
     * Text under [MIN_TEXT_LENGTH] -- blank, or a world named "A" -- would get
     * the whole activity rejected, so it is left out.
     */
    private fun cut(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.length < MIN_TEXT_LENGTH) return null
        return trimmed.clamp(MAX_TEXT_LENGTH)
    }

    /**
     * At most [max] UTF-16 chars, never ending on the first half of a
     * surrogate pair: Discord rejects the activity over a lone surrogate.
     */
    private fun String.clamp(max: Int): String {
        if (length <= max) return this
        val end = if (this[max - 1].isHighSurrogate()) max - 1 else max
        return substring(0, end)
    }
}