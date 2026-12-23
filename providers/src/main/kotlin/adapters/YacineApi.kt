package adapters

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Yacine TV API client with dual Firebase Remote Config discovery (catalog + playback apps),
 * YacineRouting scheme selection, and Base64 + repeating-XOR (`BASE_KEY + t`) payload decryption.
 */
internal class YacineApi(
    baseClient: OkHttpClient = defaultClient(),
    private val overrideBase: String? = null,
    routingConfigUrl: String = YacineRouting.CONFIG_URL,
    private val installationsUrl: String = INSTALLATIONS_URL,
    private val remoteConfigUrl: String = REMOTE_CONFIG_URL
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

    private val routing = YacineRouting(client, routingConfigUrl)
    private val catalogConfig = RemoteConfigState(CATALOG_APP)
    private val playbackConfig = RemoteConfigState(PLAYBACK_APP)
    private val requests = Semaphore(6)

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
        var syncedAt = 0L
        var lastSyncSucceeded = false
        var etag: String? = null
        var installation: Installation? = null
    }

    fun get(path: String): JSONObject? {
        val isPlayback = PLAYBACK_PATH.matches(path.trim('/'))
        val override = overrideBase?.takeIf { it.isNotBlank() }
        if (override != null) {
            val bases = listOfNotNull(normalizeBase(override, if (isPlayback) "http" else "https"))
            return fetchFirst(path, bases, isPlayback)
        }
        val firstBases = buildCandidates(isPlayback, forceRefresh = false)
        fetchFirst(path, firstBases, isPlayback)?.let { return it }

        // YacineTV rotates playback/catalog domains every few minutes; if every cached host
        // fails (NXDOMAIN/403/timeout), immediately force-refresh routing & Remote Config once.
        routing.invalidate()
        val freshBases = buildCandidates(isPlayback, forceRefresh = true)
            .filterNot { it in firstBases }
        if (freshBases.isEmpty()) return null
        return fetchFirst(path, freshBases, isPlayback)
    }

    private fun buildCandidates(isPlayback: Boolean, forceRefresh: Boolean): List<String> = if (isPlayback) {
        val discovered = syncConfig(playbackConfig, force = forceRefresh)
        routing.bases(
            listOf(
                discovered,
                activePlaybackBaseUrl,
                PLAYBACK_DEFAULT_BASE,
                catalogConfig.configuredBase,
                activeBaseUrl,
                DEFAULT_BASE,
                FALLBACK_BASE
            ),
            playback = true
        )
    } else {
        val discovered = syncConfig(catalogConfig, force = forceRefresh)
        routing.bases(
            listOf(discovered, activeBaseUrl, DEFAULT_BASE, FALLBACK_BASE),
            playback = false
        )
    }

    private fun fetchFirst(path: String, bases: List<String>, isPlayback: Boolean): JSONObject? {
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
                        if (!response.isSuccessful) return@use
                        val body = response.body?.string().orEmpty()
                        val json = decodeResponse(body, response.header("t").orEmpty()) ?: return@use
                        if (json.optJSONArray("data") == null && json.optJSONArray("links") == null) return@use
                        if (isPlayback) activePlaybackBaseUrl = base else activeBaseUrl = base
                        return json
                    }
                } catch (_: IOException) {
                    // Try next scheme/mirror candidate
                }
            }
            return null
        } finally {
            requests.release()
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
                ?: registerInstallation(app)?.also { state.installation = it }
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
        private const val DEFAULT_BASE = "https://def112.ycnapi.com/api"
        private const val FALLBACK_BASE = "https://deft.yacinelive.com/api"
        private const val PLAYBACK_DEFAULT_BASE = "http://de626417.ycnapi.com/api"
        private val PLAYBACK_PATH = Regex("^(?:channel|event)/[^/]+$")
        private const val BASE_KEY = "c!xZj+N9&G@Ev@vw"
        const val API_USER_AGENT = "okhttp/4.12.0"
        private const val CATALOG_CONFIG_TTL_MS = 5 * 60_000L
        private const val PLAYBACK_CONFIG_TTL_MS = 3 * 60_000L
        private const val FAILURE_TTL_MS = 15_000L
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
            certificate = "E404353443FB03A54702D53E2C7563D791D92559",
            appVersion = "3.4",
            appBuild = "12",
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
