package com.uxspace.spatial.media

import com.sun.net.httpserver.HttpServer
import com.uxspace.glasses.NativeGlasses
import java.net.InetSocketAddress
import java.util.Base64
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Kodi provider, against a real HTTP server speaking canned JSON-RPC.
 *
 * A fake of the interface rather than a mock of the class: the parts most likely
 * to break are the request that goes out and the JSON that comes back, and a
 * mocked client tests neither. The server is a few lines of the JDK's own, so
 * this still runs as an ordinary unit test with no device and no network.
 */
class KodiProviderTest {

    private lateinit var server: HttpServer
    private lateinit var provider: KodiProvider

    /** The last request body the server saw, per method. */
    private val received = mutableMapOf<String, JSONObject>()

    /** Canned answers, keyed by JSON-RPC method. */
    private val answers = mutableMapOf<String, String>()

    /** Authorization headers seen, so the credential path can be checked. */
    private val authorizations = mutableListOf<String?>()

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/jsonrpc") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val body = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
            val method = body.getString("method")
            received[method] = body
            val answer = answers[method] ?: """{"jsonrpc":"2.0","id":1,"error":{"message":"no"}}"""
            val bytes = answer.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        provider = KodiProvider(host = "127.0.0.1", port = server.address.port)
    }

    @After
    fun stop() {
        server.stop(0)
    }

    private fun result(json: String) = """{"jsonrpc":"2.0","id":1,"result":$json}"""

    // -- Availability ---------------------------------------------------------

    @Test
    fun `an even api version means usable`() {
        answers["JSONRPC.Version"] = result("""{"version":{"major":13,"minor":3,"patch":0}}""")
        assertTrue(provider.isAvailable())
    }

    @Test
    fun `an unreachable kodi is unavailable rather than an exception`() {
        // Availability is asked before browsing, often for several providers at
        // once. It has to answer, not throw.
        val absent = KodiProvider(host = "127.0.0.1", port = 1, timeoutMs = 250)
        assertTrue(!absent.isAvailable())
    }

    @Test
    fun `an error response is unavailable`() {
        // The server's default answer is an error object.
        assertTrue(!provider.isAvailable())
    }

    // -- Browsing -------------------------------------------------------------

    @Test
    fun `the root lists kodi's own video sources`() {
        answers["Files.GetSources"] = result(
            """{"sources":[
                 {"file":"smb://nas/films/","label":"Films"},
                 {"file":"plugin://plugin.video.example/","label":"Example add-on"}
               ]}""",
        )
        val nodes = provider.browse()
        assertEquals(2, nodes.size)
        assertTrue(nodes.all { it is MediaNode.Folder })
        assertEquals("Films", nodes[0].label)
        // An add-on is a source like any other — the whole point of using Kodi
        // rather than writing a plugin system.
        assertEquals("plugin://plugin.video.example/", nodes[1].path)
        assertEquals("video", received["Files.GetSources"]!!.getJSONObject("params").getString("media"))
    }

    @Test
    fun `a directory separates folders from items`() {
        answers["Files.GetDirectory"] = result(
            """{"files":[
                 {"file":"smb://nas/films/2019/","label":"2019","filetype":"directory"},
                 {"file":"smb://nas/films/dive.mkv","label":"Dive","filetype":"file",
                  "duration":5400,
                  "resume":{"position":1234.5,"total":5400.0}}
               ]}""",
        )
        val nodes = provider.browse("smb://nas/films/")
        assertEquals(2, nodes.size)
        assertTrue(nodes[0] is MediaNode.Folder)

        val item = nodes[1] as MediaNode.Item
        assertEquals("Dive", item.label)
        // Kodi counts in seconds; everything here counts in milliseconds.
        assertEquals(5_400_000L, item.durationMs)
        assertEquals(1_234_500L, item.resumeMs)
    }

    @Test
    fun `a directory request asks for the properties the player needs`() {
        answers["Files.GetDirectory"] = result("""{"files":[]}""")
        provider.browse("smb://nas/films/")
        val properties = received["Files.GetDirectory"]!!
            .getJSONObject("params")
            .getJSONArray("properties")
            .let { array -> (0 until array.length()).map(array::getString) }
        // streamdetails is the one that matters: without it the geometry is
        // guessed from a filename instead of read from Kodi's scan.
        assertTrue("streamdetails missing", properties.contains("streamdetails"))
        assertTrue("resume missing", properties.contains("resume"))
    }

    @Test
    fun `an entry without a file is skipped rather than crashing the listing`() {
        answers["Files.GetDirectory"] = result(
            """{"files":[{"label":"Broken"},{"file":"smb://nas/a.mkv","label":"A","filetype":"file"}]}""",
        )
        assertEquals(1, provider.browse("smb://nas/").size)
    }

    @Test
    fun `an unreachable provider raises rather than looking empty`() {
        // An empty folder and a dead share must not look the same, or the
        // library silently shows nothing and calls it success.
        val absent = KodiProvider(host = "127.0.0.1", port = 1, timeoutMs = 250)
        val thrown = runCatching { absent.browse("smb://nas/") }.exceptionOrNull()
        assertTrue("expected MediaProviderException, got $thrown", thrown is MediaProviderException)
    }

    // -- Format ---------------------------------------------------------------

    @Test
    fun `a catalogued stereo mode outranks inference`() {
        // The name says nothing and the frame is 2:1, which infers monoscopic.
        // Kodi scanned the file and says otherwise, and it is right.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"Holiday","filetype":"file",
                 "streamdetails":{"video":[{"width":3840,"height":1920,"stereomode":"top_bottom"}]}}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        val format = item.format
        assertEquals(NativeGlasses.PANO_OVER_UNDER, format.packing)
        assertEquals(SpatialFormat.Verdict.CATALOGUED, format.verdict)
    }

    @Test
    fun `an empty stereo mode does not override a marked filename`() {
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"Holiday_TB","filetype":"file",
                 "streamdetails":{"video":[{"width":3840,"height":1920,"stereomode":""}]}}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        // Kodi writes the same empty string whether it scanned a flat file or
        // never looked, so it cannot outrank a name somebody marked on purpose.
        assertEquals(NativeGlasses.PANO_OVER_UNDER, item.format.packing)
        assertEquals(SpatialFormat.Verdict.GUESSED, item.format.verdict)
    }

    @Test
    fun `an explicit monoscopic reading is believed over the filename`() {
        // "mono" is a finding, unlike an empty string, so it outranks a marker
        // in the name — which is often left over from a source file.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"Holiday_TB","filetype":"file",
                 "streamdetails":{"video":[{"width":3840,"height":1920,"stereomode":"mono"}]}}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertEquals(NativeGlasses.PANO_MONO, item.format.packing)
        assertEquals(SpatialFormat.Verdict.CATALOGUED, item.format.verdict)
    }

    @Test
    fun `an anaglyph mode is carried through with the pair it names`() {
        // Anaglyph is not two halves of a frame, so it used to fall through to
        // inference and play flat. It is a real mode with a real reading, and
        // which pair of colours it used decides which channels each eye gets.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"Holiday","filetype":"file",
                 "streamdetails":{"video":[{"width":1920,"height":1080,
                                            "stereomode":"anaglyph_green_magenta"}]}}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertEquals(NativeGlasses.PANO_ANAGLYPH, item.format.packing)
        assertEquals(NativeGlasses.ANAGLYPH_GREEN_MAGENTA, item.format.anaglyphPair)
        assertEquals(SpatialFormat.Verdict.CATALOGUED, item.format.verdict)
    }

    @Test
    fun `a reversed mode is the forward one with the eyes swapped`() {
        // `right_left` splits the frame exactly as `left_right` does; only the
        // labels differ. Treating it as a packing of its own would double every
        // case for no reason, and treating it as unknown would play a 3D film
        // with the eyes crossed.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"Gravity","filetype":"file",
                 "streamdetails":{"video":[{"width":3840,"height":1080,
                                            "stereomode":"right_left"}]}}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertEquals(NativeGlasses.PANO_SIDE_BY_SIDE, item.format.packing)
        assertTrue("the eyes should be swapped", item.format.swapEyes)
    }

    @Test
    fun `a row-interleaved mode is read as such and halves the height per eye`() {
        // 3840x3840 interleaved is a full sphere for each eye, the same as an
        // over-under file of the same size. Read at full height it would look
        // like a flat square picture.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"Reef","filetype":"file",
                 "streamdetails":{"video":[{"width":3840,"height":3840,
                                            "stereomode":"row_interleaved_lr"}]}}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertEquals(NativeGlasses.PANO_ROW_INTERLEAVED, item.format.packing)
        assertEquals(NativeGlasses.PANO_EQUIRECT_360, item.format.projection)
    }

    @Test
    fun `the modes nothing here can split still fall back to inference`() {
        // Checkerboard and column-interleaved each need their own fragment
        // path. Until one exists, better flat than wrong.
        for (mode in listOf("checkerboard_lr", "col_interleaved_lr")) {
            answers["Files.GetDirectory"] = result(
                """{"files":[{"file":"smb://nas/a.mkv","label":"Holiday","filetype":"file",
                     "streamdetails":{"video":[{"width":1920,"height":1080,
                                                "stereomode":"$mode"}]}}]}""",
            )
            val item = provider.browse("smb://nas/").single() as MediaNode.Item
            assertEquals(mode, NativeGlasses.PANO_MONO, item.format.packing)
            assertEquals(mode, SpatialFormat.Verdict.GUESSED, item.format.verdict)
        }
    }

    @Test
    fun `an unscanned file is still guessed at, from its name`() {
        // Answering "I do not know" would push inference onto every caller, and
        // there are three. The verdict is what says how much to trust it.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"holiday_sbs.mkv","filetype":"file"}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertEquals(NativeGlasses.PANO_SIDE_BY_SIDE, item.format.packing)
        assertEquals(SpatialFormat.Verdict.GUESSED, item.format.verdict)
    }

    // -- Resolving ------------------------------------------------------------

    @Test
    fun `resolving asks kodi to serve the file over http`() {
        answers["Files.PrepareDownload"] =
            result("""{"details":{"path":"vfs/smb%3a%2f%2fnas%2ffilms%2fdive.mkv"},"protocol":"http"}""")
        val item = MediaNode.Item(path = "smb://nas/films/dive.mkv", label = "Dive")
        val playable = provider.resolve(item)!!
        assertEquals(
            "http://127.0.0.1:${server.address.port}/vfs/smb%3a%2f%2fnas%2ffilms%2fdive.mkv",
            playable.uri,
        )
        assertEquals(
            "smb://nas/films/dive.mkv",
            received["Files.PrepareDownload"]!!.getJSONObject("params").getString("path"),
        )
    }

    @Test
    fun `an item kodi will not serve resolves to nothing rather than throwing`() {
        // Some add-ons resolve to a stream only Kodi itself can play. That is a
        // normal outcome — the library offers "open in Kodi" instead — not a
        // failure of the provider.
        val item = MediaNode.Item(path = "plugin://plugin.video.example/play/1", label = "Ep 1")
        assertNull(provider.resolve(item))
    }

    // -- Credentials ----------------------------------------------------------

    @Test
    fun `credentials travel as basic auth on every call`() {
        val secured = KodiProvider(
            host = "127.0.0.1",
            port = server.address.port,
            username = "kodi",
            password = "secret",
        )
        answers["Files.GetSources"] = result("""{"sources":[]}""")
        secured.browse()

        val header = authorizations.last()
        assertNotNull(header)
        assertTrue(header!!.startsWith("Basic "))
        val decoded = String(Base64.getDecoder().decode(header.removePrefix("Basic ")))
        assertEquals("kodi:secret", decoded)
    }

    @Test
    fun `without credentials no authorization header is sent`() {
        answers["Files.GetSources"] = result("""{"sources":[]}""")
        provider.browse()
        assertNull(authorizations.last())
    }

    @Test
    fun `artwork is wrapped in kodi's image endpoint`() {
        // Kodi's image:// references are not fetchable as they stand.
        answers["Files.GetDirectory"] = result(
            """{"files":[{"file":"smb://nas/a.mkv","label":"A","filetype":"file",
                 "thumbnail":"image://smb%3a%2f%2fnas%2fa.jpg/"}]}""",
        )
        val item = provider.browse("smb://nas/").single() as MediaNode.Item
        assertTrue(item.thumbnail!!.startsWith("http://127.0.0.1:"))
        assertTrue(item.thumbnail!!.contains("/image/"))
    }
}
