package app.anashot.api

/** Optional v1 capabilities. The host still loads match-only extensions. */
data class Channel(val ref: String, val name: String, val group: String? = null)
interface ChannelProvider : MatchProvider {
    /** A channel ref is opaque, like a match ref, and plays through resolve(). */
    fun listChannels(): List<Channel>
}

interface ChannelsOnly : ChannelProvider
interface ScoresOnly : MatchProvider

/** Each configured instance is immutable so playing sessions retain their original source. */
interface ConfigurableFeed : MatchProvider {
    val configured: Boolean
    fun withEndpoint(httpsBase: String): MatchProvider
}
