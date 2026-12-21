package app.anashot.api

/** Published JVM contract. Providers compile against this jar without bundling it. */
const val PROVIDER_API = 2

interface MatchProvider {
    val id: String
    val version: Int

    /** Offline initialization check. Throw if the module cannot function. */
    fun selfTest()
    fun listMatches(windowUtc: WindowUtc): List<Match>
    fun resolve(eventRef: String): List<Stream>
}

/** Unix milliseconds, inclusive start and exclusive end. Calls run on worker threads. */
data class WindowUtc(val start: Long, val end: Long)
enum class Status { SCHEDULED, LIVE, BREAK, FINISHED, POSTPONED, UNKNOWN }
data class Team(val name: String, val badgeUrl: String? = null, val goals: Int? = null)
data class Match(
    val eventRef: String,
    val home: Team,
    val away: Team,
    val competition: String? = null,
    val kickoffUtc: Long? = null,
    val endUtc: Long? = null,
    val status: Status = Status.UNKNOWN,
    val minute: Int? = null,
    val fixtureId: String? = null,
    val channel: String? = null,
    val commentary: String? = null,
    val leagueLogoUrl: String? = null,
    val hasStream: Boolean = true
)

enum class Format { HLS, DASH, MP4, AUTO }

/** Keep transient playback data in memory. Headers apply only to the stream's origin. */
data class Stream(
    val url: String,
    val format: Format,
    val quality: String? = null,
    val commentary: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val expiresUtc: Long? = null
) {
    override fun toString() = "Stream($format, $quality, $commentary)"
}
