package de.leicraftmc.leicraftclient.client.discord

import de.leicraftmc.leicraftclient.client.LeiCraftClient
import de.leicraftmc.leicraftclient.client.api.LeiCraftApi
import de.leicraftmc.leicraftclient.client.config.ClientConfig
import de.leicraftmc.leicraftclient.client.profiles.OwnPlayer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.minecraft.client.Minecraft

/**
 * Discord Rich Presence, the LunarClient/LabyMod way: the desktop Discord app
 * shows *In the Main Menu*, *Playing Singleplayer* with the world name, or
 * *Playing `<server>`* with its player count, plus the elapsed time, the
 * client logo, and two buttons -- the player's profile on the website and the
 * client download. `<server>` is the server-list name, never the address: a
 * friend's home server or a LAN IP is nobody else's business.
 *
 * [sample] reads the game state on the client thread and hands the activity to
 * [DiscordIpc], whose own threads do the pipe work; nothing here blocks on
 * Discord. Sampling runs on the tick the player enters or leaves a world and
 * every five seconds (the player counts drift); a frame is sent when it
 * changed, plus once a minute unchanged, so another RPC client on the machine
 * cannot leave a stale activity on top of ours.
 *
 * The buttons and the logo come from the mod's Discord application
 * ([ClientConfig.discordAppId]); the logo is the art asset named
 * [LARGE_IMAGE_KEY] there. Discord hides the buttons from the player's own
 * client -- everyone else sees them -- and only the desktop app has an IPC
 * pipe.
 */
object RichPresence {

    /** Art asset key of the logo, uploaded under Rich Presence Art Assets in the Discord developer portal. */
    private const val LARGE_IMAGE_KEY = "leicraft"

    /** How often the presence is re-sampled, in game ticks (20 per second). */
    private const val REFRESH_INTERVAL_TICKS = 100

    /** How long an unchanged frame may sit before it is sent again anyway. */
    private const val RESEND_MILLIS = 60_000L

    private var ticks = 0
    private var inWorld = false
    private var lastFrame: String? = null

    /** When the last frame went to [DiscordIpc], for the unchanged-frame re-send. */
    private var lastSendMs = 0L

    /** Which activity the elapsed timer belongs to; a change resets it. */
    private var sceneKey: String? = null
    private var sceneStartSeconds = 0L

    /** Registers the event hooks; call once from the client entrypoint. */
    fun register() {
        ClientTickEvents.END_CLIENT_TICK.register { client -> tick(client) }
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
            // Without this, re-enabling in the same scene would show the
            // disabled time as elapsed.
            sceneKey = null
            DiscordIpc.stop()
            return
        }
        DiscordIpc.start(ClientConfig.discordAppId)

        val activity = PresencePayload.activity(sample(Minecraft.getInstance()))
        val frame = activity.toString()
        val now = System.currentTimeMillis()
        if (frame == lastFrame && now - lastSendMs < RESEND_MILLIS) return
        lastFrame = frame
        lastSendMs = now
        DiscordIpc.setActivity(activity)
    }

    /**
     * Entering or leaving a world shows at once. Fabric's connection events
     * cannot do that: DISCONNECT fires while the player is still set, and the
     * disconnect then drops every queued task.
     */
    private fun tick(minecraft: Minecraft) {
        val due = ticks++ % REFRESH_INTERVAL_TICKS == 0
        val nowInWorld = minecraft.player != null
        val changed = nowInWorld != inWorld
        inWorld = nowInWorld
        if (due || changed) refresh()
    }

    /** Reads the game state into a presence. Map reads only, so this stays render-thread safe. */
    private fun sample(minecraft: Minecraft): PresencePayload.Content {
        val buttons = listOf(
            PresencePayload.Button(
                label = "View Profile",
                url = "${ClientConfig.websiteUrl}/players/${LeiCraftApi.encode(OwnPlayer.name())}",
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
            val world = minecraft.singleplayerServer?.worldData?.levelName
            scene("singleplayer:${world.orEmpty()}")
            details = "Playing Singleplayer"
            state = world
        } else {
            val server = minecraft.currentServer
            val name = server?.name?.takeIf { it.isNotBlank() }
            // The address keys the timer only; it never leaves the machine.
            scene("server:${name.orEmpty()}|${server?.ip.orEmpty()}")
            details = name?.let { "Playing $it" } ?: "Playing Multiplayer"
            state = playerCount(minecraft)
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
     * `<online> of <max> players`. The online count comes from the tab list,
     * which is live, because the server-list entry's ping snapshot freezes at
     * whatever the list ping saw and is never refreshed in game; the snapshot
     * only fills the max. Only listed entries count, as in the tab list --
     * NPC plugins add unlisted ones. Null leaves the state line out.
     */
    private fun playerCount(minecraft: Minecraft): String? {
        val online = minecraft.connection?.listedOnlinePlayers?.size ?: return null
        if (online <= 0) return null
        val max = minecraft.currentServer?.players?.max() ?: 0
        return if (max > 0) "$online of $max players" else "$online players online"
    }

}