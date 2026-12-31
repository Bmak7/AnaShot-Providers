package adapters

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Opt-in native FG and HLS check. Prints counts and status codes, never transient URLs. */
object DramaLiveSmoke {
    @JvmStatic fun main(args: Array<String>) {
        val provider = DramaLive()
        provider.selfTest()
        val channels = provider.listChannels()
        println("DramaLive v${provider.version}: ${channels.size} channels, ${channels.mapNotNull { it.group }.distinct().size} groups")
        check(channels.isNotEmpty())
        val http = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
        try {
            for (ref in listOf("channel:live_tv_qataraljajeera", "channel:live_tv_jsdec")) {
                val streams = provider.resolve(ref)
                check(streams.isNotEmpty())
                println("$ref: ${streams.size} streams, formats=${streams.map { it.format }.distinct()}")
                val candidate = streams.first()
                val text = http.newCall(Request.Builder().url(candidate.url).apply {
                    candidate.headers.forEach { (k, v) -> header(k, v) }
                }.build()).execute().use { response ->
                    check(response.isSuccessful) { "Manifest HTTP ${response.code}" }
                    response.body!!.string()
                }
                check(text.startsWith("#EXTM3U"))
                println("$ref: HLS manifest verified, loopback=${candidate.url.startsWith("http://127.0.0.1:")}")
                if (candidate.url.startsWith("http://127.0.0.1:")) {
                    val segment = text.lineSequence().firstOrNull { it.startsWith("http://127.0.0.1:") } ?: error("No segment routes")
                    http.newCall(Request.Builder().url(segment).head().build()).execute().use {
                        check(it.isSuccessful) { "Segment HEAD HTTP ${it.code}" }
                        println("$ref: rewritten segment HEAD=${it.code}")
                    }
                }
            }
        } finally { DramaLiveRelay.close() }
    }
}
