package adapters

import app.anashot.api.*

/** Free-to-air sports channels. Broadcast schedules and availability vary by region. */
class Sports : ChannelsOnly {
    override val id = "sports"
    override val version = 1
    private val stations = linkedMapOf(
        Channel("oman", "Oman Sports TV", "Oman") to
            "https://partneta.cdn.mgmlcdn.com/omsport/smil:omsport.stream.smil/chunklist.m3u8",
        Channel("kwplus", "KTV Sport Plus", "Kuwait") to
            "https://kwtsplta.cdn.mangomolo.com/spl/smil:spl.stream.smil/chunklist.m3u8",
        Channel("bh1", "Bahrain Sports 1", "Bahrain") to
            "https://5c7b683162943.streamlock.net/live/ngrp:sportsone_all/playlist.m3u8",
        Channel("bh2", "Bahrain Sports 2", "Bahrain") to
            "https://5c7b683162943.streamlock.net/live/ngrp:bahrainsportstwo_all/playlist.m3u8"
    )
    override fun selfTest() {
        check(stations.keys.distinctBy { it.ref }.size == stations.size)
        check(stations.values.all { it.startsWith("https://") })
    }
    override fun listMatches(windowUtc: WindowUtc) = emptyList<Match>()
    override fun listChannels() = stations.keys.toList()
    override fun resolve(eventRef: String) = stations.filterKeys { it.ref == eventRef }.values.map {
        Stream(it, Format.HLS)
    }
}
