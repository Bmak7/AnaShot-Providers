package adapters

import app.anashot.api.WindowUtc
import java.util.Calendar

/** Explicit live-service probe; never runs as part of the offline unit suite. */
object YacineSmoke {
    @JvmStatic fun main(args: Array<String>) {
        val provider = Yacine()
        provider.selfTest()
        val day = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val start = day.timeInMillis
        day.add(Calendar.DAY_OF_MONTH, 1)
        val matches = runCatching { provider.listMatches(WindowUtc(start, day.timeInMillis)) }.getOrDefault(emptyList())
        val channels = provider.listChannels()
        println("YacineTV: ${matches.size} matches, ${channels.size} channels")
        require(channels.isNotEmpty()) { "Live YacineTV channel catalog unavailable" }
        val candidates = (matches.filter { it.hasStream }.map { it.eventRef } +
            channels.filter { it.name.contains("beIN", true) }.map { it.ref } + channels.map { it.ref })
            .distinct().take(8)
        for (ref in candidates) {
            val streams = provider.resolve(ref)
            println("$ref: ${streams.size} streams, formats=${streams.map { it.format }.distinct()}")
            if (streams.isNotEmpty()) return
        }
        error("No supported YacineTV streams resolved from live catalog")
    }
}
