package com.uxspace.spatial.media

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The library's half of the shared scenarios.
 *
 * `fixtures/spatial_formats.json` in the driver describes what a media centre
 * reports about a file, what should be concluded from it, and what the wearer
 * should then see. This asserts the first half, over a media centre that is
 * really answering on a socket; the driver's `fixture_view.rs` asserts the
 * second, against the mesh and the matrix the renderer actually uses.
 *
 * Neither half is worth much alone. A format the library gets right and the
 * renderer then shows to the wrong eye is exactly the bug this pair exists to
 * catch, and it is invisible from either end.
 *
 * The fixture lives in the driver because that is the submodule; if it moves,
 * both sides fail loudly rather than silently testing nothing.
 */
class KodiToViewFixtureTest {

    private lateinit var server: HttpServer
    private lateinit var provider: KodiProvider

    /** The listing the fake media centre will return next. */
    private var listing: String = """{"files":[]}"""

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/jsonrpc") { exchange ->
            val body = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
            val answer = when (body.getString("method")) {
                "Files.GetDirectory" -> """{"jsonrpc":"2.0","id":1,"result":$listing}"""
                "JSONRPC.Version" ->
                    """{"jsonrpc":"2.0","id":1,"result":{"version":{"major":13}}}"""
                else -> """{"jsonrpc":"2.0","id":1,"error":{"message":"unexpected"}}"""
            }
            val bytes = answer.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        provider = KodiProvider(host = "127.0.0.1", port = server.address.port)
    }

    @After
    fun stop() = server.stop(0)

    private fun scenarios(): List<JSONObject> {
        // Unit tests run with the module directory as the working directory.
        val file = File("../glasses/viture-v2/fixtures/spatial_formats.json")
        assertTrue(
            "the shared fixture is missing at ${file.absolutePath} — has the " +
                "driver submodule been checked out?",
            file.isFile,
        )
        val array = JSONObject(file.readText()).getJSONArray("scenarios")
        return (0 until array.length()).map(array::getJSONObject)
    }

    /** Asks the fake media centre for one scenario's entry and reads it back. */
    private fun itemFor(scenario: JSONObject): MediaNode.Item {
        val kodi = scenario.getJSONObject("kodi")
        val stereo = kodi.optString("stereomode", "").takeIf { !kodi.isNull("stereomode") }
        val details = if (kodi.getInt("width") > 0 || stereo != null) {
            val video = JSONObject()
                .put("width", kodi.getInt("width"))
                .put("height", kodi.getInt("height"))
                .apply { if (stereo != null) put("stereomode", stereo) }
            ""","streamdetails":{"video":[$video]}"""
        } else {
            ""
        }
        listing = """{"files":[{"file":"smb://nas/a.mkv",
            "label":${JSONObject.quote(kodi.getString("label"))},
            "filetype":"file"$details}]}"""
        return provider.browse("smb://nas/").single() as MediaNode.Item
    }

    @Test
    fun `every scenario is read from the media centre as the fixture says`() {
        val scenarios = scenarios()
        assertTrue("the fixture is empty", scenarios.isNotEmpty())

        for (scenario in scenarios) {
            val name = scenario.getString("name")
            val expect = scenario.getJSONObject("expect")
            val format = itemFor(scenario).format

            assertEquals("$name: packing", expect.getInt("packing"), format.packing)
            assertEquals("$name: projection", expect.getInt("projection"), format.projection)
            assertEquals(
                "$name: verdict",
                SpatialFormat.Verdict.valueOf(expect.getString("verdict")),
                format.verdict,
            )
            assertEquals(
                "$name: swapEyes",
                expect.optBoolean("swapEyes", false),
                format.swapEyes,
            )
            if (expect.has("anaglyphPair")) {
                assertEquals(
                    "$name: anaglyphPair",
                    expect.getInt("anaglyphPair"),
                    format.anaglyphPair,
                )
            }
        }
    }

    @Test
    fun `a reading from the file outranks a guess, and a person outranks both`() {
        // The fixture's verdicts only mean something if the ordering they encode
        // is enforced. This is that ordering, on the values the fixture uses.
        val guessed = SpatialFormat(verdict = SpatialFormat.Verdict.GUESSED)
        val catalogued = SpatialFormat(packing = 1, verdict = SpatialFormat.Verdict.CATALOGUED)
        val chosen = SpatialFormat(packing = 2, verdict = SpatialFormat.Verdict.CHOSEN)

        assertEquals(catalogued, guessed.mergedWith(catalogued))
        assertEquals(catalogued, catalogued.mergedWith(guessed))
        assertEquals(chosen, catalogued.mergedWith(chosen))
        assertEquals(chosen, chosen.mergedWith(catalogued))
    }

    @Test
    fun `the fixture agrees with the inference the library would make unaided`() {
        // Where the media centre says nothing, the library must reach the same
        // answer on its own — otherwise a file browsed from the phone and the
        // same file browsed through Kodi would play differently.
        for (scenario in scenarios()) {
            val name = scenario.getString("name")
            val expect = scenario.getJSONObject("expect")
            if (expect.getString("verdict") != "GUESSED") continue

            val kodi = scenario.getJSONObject("kodi")
            val guess = FormatInference.guess(
                kodi.getString("label"),
                kodi.getInt("width"),
                kodi.getInt("height"),
            )
            assertEquals("$name: a guess never swaps the eyes", false, guess.swapEyes)
            assertEquals("$name: packing, unaided", expect.getInt("packing"), guess.packing)
            assertEquals(
                "$name: projection, unaided",
                expect.getInt("projection"),
                guess.projection,
            )
        }
    }

    @Test
    fun `resume from the media centre survives the journey`() {
        // Where a film was left is the one thing the library cannot work out for
        // itself, and it arrives in seconds where everything here counts in
        // milliseconds.
        listing = """{"files":[{"file":"smb://nas/a.mkv","label":"Dive","filetype":"file",
            "duration":5400,"resume":{"position":900.0,"total":5400.0}}]}"""
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertEquals(900_000L, item.resumeMs)
        assertEquals(5_400_000L, item.durationMs)
    }
}
