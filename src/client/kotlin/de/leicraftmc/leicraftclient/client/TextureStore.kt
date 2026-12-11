package de.leicraftmc.leicraftclient.client

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.ExternalTextureProvider
import net.minecraft.client.renderer.texture.TextureResources
import net.minecraft.resources.Identifier
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Registers downloaded PNGs with Minecraft's texture manager and hands back the
 * [Identifier] to draw them with.
 *
 * Keys are asset ids (SHA-256 of the file). Assets are content-addressed, so a
 * key is uploaded once per game session and never needs replacing -- a changed
 * cape or cosmetic texture arrives under a new id. Every player wearing the
 * same item shares the one GPU texture.
 *
 * Uploading touches the GPU, so it is always deferred to the render thread.
 */
object TextureStore {

    /**
     * `Minecraft.disconnect` drops every queued render-thread task, a pending
     * upload with it, and that upload's future would never complete. Past
     * this it counts as lost, so the next try queues a fresh one.
     */
    private const val UPLOAD_TIMEOUT_SECONDS = 15L

    /** The bytes are not a usable image; the same bytes would fail again. */
    class DecodeException(cause: Throwable) : Exception(cause)

    private val registered = ConcurrentHashMap<String, Identifier>()

    /**
     * The GPU textures behind [registered]. Since 26.4 the texture manager does
     * not own them (`ExternalTextureProvider` never closes its texture), so this
     * store does, like vanilla's `SkinTextureDownloader`. Render thread only.
     */
    private val textures = HashMap<Identifier, TextureResources>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<Identifier>>()

    /** The identifier for [key] if it has already been uploaded. */
    fun identifierFor(key: String): Identifier? = registered[key]

    /**
     * Uploads [png] under [key], or returns the existing registration.
     *
     * The returned future completes on the render thread, or fails with a
     * [DecodeException] for unusable bytes, or times out. Callers on a
     * background thread may block on it; callers on the render thread must not.
     */
    fun upload(key: String, png: ByteArray): CompletableFuture<Identifier> {
        registered[key]?.let { return CompletableFuture.completedFuture(it) }

        val future = CompletableFuture<Identifier>()
        inFlight.putIfAbsent(key, future)?.let { return it }
        future.orTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .whenComplete { _, _ -> inFlight.remove(key, future) }

        val client = Minecraft.getInstance()
        client.execute {
            try {
                val existing = registered[key]
                if (existing != null) {
                    future.complete(existing)
                    return@execute
                }
                val image = try {
                    NativeImage.read(png)
                } catch (e: Exception) {
                    throw DecodeException(e)
                }
                val id = Identifier.fromNamespaceAndPath(LeiCraftClient.MOD_ID, sanitise(key))
                // As vanilla registers downloaded skins (SkinTextureDownloader): the GPU
                // texture is a copy, so the decoded image is closed right away. The texture
                // lives for the session -- keys are never replaced (see above).
                val texture = image.use { TextureResources.from2dImage({ key }, it) }
                try {
                    client.textureManager.registerProvider(id, ExternalTextureProvider(texture))
                } catch (e: Exception) {
                    texture.close()
                    throw e
                }
                textures.put(id, texture)?.close()
                registered[key] = id
                future.complete(id)
            } catch (e: Exception) {
                LeiCraftClient.LOGGER.warn("Could not upload texture {}", key, e)
                future.completeExceptionally(e)
            }
        }
        return future
    }

    /** Identifier paths only allow `[a-z0-9/._-]`; asset ids already fit, this is a guard. */
    private fun sanitise(key: String): String {
        val cleaned = key.lowercase().map { ch ->
            if (ch in 'a'..'z' || ch in '0'..'9' || ch == '/' || ch == '.' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("")
        return "asset/$cleaned"
    }
}
