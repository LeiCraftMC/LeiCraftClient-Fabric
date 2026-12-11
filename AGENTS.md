# AGENTS.md

LeiCraftClient — a client-side Fabric mod for Minecraft 26.4 that renders LeiCraft
capes and cosmetics, links Minecraft accounts to LeiCraft accounts, offers an
in-game wardrobe and shows what the player is doing on Discord (Rich Presence),
all through the LeiCraftClient API V2
(`https://api.client.leicraftmc.de`). The API contract is
`../API-Server/docs/client-integration.md`; exact schemas are in the API's
`/docs/v1/openapi`.

## House style

This project follows the [LeiCraftMC Style Guides](https://git.leicraftmc.de/LeiCraftMC/Style-Guides).
That guide is written for the TypeScript/Bun stack; the parts that carry over to
Kotlin are the ones that matter here:

- **Static-class services, no DI.** A logical service is a Kotlin `object` with
  its state `private`, the direct equivalent of the guide's `static` classes
  (`DB`, `Logger`, `ConfigHandler`). Applies to `LeiCraftApi`, `BackendGate`,
  `ClientAuth`, `AccountLinking`, `PlayerProfiles`, `AssetCache`, `TextureStore`,
  `ClientConfig`, `CpmParser`, `Notices`, `LeiCraftCommands`, `RichPresence`,
  `DiscordIpc`.
- **Namespace-for-types.** A service's types are nested inside it rather than
  scattered across the package — `CpmModel.Node`, `ApiModels.PlayerProfile`,
  `ClientAuth.State`, `ClientAuth.StoredSession`, `PlayerProfiles.Loaded`,
  `LookupBatch.Request`, `ClientConfig.Snapshot` — mirroring
  `namespace DB.Models` / `AuthHandler.AuthContext`.
- **Naming.** Classes and objects PascalCase, functions and properties
  camelCase, constants `SCREAMING_SNAKE`. Packages are lowercase single words
  (a JVM requirement, so the guide's kebab-case directory rule does not apply).
  Kotlin files are named after their primary type, which is the JVM convention
  and overrides the guide's camelCase-module rule.
- **Conventional Commits** (`feat:`, `fix:`, `chore:`, …), lowercase type,
  imperative summary.
- **AGPL-3.0**, the org default.
- Default branch `main`; CI must pass before merge.

## Commands

```sh
./gradlew build                          # compile + test + jar (build/libs)
./gradlew test                           # unit tests
./gradlew runClient                      # dev client (offline account)
./gradlew runClient -PdevUsername=Name   # dev client looking like that player
```

Needs **JDK 25** — Minecraft 26.4 requires it.

## Structure

Under `src/client/kotlin/de/leicraftmc/leicraftclient/client/`:

| Package | What lives there |
| --- | --- |
| `api` | `LeiCraftApi` (all HTTP; suspend functions on `Dispatchers.IO`), `ApiResult` (envelope → `Ok` / `Error(status, message, retryAfter)`), `ApiModels` (response types read by hand from Gson's tree), `BackendGate` (concurrency limit, per-route `429` back-off) |
| `auth` | `ClientAuth` (Mojang handshake, `config/leicraftclient-session.json`, the `State` flow), `AccountLinking` (link / unlink, polling) |
| `profiles` | `PlayerProfiles` (per-UUID cache, 250 ms batched lookups, wardrobe preview override), `LookupBatch` (pure: chunks of ≤ 100, name fallback for v3 UUIDs, answer matching), `VariantSelector` (pure), `OwnPlayer` |
| `assets` | `AssetCache` (download once, SHA-256 check, `<gameDir>/leicraftclient/cache/assets`), `AssetIntegrity` (pure) |
| `cosmetics` | `CpmParser`, `CpmModel`, `CosmeticsRenderLayer` |
| `gui` | options screen, `WardrobeScreen`, `WardrobeSelection` (pure rules), `MenuEntry` (title-screen and pause-menu button) with `MenuLayout` (pure), tab icon, `Notices` |
| `command` | `/leicraftclient` with `status`, `link`, `wardrobe` |
| `update` | `UpdateCheck` (one public `/v1/releases` lookup per start, `available` flow for the options screen), `ReleaseSelector` (pure: SemVer via Fabric Loader, stable versions only get stable releases) |
| `discord` | `RichPresence` (samples the game state on the client thread; menus / singleplayer / current server, plus profile and download buttons), `DiscordIpc` (the IPC pipe protocol to the desktop Discord app; all pipe I/O on its own threads), `PresencePayload` (pure: activity JSON clamped to Discord's field limits) |

Rules of thumb:

- **Render-time code only reads maps.** `PlayerProfiles.profile/capeFor/cosmeticsFor`,
  `AssetCache.texture/model` and `TextureStore.identifierFor` run per player per
  frame; misses queue background work and return null. Never block or do I/O there.
- **Everything network goes through `LeiCraftApi`** and therefore through
  `BackendGate`. Client-session calls (`/v1/client/…`) get their token from
  `ClientAuth.token()` and re-run the handshake once on a `401`.
  `/v1/players/lookup`, assets and `releases()` (`/v1/releases`) are public — never send the token there (an
  invalid token on a public route answers `401`).
- **Assets are content-addressed.** An id is the SHA-256 of the bytes and doubles
  as a file name, so `AssetIntegrity.isValidId` is checked before any disk access.
  Never re-download a known id, never key a cache by URL or player name.
- **Back to the render thread** with `Minecraft.execute` or a screen's
  `screenExecutor`; screens opened from a chat command go through
  `Notices.nextTick` (the chat screen closes itself right after the command).
- **Pure logic stays Minecraft-free** (`LookupBatch`, `VariantSelector`,
  `AssetIntegrity`, `WardrobeSelection`, `ApiResult`, `ApiModels`,
  `ClientConfig.Snapshot`, `PresencePayload`, `DiscordIpc`'s frame codec and
  pipe discovery), so it is unit-tested on a plain JVM.

## Tests

`src/test/kotlin/...` covers the CPM transform, envelope and model parsing,
lookup batching, variant selection, asset hashing, config migration, the
wardrobe's selection rules, the menu layout, update selection and the session
file. API fixtures in
`src/test/resources/api/` are **real responses** captured from the API-Server
(in-process, with its own test helpers); keep them real rather than hand-edited.
`src/test/resources/assets/` holds stored assets named by their SHA-256 —
`.gitattributes` keeps them byte-exact, so do not reformat them.

## Before you change rendering

Read [`README.md`](README.md) first, in particular *The CPM coordinate transform*.
The three invertAxis rules there are load-bearing and each is pinned by a test in
`src/test/kotlin/.../CpmParserTest.kt`. If you change `CpmParser`, those tests
must still pass — they encode behaviour verified against real OptiFine models,
not guesses.

`CpmParser` deliberately imports no Minecraft types so it stays unit-testable on
a plain JVM. Keep it that way.

## Gotchas

- **Mixins must be Java.** The Mixin processor does not handle Kotlin classes
  reliably, so each mixin is a thin Java shim that calls into Kotlin objects via
  `INSTANCE`. There are three, all plain `@Inject` at `RETURN` on vanilla
  methods: `AbstractClientPlayerMixin` (cape), `PlayerTabOverlayMixin` (tab
  badge) and `MinecraftTitleMixin` (window title). Prefer a Fabric API hook over
  adding a fourth.
- **26.x is unobfuscated.** The build uses the `net.fabricmc.fabric-loom`
  plugin (not the short `fabric-loom` id, which is the legacy remapping
  variant), declares no `mappings` dependency, and uses `implementation`
  rather than `modImplementation`.
- **Never call OpenGL.** Go through vanilla's `VertexConsumer` / `RenderType` /
  `submitCustomGeometry` (and `GuiGraphicsExtractor` in screens), so the Vulkan
  transition does not break the mod.
- **Texture identifiers.** `ClientAsset.ResourceTexture(id)` rewrites the path to
  `textures/<id>.png`; pass both components when the texture is one we registered
  ourselves.
- **GUI names (26.3+).** Screens draw in `extractRenderState` / `extractBackground`
  with a `GuiGraphicsExtractor`, and screens are switched with
  `minecraft.gui.setScreen(...)`. Since 26.4 those methods (and list entries'
  `extractContent(graphics, hovered)`) get no mouse position or partial tick:
  read `graphics.mouseX()` / `mouseY()` (-1 while the mouse is suppressed). For
  the fraction of the current tick use
  `graphics.deltaTracker().getGameTimeDeltaPartialTick(true)`:
  `graphics.partialTicks()` is the frame time in ticks, not that fraction.
  `Button.builder(...)` returns `Button.Builder<*>`.
- **Textures (26.4).** `DynamicTexture` is gone. Register a decoded image like
  vanilla's `SkinTextureDownloader`: `TextureResources.from2dImage(label, image)`
  (copies to the GPU; close the `NativeImage` afterwards) wrapped in an
  `ExternalTextureProvider`, via `textureManager.registerProvider(id, …)`
  (`TextureStore`).
- **Update check per Minecraft version.** `LeiCraftApi.releases()` sends
  `minecraft_version` and the User-Agent `LeiCraftClient/<v> (Minecraft <v>)`;
  `ReleaseSelector` skips releases built for another version. Builds before
  this (2.0.0 – 2.1.1, all 26.3) send neither, and the API answers them with
  26.3 releases only.
- **No `/*` in KDoc.** Kotlin comments nest, so a path like `` `/v1/client/*` ``
  inside a doc comment opens a nested comment and breaks the build.
- **Offline accounts** (dev runs, cracked launchers) have version 3 UUIDs and
  cannot sign in; `ClientAuth` reports them as `State.Offline`. Test linking and
  the wardrobe with a real account.
