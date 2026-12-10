package de.leicraftmc.leicraftclient.client

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.SharedConstants
import org.slf4j.LoggerFactory

/** Shared constants, the mod logger and the background scope. */
object LeiCraftClient {
    const val MOD_ID: String = "leicraftclient"

    @JvmField
    val LOGGER = LoggerFactory.getLogger("LeiCraftClient")!!

    /**
     * The mod's version as Fabric Loader sees it, e.g. `2.0.0-pre.2`.
     *
     * Falls back to `dev` outside a running loader (unit tests).
     */
    val version: String by lazy {
        runCatching {
            FabricLoader.getInstance().getModContainer(MOD_ID)
                .map { it.metadata.version.friendlyString }
                .orElse("dev")
        }.getOrDefault("dev")
    }

    /**
     * Mojang's id of the running Minecraft version, e.g. `26.4` or `26.4-rc-1` —
     * the form the build's `gradle.properties` and the API's releases use (Fabric
     * Loader's own version string normalises pre-releases to `26.4-rc.1`). Null
     * outside a running game (unit tests). The update check only offers
     * releases built for it.
     */
    val minecraftVersion: String? by lazy {
        runCatching { SharedConstants.getCurrentVersion().id() }.getOrNull()
    }

    /**
     * Background work (HTTP, disk, the Mojang handshake). A failed job never
     * takes the others down with it.
     */
    val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("leicraftclient"),
    )
}
