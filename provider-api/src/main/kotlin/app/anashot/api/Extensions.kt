package app.anashot.api

import java.io.File

/** Optional v2 capabilities. The host still loads match-only extensions. */
data class Channel(
    val ref: String,
    val name: String,
    val group: String? = null,
    val logoUrl: String? = null
)

interface ChannelProvider : MatchProvider {
    /** A channel ref is opaque, like a match ref, and plays through resolve(). */
    fun listChannels(): List<Channel>
}

interface ChannelsOnly : ChannelProvider
interface ScoresOnly : MatchProvider

/** Optional writable directory for provider-scoped state such as anonymous device sessions. */
interface StatefulProvider : MatchProvider {
    fun initStorage(directory: File)
}

/** Each configured instance is immutable so playing sessions retain their original source. */
interface ConfigurableFeed : MatchProvider {
    val configured: Boolean
    fun withEndpoint(httpsBase: String): MatchProvider
}
