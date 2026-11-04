package de.leicraftmc.leicraftclient.client.update

import com.google.gson.JsonParser
import de.leicraftmc.leicraftclient.client.Fixtures
import de.leicraftmc.leicraftclient.client.api.ApiModels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `api/releases.json` matches the LeiCraft API's public `GET /v1/releases`
 * (the envelope with `data`), which is what the update check reads.
 */
class ReleaseSelectorTest {

    private fun release(version: String) = ApiModels.Release(version, "https://example.invalid/$version")

    @Test
    fun `reads the version and the website page`() {
        val releases = Fixtures.ok("releases", ApiModels.Release::readList)

        assertEquals(listOf("2.0.0-pre.2", "2.0.0-pre.1"), releases.map { it.version })
        assertEquals("http://localhost:12332/download#v2.0.0-pre.2", releases.first().url)
    }

    @Test
    fun `skips entries without a version or page`() {
        val json = """[
            {"version": "3.0.0", "page_url": "https://example.invalid/3"},
            {"version": "2.0.0", "page_url": null},
            {"title": "no version in this entry", "page_url": "https://example.invalid/none"}
        ]"""
        assertEquals(listOf("3.0.0"), ApiModels.Release.readList(JsonParser.parseString(json)).map { it.version })
    }

    @Test
    fun `offers the newest release above the running one`() {
        val releases = Fixtures.ok("releases", ApiModels.Release::readList)

        assertEquals("2.0.0-pre.2", ReleaseSelector.newer("2.0.0-pre.1", releases)?.version)
        assertNull(ReleaseSelector.newer("2.0.0-pre.2", releases), "already on the newest")
        assertNull(ReleaseSelector.newer("2.0.0-pre.3", releases), "a local build ahead of the releases")
    }

    @Test
    fun `pre-release numbers compare as numbers`() {
        val releases = listOf(release("2.0.0-pre.9"), release("2.0.0-pre.10"))
        assertEquals("2.0.0-pre.10", ReleaseSelector.newer("2.0.0-pre.2", releases)?.version)
    }

    @Test
    fun `a stable version is only offered stable releases`() {
        val releases = listOf(release("2.1.0-pre.1"), release("2.0.1"))

        assertEquals("2.0.1", ReleaseSelector.newer("2.0.0", releases)?.version)
        assertNull(ReleaseSelector.newer("2.0.1", releases))
        assertEquals("2.1.0-pre.1", ReleaseSelector.newer("2.0.1-pre.1", releases)?.version, "a pre-release takes pre-releases")
    }

    @Test
    fun `the final release beats its pre-releases`() {
        assertEquals("2.0.0", ReleaseSelector.newer("2.0.0-pre.3", listOf(release("2.0.0"), release("2.0.0-pre.4")))?.version)
    }

    @Test
    fun `unparsable versions offer and are offered nothing`() {
        assertNull(ReleaseSelector.newer("dev", listOf(release("9.9.9"))))
        assertNull(ReleaseSelector.newer("2.0.0", listOf(release("latest"))))
    }
}
