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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Yacine TV API client with Firebase Remote Config discovery, YacineRouting scheme selection,
 * and Base64 + repeating-XOR (`BASE_KEY + t`) payload decryption.
 */
internal class YacineApi(
    baseClient: OkHttpClient = defaultClient(),
    private val overrideBase: String? = null,
    routingConfigUrl: String = YacineRouting.CONFIG_URL
) {
    private val client = baseClient.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var activeBaseUrl: String = DEFAULT_BASE
        private set

    private val routing = YacineRouting(client, routingConfigUrl)
    private val configLock = Any()
    private val requests = Semaphore(4)
    private val failedHosts = ConcurrentHashMap<String, Long>()
    private var configuredBase: String = DEFAULT_BASE
    private var tvConfiguredBase: String? = null
    private var syncedAt = 0L
    private var lastSyncSucceeded = false
    private var etag: String? = null
    private var installation: Installation? = null

    private data class Installation(val fid: String, val token: String, val expiresAt: Long)

    fun get(path: String): JSONObject? {
        val override = overrideBase?.takeIf { it.isNotBlank() }
        val bases = if (override != null) {
            listOfNotNull(normalizeBase(override))
        } else {
            val (primary, secondary) = syncConfig()
            val rawCandidates = listOfNotNull(primary, secondary, activeBaseUrl, DEFAULT_BASE, FALLBACK_BASE)
            val all = routing.bases(rawCandidates, path)
            val now = System.currentTimeMillis()
            val healthy = all.filter { base ->
                val host = base.toHttpUrlOrNull()?.host ?: return@filter true
                now - (failedHosts[host] ?: 0L) >= HOST_COOLDOWN_MS
            }
            (healthy + all).distinct()
        }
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
                        base.toHttpUrlOrNull()?.host?.let { failedHosts.remove(it) }
                        activeBaseUrl = base
                        return json
                    }
                } catch (_: IOException) {
                    base.toHttpUrlOrNull()?.host?.let { failedHosts[it] = System.currentTimeMillis() }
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

    private fun syncConfig(): Pair<String, String?> = synchronized(configLock) {
        val ttl = if (lastSyncSucceeded) CONFIG_TTL_MS else FAILURE_TTL_MS
        if (syncedAt > 0L && System.currentTimeMillis() - syncedAt < ttl) {
            return@synchronized configuredBase to tvConfiguredBase
        }
        syncedAt = System.currentTimeMillis()
        lastSyncSucceeded = false
        repeat(2) {
            val session = installation?.takeIf { it.expiresAt > System.currentTimeMillis() }
                ?: registerInstallation()?.also { installation = it }
                ?: return@synchronized configuredBase to tvConfiguredBase
            val payload = JSONObject().apply {
                put("appVersion", "3.4")
                put(
                    "firstOpenTime",
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .format(Date())
                )
                put("timeZone", "Asia/Baghdad")
                put("appInstanceIdToken", session.token)
                put("languageCode", "ar-IQ")
                put("appBuild", "12")
                put("appInstanceId", session.fid)
                put("countryCode", "IQ")
                put("analyticsUserProperties", JSONObject())
                put("appId", APP_ID)
                put("platformVersion", "36")
                put("sdkVersion", "22.0.0")
                put("packageName", PACKAGE_NAME)
            }
            val builder = firebaseRequest(
                "https://firebaseremoteconfig.googleapis.com/v1/projects/$PROJECT_NUMBER/namespaces/firebase:fetch"
            )
                .header("X-Goog-Firebase-Installations-Auth", session.token)
                .header("X-Firebase-RC-Fetch-Type", "BASE/1")
                .post(payload.toString().toRequestBody(JSON_TYPE))
            etag?.let { builder.header("If-None-Match", it) }
            try {
                client.newCall(builder.build()).execute().use { response ->
                    if (response.code == 401 || response.code == 403) {
                        installation = null
                        return@use
                    }
                    if (response.code == 304) {
                        lastSyncSucceeded = true
                        return@synchronized configuredBase to tvConfiguredBase
                    }
                    if (!response.isSuccessful) return@synchronized configuredBase to tvConfiguredBase
                    val body = response.body?.string().orEmpty()
                    val json = runCatching { JSONObject(body) }.getOrNull()
                        ?: return@synchronized configuredBase to tvConfiguredBase
                    response.header("ETag")?.let { etag = it }
                    if (json.text("state") == "UPDATE") {
                        val entries = json.optJSONObject("entries")
                        entries?.text("defaults")?.let { normalizeBase(it) }?.let { configuredBase = it }
                        entries?.text("tv_defaults")?.let { normalizeBase(it) }?.let { tvConfiguredBase = it }
                    }
                    lastSyncSucceeded = true
                    return@synchronized configuredBase to tvConfiguredBase
                }
            } catch (_: IOException) {
                return@synchronized configuredBase to tvConfiguredBase
            }
        }
        configuredBase to tvConfiguredBase
    }

    private fun registerInstallation(): Installation? {
        val bytes = ByteArray(17).also { SecureRandom().nextBytes(it) }
        bytes[0] = ((bytes[0].toInt() and 0x0f) or 0x70).toByte()
        val fid = Base64Compat.encode(bytes, urlSafeNoPad = true).take(22)
        val payload = JSONObject().apply {
            put("fid", fid)
            put("appId", APP_ID)
            put("authVersion", "FIS_v2")
            put("sdkVersion", "a:18.0.0")
        }
        val request = firebaseRequest(
            "https://firebaseinstallations.googleapis.com/v1/projects/$PROJECT_ID/installations"
        )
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

    private fun firebaseRequest(url: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Content-Type", "application/json")
        .header("X-Android-Package", PACKAGE_NAME)
        .header("X-Android-Cert", CERTIFICATE)
        .header("X-Goog-Api-Key", API_KEY)
        .header("User-Agent", "Dalvik/2.1.0 (Linux; U; Android 16; RMX5061 Build/BP2A.250605.015)")

    private fun normalizeBase(value: String): String? {
        val raw = value.trim()
        if (raw.isBlank()) return null
        val parsed = (if (raw.startsWith("https://") || raw.startsWith("http://")) raw else "https://$raw")
            .toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath.trimEnd('/').ifBlank { "/api" }
        return parsed.newBuilder().encodedPath(path).query(null).fragment(null).build().toString().trimEnd('/')
    }

    companion object {
        private const val DEFAULT_BASE = "https://def90.ycnapi.com/api"
        private const val FALLBACK_BASE = "https://deft.yacinelive.com/api"
        private const val BASE_KEY = "c!xZj+N9&G@Ev@vw"
        const val API_USER_AGENT = "okhttp/4.12.0"
        private const val CONFIG_TTL_MS = 30 * 60_000L
        private const val FAILURE_TTL_MS = 30_000L
        private const val HOST_COOLDOWN_MS = 180_000L
        private const val PROJECT_ID = "ycntv-7a08e"
        private const val PROJECT_NUMBER = "692330584196"
        private const val APP_ID = "1:692330584196:android:68ea9f0c920aa17904cad1"
        private const val API_KEY = "AIzaSyDRKL14PPiXzk7qNUNLgV2IsjasxNpWLeU"
        private const val PACKAGE_NAME = "ver3.ycntivi.off"
        private const val CERTIFICATE = "E404353443FB03A54702D53E2C7563D791D92559"
        private val JSON_TYPE = "application/json".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}
