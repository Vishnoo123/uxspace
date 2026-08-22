package com.uxspace.spatial.media

import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kodi as a source of media, over its JSON-RPC interface.
 *
 * This is the answer to "how do we play arbitrary media from arbitrary places"
 * that does not involve writing SMB, WebDAV and UPnP clients, or a plugin system
 * with no plugins. Kodi already has all of it, and `Files.GetDirectory` takes a
 * `plugin://` path like any other — so every add-on the wearer has installed is
 * a source here without a line of add-on code.
 *
 * It hands over more than a file list. Asking for `streamdetails` returns the
 * stereo mode from Kodi's own scan, which is better than this player's inference
 * because it is a reading rather than a guess; and `resume` returns where the
 * film was left, possibly on another screen entirely.
 *
 * ## Licence
 *
 * Kodi is GPL-2.0-or-later. This talks to it across a network API as a separate
 * process, which is the same relationship every Kodi remote has and carries no
 * obligation onto this code. Nothing of Kodi's is bundled; the wearer installs
 * it.
 *
 * ## Setup this cannot do for the wearer
 *
 * Kodi's web server is off by default. It has to be switched on in
 * *Settings → Services → Control → Allow remote control via HTTP*, which is also
 * where the port and credentials live.
 */
class KodiProvider(
    private val host: String,
    private val port: Int = DEFAULT_PORT,
    private val username: String? = null,
    private val password: String? = null,
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
) : MediaProvider {

    override val id: String = "kodi@$host:$port"

    override val label: String = "Kodi ($host)"

    private val base = "http://$host:$port"

    override fun isAvailable(): Boolean = runCatching {
        // Even version numbers are the stable ones; odd means an API under
        // development, which is a reason to be cautious rather than to refuse.
        val version = call("JSONRPC.Version").optJSONObject("version")
        val major = version?.optInt("major", -1) ?: -1
        if (major > 0 && major % 2 != 0) {
            Log.w(TAG, "Kodi reports unstable JSON-RPC version $major")
        }
        major > 0
    }.getOrElse { false }

    /**
     * The provider's top level is Kodi's configured video sources — the shares,
     * folders and add-on entries the wearer already set up over there.
     */
    override fun browse(path: String?): List<MediaNode> =
        if (path == null) sources() else directory(path)

    private fun sources(): List<MediaNode> {
        val result = call("Files.GetSources", JSONObject().put("media", "video"))
        val sources = result.optJSONArray("sources") ?: return emptyList()
        return (0 until sources.length()).mapNotNull { i ->
            val entry = sources.optJSONObject(i) ?: return@mapNotNull null
            val file = entry.optString("file").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MediaNode.Folder(path = file, label = entry.optString("label", file))
        }
    }

    private fun directory(path: String): List<MediaNode> {
        val params = JSONObject()
            .put("directory", path)
            .put("media", "video")
            .put("properties", JSONArray(PROPERTIES))
        val result = call("Files.GetDirectory", params)
        val files = result.optJSONArray("files") ?: return emptyList()
        return (0 until files.length()).mapNotNull { i ->
            files.optJSONObject(i)?.let(::toNode)
        }
    }

    private fun toNode(entry: JSONObject): MediaNode? {
        val file = entry.optString("file").takeIf { it.isNotEmpty() } ?: return null
        val label = entry.optString("label").takeIf { it.isNotEmpty() } ?: file
        val thumbnail = entry.optString("thumbnail")
            .takeIf { it.isNotEmpty() }
            ?.let(::imageUrl)

        if (entry.optString("filetype") == "directory") {
            return MediaNode.Folder(path = file, label = label, thumbnail = thumbnail)
        }

        // Seconds everywhere in this API; milliseconds everywhere in ours.
        val duration = entry.optInt("duration", 0).takeIf { it > 0 }?.let { it * 1000L } ?: -1L
        val resume = entry.optJSONObject("resume")
            ?.optDouble("position", 0.0)
            ?.takeIf { it > 0.0 }
            ?.let { (it * 1000).toLong() }
            ?: -1L

        return MediaNode.Item(
            path = file,
            label = label,
            thumbnail = thumbnail,
            durationMs = duration,
            resumeMs = resume,
            format = formatOf(entry, label),
        )
    }

    /**
     * What Kodi's scan says about the geometry, falling back to inference where
     * it says nothing.
     *
     * The stereo mode is a reading of the file and outranks inference, so it is
     * marked [SpatialFormat.Verdict.CATALOGUED]. The projection is not in the
     * stream details at all — no catalogue records whether a video is a sphere —
     * so it stays inferred, but from Kodi's frame dimensions rather than from a
     * filename alone.
     *
     * An unscanned file still gets an answer, from its name. Returning nothing
     * would leave every caller to infer for itself, and the point of doing it in
     * one place was that three of them disagreeing is worse than any one being
     * wrong.
     */
    private fun formatOf(entry: JSONObject, label: String): SpatialFormat {
        val video = entry.optJSONObject("streamdetails")
            ?.optJSONArray("video")
            ?.optJSONObject(0)
            ?: return FormatInference.guess(label, 0, 0)

        val width = video.optInt("width", 0)
        val height = video.optInt("height", 0)
        // JSON-RPC spells it lowercase even though Kodi's own Python API spells
        // it stereoMode; accept both rather than depend on which is current.
        val stereo = video.optString("stereomode").takeIf { it.isNotEmpty() }
            ?: video.optString("stereoMode").takeIf { it.isNotEmpty() }

        val declared = FormatInference.packingForStereoMode(stereo)
        val packing = declared ?: FormatInference.packingFor(label, width, height)
        return SpatialFormat(
            projection = FormatInference.projectionFor(label, packing, width, height),
            packing = packing,
            verdict = if (declared != null) {
                SpatialFormat.Verdict.CATALOGUED
            } else {
                SpatialFormat.Verdict.GUESSED
            },
        )
    }

    /**
     * Asks Kodi to serve the file over HTTP.
     *
     * `Files.PrepareDownload` answers with a path relative to Kodi's web root,
     * conventionally beginning `vfs/`, and it is used as returned. There are
     * reports of builds that serve the file only with the prefix stripped; if
     * that turns up, the fix belongs here and not in the caller.
     */
    override fun resolve(item: MediaNode.Item): Playable? {
        // A path Kodi cannot serve — an add-on stream it plays internally — has
        // no HTTP form, and PrepareDownload says so rather than failing.
        val details = runCatching {
            call("Files.PrepareDownload", JSONObject().put("path", item.path))
        }.getOrElse {
            Log.w(TAG, "cannot prepare ${item.label}: ${it.message}")
            return null
        }
        val path = details.optJSONObject("details")?.optString("path")
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        return Playable(uri = "$base/${path.trimStart('/')}", headers = authHeader())
    }

    /**
     * A URL for one of Kodi's `image://` references, which are not fetchable as
     * they stand — its web server unwraps them behind `/image/`.
     */
    fun imageUrl(kodiImage: String): String =
        "$base/image/" + URLEncoder.encode(kodiImage, "UTF-8")

    private fun authHeader(): Map<String, String> {
        if (username.isNullOrEmpty()) return emptyMap()
        // java.util.Base64 rather than android.util.Base64: it is available from
        // API 26, does not wrap lines, and leaves this class testable off-device.
        val token = Base64.getEncoder()
            .encodeToString("$username:${password.orEmpty()}".toByteArray(Charsets.UTF_8))
        return mapOf("Authorization" to "Basic $token")
    }

    /**
     * One JSON-RPC call. Returns the `result` object.
     *
     * Blocking; callers are already off the main thread. Both timeouts are set,
     * because a media centre that has gone to sleep accepts the connection and
     * then says nothing, and only the read timeout catches that.
     */
    private fun call(method: String, params: JSONObject? = null): JSONObject {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", method)
            .apply { if (params != null) put("params", params) }
            .toString()

        val connection = (URL("$base/jsonrpc").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            authHeader().forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                throw MediaProviderException("$method: HTTP $code")
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val response = JSONObject(text)
            response.optJSONObject("error")?.let {
                throw MediaProviderException("$method: ${it.optString("message", it.toString())}")
            }
            return response.optJSONObject("result")
                ?: throw MediaProviderException("$method: no result")
        } catch (e: IOException) {
            throw MediaProviderException("$method: ${e.message}", e)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val TAG = "UxSpace/Kodi"

        /** Kodi's web server default, and what its own remotes assume. */
        const val DEFAULT_PORT = 8080

        /**
         * Long enough for a media centre to wake a sleeping disk, short enough
         * that an absent one does not hold the library up.
         */
        const val DEFAULT_TIMEOUT_MS = 8_000

        /**
         * What to ask for per entry. `streamdetails` is the one that matters —
         * it carries the stereo mode and the frame size, which is the difference
         * between reading a file's geometry and guessing it.
         */
        private val PROPERTIES = listOf(
            "file",
            "title",
            "thumbnail",
            "art",
            "duration",
            "resume",
            "streamdetails",
            "playcount",
        )
    }
}
