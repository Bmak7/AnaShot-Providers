package adapters

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Yacine TV API client with dual Firebase Remote Config discovery (catalog + playback apps),
 * private/public YacineRouting scheme selection, stale-catalog quarantine, and
 * Base64 + repeating-XOR (`BASE_KEY + t`) payload decryption.
 */
internal class YacineApi(
    baseClient: OkHttpClient = defaultClient(),
    private val overrideBase: String? = null,
    routingConfigUrl: String = YacineRouting.CONFIG_URL,
    private val installationsUrl: String = INSTALLATIONS_URL,
    private val remoteConfigUrl: String = REMOTE_CONFIG_URL,
    privateRouterUrl: String? = null,
    privateRouterSecret: String? = null
) {
    private val client = baseClient.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    var activeBaseUrl: String = DEFAULT_BASE
        private set

    @Volatile
    var activePlaybackBaseUrl: String = PLAYBACK_DEFAULT_BASE
        private set

    @Volatile
    var lastPlaybackSaw404: Boolean = false
        private set

    private val routing = YacineRouting(
        client = client,
        configUrl = routingConfigUrl,
        privateRouterUrl = privateRouterUrl,
        privateRouterSecret = privateRouterSecret
    )
    private val catalogConfig = RemoteConfigState(CATALOG_APP)
    private val playbackConfig = RemoteConfigState(PLAYBACK_APP)
    private val demotedCatalogHosts = ConcurrentHashMap<String, Long>()
    private val requests = Semaphore(6)
    private val storageLock = Any()

    @Volatile
    private var storageFile: File? = null

    fun attachStorage(directory: File) {
        synchronized(storageLock) {
            runCatching { directory.mkdirs() }
            val file = File(directory, "yacine_state.json")
            storageFile = file
            loadPersistedStateLocked(file)
        }
    }

    private fun loadPersistedStateLocked(file: File) {
        if (!file.isFile) return
        val now = System.currentTimeMillis()
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            root.optJSONObject("demotedCatalogHosts")?.let { obj ->
                for (host in obj.keys()) {
                    val until = obj.optLong(host, 0L)
                    if (until > now) demotedCatalogHosts[host.lowercase(Locale.ROOT)] = until
                }
            }
            root.text("activeBaseUrl")?.let { normalizeBase(it, "https") }?.let { base ->
                if (!isDemotedCatalogBase(base, now)) activeBaseUrl = base
            }
            root.text("activePlaybackBaseUrl")?.let { normalizeBase(it, "http") }?.let { base ->
                activePlaybackBaseUrl = base
            }
            fun loadInstall(key: String, state: RemoteConfigState) {
                val obj = root.optJSONObject(key) ?: return
                val fid = obj.text("fid") ?: return
                val token = obj.text("token") ?: return
                val expiresAt = obj.optLong("expiresAt", 0L)
                if (expiresAt > now) {
                    state.installation = Installation(fid, token, expiresAt)
                }
            }
            loadInstall("catalogInstall", catalogConfig)
            loadInstall("playbackInstall", playbackConfig)
        }
    }

    private fun persistState() {
        val file = storageFile ?: return
        synchronized(storageLock) {
            val now = System.currentTimeMillis()
            runCatching {
                val root = JSONObject()
                root.put("activeBaseUrl", activeBaseUrl)
                root.put("activePlaybackBaseUrl", activePlaybackBaseUrl)
                val demoted = JSONObject()
                for ((host, until) in demotedCatalogHosts) {
                    if (until > now) demoted.put(host, until)
                }
                root.put("demotedCatalogHosts", demoted)
                fun putInstall(key: String, inst: Installation?) {
                    if (inst != null && inst.expiresAt > now) {
                        root.put(
                            key,
                            JSONObject()
                                .put("fid", inst.fid)
                                .put("token", inst.token)
                                .put("expiresAt", inst.expiresAt)
                        )
                    }
                }
                putInstall("catalogInstall", catalogConfig.installation)
                putInstall("playbackInstall", playbackConfig.installation)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private data class Installation(val fid: String, val token: String, val expiresAt: Long)

    private data class RemoteConfigApp(
        val appId: String,
        val packageName: String,
        val certificate: String,
        val appVersion: String,
        val appBuild: String,
        val defaultBase: String,
        val defaultScheme: String
    )

    private class RemoteConfigState(val app: RemoteConfigApp) {
        val lock = Any()
        @Volatile var configuredBase: String = app.defaultBase
        @Volatile var extraBases: List<String> = emptyList()
        var syncedAt = 0L
        var lastSyncSucceeded = false
        var etag: String? = null
        var installation: Installation? = null
    }

    fun demoteCatalogBase(base: String) {
        val host = base.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return
        demotedCatalogHosts[host] = System.currentTimeMillis() + CATALOG_DEMOTE_TTL_MS
        if (activeBaseUrl.toHttpUrlOrNull()?.host?.equals(host, ignoreCase = true) == true) {
            activeBaseUrl = CATALOG_MIRROR_BASE
        }
        persistState()
    }

    fun invalidateRouting() {
        routing.invalidate()
    }

    fun probeChannelPlayable(channelId: String): Boolean {
        val root = get("/channel/$channelId") ?: return false
        val arr = root.optJSONArray("data") ?: root.optJSONArray("links") ?: return false
        return arr.length() > 0
    }

    fun get(path: String): JSONObject? {
        val isPlayback = PLAYBACK_PATH.matches(path.trim('/'))
        val override = overrideBase?.takeIf { it.isNotBlank() }
        if (override != null) {
            val bases = listOfNotNull(normalizeBase(override, if (isPlayback) "http" else "https"))
            return fetchFirst(path, bases, isPlayback)
        }
        val firstBases = buildCandidates(isPlayback, forceRefresh = false)
        val firstAttempt = fetchFirstResult(path, firstBases, isPlayback)
        if (firstAttempt.json != null && !firstAttempt.emptyEvents) return firstAttempt.json

        // YacineTV rotates domains every few minutes and periodically poisons legacy catalog
        // hosts with fake "not original version" warnings or empty /events. Immediately refresh
        // routing & Remote Config (including the live PLAYBACK_APP host over HTTPS) to self-heal.
        routing.invalidate()
        val freshBases = buildCandidates(isPlayback, forceRefresh = true, includeLivePlaybackForCatalog = true)
            .filterNot { it in firstBases }
        if (freshBases.isNotEmpty()) {
            val freshAttempt = fetchFirstResult(path, freshBases, isPlayback)
            if (freshAttempt.json != null) return freshAttempt.json
        }
        return firstAttempt.json
    }

    private fun isDemotedCatalogBase(base: String, now: Long = System.currentTimeMillis()): Boolean {
        val host = base.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        val until = demotedCatalogHosts[host] ?: return false
        if (until <= now) {
            demotedCatalogHosts.remove(host)
            return false
        }
        return true
    }

    private fun buildCandidates(
        isPlayback: Boolean,
        forceRefresh: Boolean,
        includeLivePlaybackForCatalog: Boolean = false
    ): List<String> = if (isPlayback) {
        val discovered = syncConfig(playbackConfig, force = forceRefresh)
        routing.bases(
            buildList {
                add(discovered)
                add(activePlaybackBaseUrl)
                addAll(playbackConfig.extraBases)
                add(PLAYBACK_DEFAULT_BASE)
                add(catalogConfig.configuredBase)
                add(activeBaseUrl)
                add(CATALOG_MIRROR_BASE)
                add(DEFAULT_BASE)
                add(FALLBACK_BASE)
            },
            playback = true
        )
    } else {
        val discovered = syncConfig(catalogConfig, force = forceRefresh)
        val livePlayback = if (includeLivePlaybackForCatalog) {
            toHttpsBase(syncConfig(playbackConfig, force = forceRefresh))
        } else {
            toHttpsBase(activePlaybackBaseUrl).takeIf { activePlaybackBaseUrl != PLAYBACK_DEFAULT_BASE }
        }
        val candidates = buildList {
            if (includeLivePlaybackForCatalog && livePlayback != null) add(livePlayback)
            add(discovered)
            add(activeBaseUrl)
            if (!includeLivePlaybackForCatalog && livePlayback != null) add(livePlayback)
            add(CATALOG_MIRROR_BASE)
            add(DEFAULT_BASE)
            add(FALLBACK_BASE)
        }
        val ordered = routing.bases(candidates, playback = false)
        val now = System.currentTimeMillis()
        val healthy = ordered.filterNot { isDemotedCatalogBase(it, now) }
        val demoted = ordered.filter { isDemotedCatalogBase(it, now) }
        healthy + demoted
    }

    private fun toHttpsBase(base: String): String =
        if (base.startsWith("http://")) "https://" + base.removePrefix("http://") else base

    private data class FetchResult(val json: JSONObject?, val emptyEvents: Boolean = false)

    private fun fetchFirst(path: String, bases: List<String>, isPlayback: Boolean): JSONObject? =
        fetchFirstResult(path, bases, isPlayback).json

    private fun fetchFirstResult(path: String, bases: List<String>, isPlayback: Boolean): FetchResult {
        val trimmedPath = path.trim('/')
        val isEventsPath = trimmedPath == "events"
        var emptyEventsFallback: JSONObject? = null
        var saw404 = false
        requests.acquire()
        try {
            for (base in bases) {
                val url = base.trimEnd('/') + "/" + path.trimStart('/')
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", API_USER_AGENT)
                        .header("Accept", "application/json")
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (response.code == 404 && isPlayback) saw404 = true
                        if (!response.isSuccessful) return@use
                        val body = response.body?.string().orEmpty()
                        val json = decodeResponse(body, response.header("t").orEmpty()) ?: return@use
                        val data = json.optJSONArray("data")
                        if (data == null && json.optJSONArray("links") == null) return@use
                        if (!isPlayback && isPoisonedCatalog(json)) {
                            demoteCatalogBase(base)
                            return@use
                        }
                        if (isEventsPath && data != null && data.length() == 0) {
                            if (emptyEventsFallback == null) emptyEventsFallback = json
                            return@use
                        }
                        if (isPlayback) {
                            lastPlaybackSaw404 = false
                            if (activePlaybackBaseUrl != base) {
                                activePlaybackBaseUrl = base
                                persistState()
                            }
                        } else {
                            if (activeBaseUrl != base) {
                                activeBaseUrl = base
                                persistState()
                            }
                        }
                        return FetchResult(json, emptyEvents = false)
                    }
                } catch (_: IOException) {
                    // Try next scheme/mirror candidate
                }
            }
            if (isPlayback) lastPlaybackSaw404 = saw404
            return FetchResult(emptyEventsFallback, emptyEvents = emptyEventsFallback != null)
        } finally {
            requests.release()
        }
    }

    internal fun isPoisonedCatalog(json: JSONObject): Boolean {
        val rows = json.optJSONArray("data")?.rows().orEmpty()
        if (rows.isEmpty()) return false
        return rows.any { row ->
            val text = "${row.text("name").orEmpty()} ${row.text("title").orEmpty()}".lowercase(Locale.ROOT)
            POISON_MARKERS.any { it in text }
        }
    }

    internal fun decodeResponse(body: String, timestamp: String): JSONObject? {
        fun parse(value: String): JSONObject? = runCatching { JSONObject(value) }.getOrNull()
        val text = body.trim()
        if (text.startsWith("{")) return parse(text)
        val bytes = runCatching { Base64Compat.decode(text) }.getOrNull() ?: return null
        val key = (BASE_KEY + timestamp).toByteArray(Charsets.UTF_8)
        if (key.isEmpty()) return null
        val decoded = ByteArray(bytes.size) { index ->
            (bytes[index].toInt() xor key[index % key.size].toInt()).toByte()
        }
        return parse(String(decoded, Charsets.UTF_8))
    }

    private fun syncConfig(state: RemoteConfigState, force: Boolean = false): String = synchronized(state.lock) {
        val successTtl = if (state === playbackConfig) PLAYBACK_CONFIG_TTL_MS else CATALOG_CONFIG_TTL_MS
        val ttl = if (state.lastSyncSucceeded) successTtl else FAILURE_TTL_MS
        if (!force && state.syncedAt > 0L && System.currentTimeMillis() - state.syncedAt < ttl) {
            return@synchronized state.configuredBase
        }
        if (force) state.etag = null
        state.syncedAt = System.currentTimeMillis()
        state.lastSyncSucceeded = false
        val app = state.app
        repeat(2) {
            val session = state.installation?.takeIf { it.expiresAt > System.currentTimeMillis() }
                ?: registerInstallation(app)?.also {
                    state.installation = it
                    persistState()
                }
                ?: return@synchronized state.configuredBase
            val payload = JSONObject().apply {
                put("appVersion", app.appVersion)
                put(
                    "firstOpenTime",
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .format(Date())
                )
                put("timeZone", "Asia/Baghdad")
                put("appInstanceIdToken", session.token)
                put("languageCode", "ar-IQ")
                put("appBuild", app.appBuild)
                put("appInstanceId", session.fid)
                put("countryCode", "IQ")
                put("analyticsUserProperties", JSONObject())
                put("appId", app.appId)
                put("platformVersion", "36")
                put("sdkVersion", "22.0.0")
                put("packageName", app.packageName)
            }
            val builder = firebaseRequest(remoteConfigUrl, app)
                .header("X-Goog-Firebase-Installations-Auth", session.token)
                .header("X-Firebase-RC-Fetch-Type", "BASE/1")
                .post(payload.toString().toRequestBody(JSON_TYPE))
            state.etag?.let { builder.header("If-None-Match", it) }
            try {
                client.newCall(builder.build()).execute().use { response ->
                    if (response.code == 401 || response.code == 403) {
                        state.installation = null
                        return@use
                    }
                    if (response.code == 304) {
                        state.lastSyncSucceeded = true
                        return@synchronized state.configuredBase
                    }
                    if (!response.isSuccessful) return@synchronized state.configuredBase
                    val body = response.body?.string().orEmpty()
                    val json = runCatching { JSONObject(body) }.getOrNull()
                        ?: return@synchronized state.configuredBase
                    response.header("ETag")?.let { state.etag = it }
                    if (json.text("state") == "UPDATE") {
                        val entries = json.optJSONObject("entries")
                        entries?.text("defaults")?.let { normalizeBase(it, app.defaultScheme) }
                            ?.let { state.configuredBase = it }
                        if (entries != null) {
                            val extras = mutableListOf<String>()
                            for (key in entries.keys()) {
                                if (key == "defaults") continue
                                entries.text(key)?.let { normalizeBase(it, app.defaultScheme) }?.let { extras += it }
                            }
                            state.extraBases = extras.distinct()
                        }
                    }
                    state.lastSyncSucceeded = true
                    return@synchronized state.configuredBase
                }
            } catch (_: IOException) {
                return@synchronized state.configuredBase
            }
        }
        state.configuredBase
    }

    private fun registerInstallation(app: RemoteConfigApp): Installation? {
        val bytes = ByteArray(17).also { SecureRandom().nextBytes(it) }
        bytes[0] = ((bytes[0].toInt() and 0x0f) or 0x70).toByte()
        val fid = Base64Compat.encode(bytes, urlSafeNoPad = true).take(22)
        val payload = JSONObject().apply {
            put("fid", fid)
            put("appId", app.appId)
            put("authVersion", "FIS_v2")
            put("sdkVersion", "a:18.0.0")
        }
        val request = firebaseRequest(installationsUrl, app)
            .header("x-firebase-client", "H4sIAAAAAAAA_6tWykhNLCpJSk0sKVayio7VUSpLLSrOzM9TslIyUqoFAFyivEQfAAAA")
            .post(payload.toString().toRequestBody(JSON_TYPE))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string().orEmpty()
                val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
                val auth = root.optJSONObject("authToken") ?: return null
                val token = auth.text("token") ?: return null
                val lifetime = auth.text("expiresIn")?.removeSuffix("s")?.toLongOrNull() ?: 3600L
                Installation(
                    fid = root.text("fid") ?: fid,
                    token = token,
                    expiresAt = System.currentTimeMillis() + (lifetime - 60).coerceIn(0, 604_800) * 1000
                )
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun firebaseRequest(url: String, app: RemoteConfigApp): Request.Builder = Request.Builder()
        .url(url)
        .header("Content-Type", "application/json")
        .header("X-Android-Package", app.packageName)
        .header("X-Android-Cert", app.certificate)
        .header("X-Goog-Api-Key", API_KEY)
        .header("User-Agent", "Dalvik/2.1.0 (Linux; U; Android 16; RMX5061 Build/BP2A.250605.015)")

    private fun normalizeBase(value: String, defaultScheme: String = "https"): String? {
        val raw = value.trim()
        if (raw.isBlank()) return null
        val parsed = (if (raw.startsWith("https://") || raw.startsWith("http://")) raw else "$defaultScheme://$raw")
            .toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath.trimEnd('/').ifBlank { "/api" }
        return parsed.newBuilder().encodedPath(path).query(null).fragment(null).build().toString().trimEnd('/')
    }

    companion object {
        private const val CATALOG_MIRROR_BASE = "https://xxx004.ycnapi.com/api"
        private const val DEFAULT_BASE = "https://def112.ycnapi.com/api"
        private const val FALLBACK_BASE = "https://deft.yacinelive.com/api"
        private const val PLAYBACK_DEFAULT_BASE = "http://de626417.ycnapi.com/api"
        private val PLAYBACK_PATH = Regex("^(?:channel|event)/[^/]+$")
        private val POISON_MARKERS = listOf(
            "ليست الاصلية",
            "ليست الأصلية",
            "النسخة الاصلية",
            "النسخة الأصلية",
            "yacineapk.tv",
            "not the original"
        )
        private const val BASE_KEY = "c!xZj+N9&G@Ev@vw"
        const val API_USER_AGENT = "okhttp/4.12.0"
        private const val CATALOG_CONFIG_TTL_MS = 5 * 60_000L
        private const val PLAYBACK_CONFIG_TTL_MS = 3 * 60_000L
        private const val FAILURE_TTL_MS = 15_000L
        private const val CATALOG_DEMOTE_TTL_MS = 15 * 60_000L
        private const val PROJECT_ID = "ycntv-7a08e"
        private const val PROJECT_NUMBER = "692330584196"
        private const val API_KEY = "AIzaSyDRKL14PPiXzk7qNUNLgV2IsjasxNpWLeU"
        private const val INSTALLATIONS_URL =
            "https://firebaseinstallations.googleapis.com/v1/projects/$PROJECT_ID/installations"
        private const val REMOTE_CONFIG_URL =
            "https://firebaseremoteconfig.googleapis.com/v1/projects/$PROJECT_NUMBER/namespaces/firebase:fetch"
        private val CATALOG_APP = RemoteConfigApp(
            appId = "1:692330584196:android:68ea9f0c920aa17904cad1",
            packageName = "ver3.ycntivi.off",
            certificate = "81E2354EE2CCF71ADA90394F6C8BF74C66B01DB6",
            appVersion = "3.1",
            appBuild = "4",
            defaultBase = DEFAULT_BASE,
            defaultScheme = "https"
        )
        private val PLAYBACK_APP = RemoteConfigApp(
            appId = "1:692330584196:android:df021404468b881f04cad1",
            packageName = "com.ytv.pronew",
            certificate = "5088D66753061B1B1D7698E91EDADB4DE2C378D7",
            appVersion = "1.0",
            appBuild = "1",
            defaultBase = PLAYBACK_DEFAULT_BASE,
            defaultScheme = "http"
        )
        private val JSON_TYPE = "application/json".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}
