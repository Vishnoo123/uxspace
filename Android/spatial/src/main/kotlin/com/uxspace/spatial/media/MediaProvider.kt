package com.uxspace.spatial.media

/**
 * A place media can be played from: this phone, a link, a media centre on the
 * network.
 *
 * The contract is Kodi's, which has had two decades to prove it: a provider
 * either **lists** what is at a path, or **resolves** one entry into something
 * playable. Everything a provider needs to service the next call is encoded in
 * the path it handed out, so navigation carries no session.
 *
 * What is deliberately not copied is Kodi's way of choosing between the two.
 * There, an add-on declares an item playable by setting a property on it, and
 * getting that wrong fails at runtime with an invalid handle. Here [MediaNode]
 * is sealed: a folder cannot be resolved and an item cannot be browsed, and
 * neither mistake compiles.
 *
 * Implementations are called off the main thread and may block. They must not
 * block indefinitely — an unreachable share should fail, not hang the library.
 */
interface MediaProvider {

    /** Stable across restarts; used to key playback memory and settings. */
    val id: String

    /** Shown in the library. */
    val label: String

    /**
     * What is at [path], or at the provider's root when it is null.
     *
     * Throws [MediaProviderException] when the provider cannot be reached, so a
     * library of several providers can show one as unavailable and carry on.
     */
    fun browse(path: String? = null): List<MediaNode>

    /**
     * Turns an item into something the player can open.
     *
     * Separate from [browse] because it can be expensive and can expire: a media
     * centre mints a URL for one playback, and an add-on may go and ask a
     * website. Resolve at the moment of playing, not while listing.
     */
    fun resolve(item: MediaNode.Item): Playable?

    /**
     * Whether the provider is usable right now. Cheap; a library may call it to
     * decide what to show before browsing anything.
     */
    fun isAvailable(): Boolean = true
}

/** One entry in a provider's tree. Either a folder or an item, never both. */
sealed interface MediaNode {

    /** Opaque to everyone but the provider that issued it. */
    val path: String

    val label: String

    data class Folder(
        override val path: String,
        override val label: String,
        /** Artwork for the folder, as a URL the library can load, if any. */
        val thumbnail: String? = null,
    ) : MediaNode

    data class Item(
        override val path: String,
        override val label: String,
        val thumbnail: String? = null,
        /** Milliseconds, or -1 when the provider does not know. */
        val durationMs: Long = -1,
        /**
         * Where playback stopped last time, in milliseconds, or -1.
         *
         * Providers that keep their own history — a media centre does — report
         * it here, and it outranks anything remembered locally: the same film
         * may have been watched on another screen.
         */
        val resumeMs: Long = -1,
        /**
         * How the file maps onto geometry.
         *
         * Always present, because a provider that answered "I do not know" would
         * make every caller infer for itself, and there are three of them. What
         * varies is [SpatialFormat.verdict]: a provider that scanned the file
         * says so, one that only saw a name says that instead, and the viewer
         * outranks both.
         */
        val format: SpatialFormat = SpatialFormat(),
    ) : MediaNode
}

/**
 * An item resolved to the point of playing.
 *
 * Short-lived by nature: [uri] may be a one-shot URL and [headers] may carry a
 * token. Resolve again rather than storing it.
 */
data class Playable(
    val uri: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Raised when a provider cannot be reached or answers unusably.
 *
 * A library spanning several providers has to distinguish "this share is down"
 * from "this folder is empty", and an exception is the only way to tell them
 * apart from an empty list.
 */
class MediaProviderException(message: String, cause: Throwable? = null) :
    Exception(message, cause)
