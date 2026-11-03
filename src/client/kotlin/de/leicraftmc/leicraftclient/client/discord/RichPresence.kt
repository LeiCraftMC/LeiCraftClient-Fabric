package de.leicraftmc.leicraftclient.client.discord

import de.leicraftmc.leicraftclient.client.LeiCraftClient
import de.leicraftmc.leicraftclient.client.config.ClientConfig
import de.leicraftmc.leicraftclient.client.profiles.OwnPlayer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.Minecraft
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Discord Rich Presence, the LunarClient/LabyMod way: the desktop Discord app
 * shows *In the Main Menu*, *Playing Singleplayer* with the world name, or
 * *Playing `<server>`* with its player count, plus the elapsed time, the
 * client logo, and two buttons -- the player's profile on the website and the
 * client download.
 *
 * [sample] reads the game state on the client thread and hands the activity to
 * [DiscordIpc], whose own threads do the pipe work; nothing here blocks on
 * Discord. Sampling runs on join, on disconnect and every five seconds (the
 * player counts drift); a frame is sent when it changed, plus once a minute
 * unchanged, so another RPC client on the machine cannot leave a stale
 * activity on top of ours.
 *
 * The buttons and the logo come from the mod's Discord application
 * ([ClientConfig.discordAppId]); the logo is the art asset named
 * [LARGE_IMAGE_KEY] there. Discord only renders buttons for verified
 * applications, and only the desktop app has an IPC pipe.
 */
object RichPresence {

    /** Art asset key of the logo, uploaded under Rich Presence Art Assets in the Discord developer portal. */
    private const val LARGE_IMAGE_KEY = "leicraft"

    /** How often the presence is re-sampled, in game ticks (20 per second). */
    private const val REFRESH_INTERVAL_TICKS = 100

    /** How long an unchanged frame may sit before it is sent again anyway. */
    private const val RESEND_MILLIS = 60_000L

    private var ticks = 0
    private var lastFrame: String? = null

    /** When the last frame went to [DiscordIpc], for the unchanged-frame re-send. */
    private var lastSendMs = 0L

    /** Which activity the elapsed timer belongs to; a change resets it. */
    private var sceneKey: String? = null
    private var sceneStartSeconds = 0L

    /** Registers the event hooks; call once from the client entrypoint. */
    fun register() {
        ClientTickEvents.END_CLIENT_TICK.register { _ -> tick() }
        // JOIN and DISCONNECT fire on the netty event loop; the game state
        // sampled here belongs to the render thread (AGENTS.md).
        ClientPlayConnectionEvents.JOIN.register { _, _, _ -> Minecraft.getInstance().execute { refresh() } }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ -> Minecraft.getInstance().execute { refresh() } }
        ClientLifecycleEvents.CLIENT_STOPPING.register { _ -> DiscordIpc.stop() }
    }

    /** Shows the first presence; call from CLIENT_STARTED. */
    fun start() {
        refresh()
    }

    /** Samples the game and updates Discord when the picture changed. */
    fun refresh() {
        if (!ClientConfig.discordRichPresenceEnabled) {
            lastFrame = null
            DiscordIpc.stop()
            return
        }
        val appId = ClientConfig.discordAppId
        if (appId.isBlank()) return
        DiscordIpc.start(appId)

        val activity = PresencePayload.activity(sample(Minecraft.getInstance()))
        val frame = activity.toString()
        val now = System.currentTimeMillis()
        if (frame == lastFrame && now - lastSendMs < RESEND_MILLIS) return
        lastFrame = frame
        lastSendMs = now
        DiscordIpc.setActivity(activity)
    }

    private fun tick() {
        if (ticks++ % REFRESH_INTERVAL_TICKS != 0) return
        refresh()
    }

    /** Reads the game state into a presence. Map reads only, so this stays render-thread safe. */
    private fun sample(minecraft: Minecraft): PresencePayload.Content {
        val buttons = listOf(
            PresencePayload.Button(
                label = "View Profile",
                url = "${ClientConfig.websiteUrl}/players/${encode(OwnPlayer.name())}",
            ),
            PresencePayload.Button(
                label = "Download Client",
                url = "${ClientConfig.websiteUrl}/download",
            ),
        )
        val details: String
        var state: String? = null
        if (minecraft.player == null) {
            scene("menus")
            details = "In the Main Menu"
        } else if (minecraft.hasSingleplayerServer()) {
            scene("singleplayer")
            details = "Playing Singleplayer"
            state = minecraft.singleplayerServer?.worldData?.levelName
        } else {
            val server = minecraft.currentServer
            scene("server:${server?.name ?: "?"}|${server?.ip ?: ""}")
            details = "Playing ${server?.name?.takeIf { it.isNotBlank() } ?: server?.ip ?: "Multiplayer"}"
            state = playerCount(minecraft) ?: server?.ip
        }
        return PresencePayload.Content(
            details = details,
            state = state,
            startSeconds = sceneStartSeconds,
            largeImage = LARGE_IMAGE_KEY,
            largeText = "LeiCraft Client ${LeiCraftClient.version}",
            buttons = buttons,
        )
    }

    private fun scene(key: String) {
        if (key == sceneKey) return
        sceneKey = key
        sceneStartSeconds = System.currentTimeMillis() / 1000
    }

    /**
     * `<online> of <max> players` from the server-list entry the client pinged,
     * or the count the tab list knows, for servers joined without a server-list
     * entry. Null hands the state line to the plain server address.
     */
    private fun playerCount(minecraft: Minecraft): String? {
        val players = minecraft.currentServer?.players ?: return onlinePlayers(minecraft)
        val online = players.online()
        val max = players.max()
        return when {
            online > 0 && max > 0 -> "$online of $max players"
            online > 0 -> "$online players online"
            else -> onlinePlayers(minecraft)
        }
    }

    private fun onlinePlayers(minecraft: Minecraft): String? =
        minecraft.connection?.onlinePlayers?.size
            ?.takeIf { it > 0 }
            ?.let { "$it players online" }

    /** Player names are URL-safe in practice; dev accounts (`--username`) can hold anything. */
    private fun encode(name: String): String =
        URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20")
}