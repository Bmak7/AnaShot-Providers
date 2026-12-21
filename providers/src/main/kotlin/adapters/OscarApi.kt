package adapters

import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * OscarTV 1.1.6 domain discovery, IronGuard signing, and per-installation V3 ECDSA + AES-256-GCM
 * playback session management. Also supports direct feed overrides for local lab testing.
 */
internal class OscarApi(
    baseClient: OkHttpClient = defaultClient(),
    private val overrideBase: String? = null,
    private val configurationUrls: List<String> = CONFIGURATION_URLS,
    private val fallbackHost: String = DEFAULT_HOST
) {
    private val client = baseClient.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val discoveryLock = Any()
    private val sessionLock = Any()
    private var discoveryAt = 0L

    @Volatile
    private var hosts: List<String> = DEFAULT_HOSTS.ifEmpty { listOf(fallbackHost) }

    @Volatile
    private var activeHost: String = fallbackHost

    @Volatile
    private var posterHost: String = "https://img.getmostjson.shop"

    @Volatile
    private var storageFile: File? = null

    private val clockOffsets = ConcurrentHashMap<String, Long>()
    private val failedHosts = ConcurrentHashMap<String, Long>()
    private val catalogCache = ConcurrentHashMap<String, Pair<Long, String>>()

    @Volatile
    private var session: Session? = null
    private var sessionLoaded = false
    private var registrationFailedAt = 0L

    private val isLoopbackFeed: Boolean
        get() = overrideBase?.startsWith("http://127.0.0.1:18731/") == true

    val activeBaseUrl: String
        get() = overrideBase?.takeIf { it.isNotBlank() }?.trimEnd('/') ?: activeHost

    fun attachStorage(directory: File) {
        directory.mkdirs()
        storageFile = File(directory, "oscar_session.json")
    }

    fun imageUrl(path: String?): String {
        val value = path.orEmpty().trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
        if (value.isEmpty()) return ""
        if (value.startsWith("//")) return "https:$value"
        return value.toHttpUrlOrNull()?.toString()
            ?: ((if (value.trimStart('/').startsWith("img/")) posterHost else activeBaseUrl) +
                "/" + value.trimStart('/'))
    }

    fun get(path: String): String? {
        if (isLoopbackFeed) {
            return executeDirect(overrideBase!!.trimEnd('/') + path, null)
        }
        discover()
        return if (path.startsWith("/v3/")) playbackRequest(path, null)
        else execute(path, null, null, cacheable = true)
    }

    fun resolve(type: String, contentId: String, linkId: Int): JSONObject? {
        val cid = contentId.toIntOrNull() ?: return null
        if (linkId <= 0) return null
        val body = JSONObject()
            .put("t", type)
            .put("cid", cid)
            .put("k", "watch")
            .put("lid", linkId)
            .toString()
        if (isLoopbackFeed) {
            val raw = executeDirect(overrideBase!!.trimEnd('/') + "/v3/resolve.php", body) ?: return null
            return runCatching { JSONObject(raw).optJSONObject("data") }.getOrNull()
        }
        discover()
        val raw = playbackRequest("/v3/resolve.php", body) ?: return null
        return runCatching { JSONObject(raw).optJSONObject("data") }.getOrNull()
    }

    private fun executeDirect(url: String, body: String?): String? {
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (body != null) {
            builder.post(body.toRequestBody(JSON_TYPE))
        }
        return try {
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun playbackRequest(path: String, body: String?): String? {
        val first = credentials() ?: return null
        val result = execute(path, body, first, cacheable = false)
        if (result != null || session === first) return result
        val refreshed = credentials() ?: return null
        return execute(path, body, refreshed, cacheable = false)
    }

    private fun discover() = synchronized(discoveryLock) {
        if (!overrideBase.isNullOrBlank()) return@synchronized
        if (System.currentTimeMillis() - discoveryAt < 30 * 60_000L) return@synchronized
        for (endpoint in configurationUrls) {
            try {
                client.newCall(Request.Builder().url(endpoint).build()).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val configuration = decodeConfiguration(response.body?.string().orEmpty())
                    val candidates = configuration.domains
                    if (candidates.isEmpty()) return@use
                    hosts = candidates
                    if (activeHost !in candidates) activeHost = candidates.first()
                    configuration.posterCdn?.let { posterHost = it }
                    discoveryAt = System.currentTimeMillis()
                    return@synchronized
                }
            } catch (_: Exception) {
                // Try next mirror.
            }
        }
        discoveryAt = System.currentTimeMillis() - 29 * 60_000L
    }

    private fun orderedCandidates(): List<String> {
        overrideBase?.takeIf { it.isNotBlank() }?.let {
            return listOf(it.trimEnd('/').removeSuffix("/api"))
        }
        val now = System.currentTimeMillis()
        val all = (listOf(activeHost) + hosts + DEFAULT_HOSTS).map { it.trimEnd('/') }.distinct()
        val workers = all.filter { it.contains("workers.dev", ignoreCase = true) }
        val nonWorkers = all.filterNot { it.contains("workers.dev", ignoreCase = true) }
        val interleaved = buildList {
            addAll(nonWorkers.take(2))
            addAll(workers)
            addAll(nonWorkers.drop(2))
        }.distinct()
        val healthy = interleaved.filter { host ->
            val failedAt = failedHosts[host] ?: 0L
            now - failedAt >= HOST_COOLDOWN_MS
        }
        return (healthy + interleaved).distinct().take(10)
    }

    private fun execute(
        path: String,
        body: String?,
        credentials: Session?,
        cacheable: Boolean,
        deviceId: String? = credentials?.deviceId,
        authorization: String? = credentials?.authorization
    ): String? {
        val candidates = orderedCandidates()
        for (host in candidates) {
            try {
                if (!syncClock(host)) {
                    failedHosts[host] = System.currentTimeMillis()
                    continue
                }
                val url = (host.trimEnd('/') + "/api" + path).toHttpUrlOrNull() ?: continue
                val bytes = body?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
                val builder = Request.Builder().url(url).header("User-Agent", API_UA)
                deviceId?.let { builder.header("X-Device-Id", it) }
                authorization?.let { builder.header("Authorization", "Bearer $it") }
                if (body != null) builder.post(bytes.toRequestBody(JSON_TYPE))
                val ts = timestamp(host)
                ironHeaders(url.encodedPath, ts).forEach { (k, v) -> builder.header(k, v) }
                val nonce = base64Url(ByteArray(32).also { random.nextBytes(it) })
                if (credentials != null) {
                    signedHeaders(builder.build(), bytes, credentials.keyPair, credentials.deviceId, ts, nonce)
                        .forEach { (k, v) -> builder.header(k, v) }
                }
                client.newCall(builder.build()).execute().use { response ->
                    var text = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        if (response.header("X-Content-Encrypted").equals("AES-256-GCM", true)) {
                            text = decryptResponse(
                                text,
                                requireNotNull(credentials).secret,
                                credentials.keyId,
                                nonce,
                                ts
                            )
                        }
                        val root = JSONObject(text)
                        val status = root.optString("status")
                        if (status !in listOf("success", "ok")) return@use
                        if (activeHost != host) {
                            activeHost = host
                            registrationFailedAt = 0L
                        }
                        failedHosts.remove(host)
                        if (cacheable) {
                            if (catalogCache.size >= 96) catalogCache.clear()
                            catalogCache[path] = System.currentTimeMillis() to text
                        }
                        return text
                    }
                    if (
                        credentials != null &&
                        (response.code == 401 ||
                            (response.code == 403 && response.header("X-V3-Reason") == "unknown_key"))
                    ) {
                        session = null
                        return null
                    }
                    if (response.code in listOf(400, 401, 404)) return null
                    if (response.code >= 500 || response.code == 403) {
                        failedHosts[host] = System.currentTimeMillis()
                    }
                }
            } catch (_: Exception) {
                failedHosts[host] = System.currentTimeMillis()
            }
        }
        return if (cacheable) {
            catalogCache[path]?.takeIf { System.currentTimeMillis() - it.first < 30 * 60_000L }?.second
        } else null
    }

    private fun credentials(): Session? = synchronized(sessionLock) {
        if (!sessionLoaded) {
            sessionLoaded = true
            session = runCatching {
                storageFile?.takeIf { it.isFile }?.readText()?.let { Session.restore(JSONObject(it)) }
            }.getOrNull()
        }
        session?.let { return@synchronized it }
        if (System.currentTimeMillis() - registrationFailedAt < 5_000L) return@synchronized null
        try {
            val deviceId = UUID.randomUUID().toString()
            val anonBody = JSONObject()
                .put("device_id", deviceId)
                .put("platform", "mobile")
                .put("app_version", "1.1.6")
                .toString()
            val guest = execute("/auth/anonymous.php", anonBody, null, false, deviceId)
                ?.let { JSONObject(it).optJSONObject("data") }
                ?: throw IOException("Guest session unavailable")
            val authorization = guest.getString("token").also { require(it.isNotBlank()) }
            execute(
                "/v3/devices/challenge.php",
                JSONObject().put("device_id", deviceId).toString(),
                null,
                false,
                deviceId,
                authorization
            )
            val keyPair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val body = JSONObject()
                .put("device_id", deviceId)
                .put("public_key", pem(keyPair))
                .put("platform", "android")
                .put("app_version", "1.1.6")
                .put(
                    "attest",
                    JSONObject()
                        .put("file", CERT)
                        .put("raw", CERT)
                        .put("pm", CERT)
                        .put("hook", 0)
                        .put("acf", "ok")
                        .toString()
                )
                .toString()
            val result = execute("/v3/devices/register.php", body, null, false, deviceId, authorization)
                ?.let { JSONObject(it) }
                ?: throw IOException("Registration unavailable")
            val secret = hexBytes(result.getString("device_secret"))
            require(secret.size == 32)
            val registered = Session(deviceId, result.getString("key_id"), keyPair, secret, authorization)
            require(registered.keyId == hex(sha256(keyPair.public.encoded)))
            runCatching { storageFile?.writeText(registered.json().toString()) }
            session = registered
            registered
        } catch (_: Exception) {
            registrationFailedAt = System.currentTimeMillis()
            null
        }
    }

    private fun syncClock(host: String): Boolean {
        if (clockOffsets.containsKey(host)) return true
        return try {
            client.newCall(
                Request.Builder().url("$host/api/ping.php").header("User-Agent", API_UA).build()
            ).execute().use { response ->
                if (!response.isSuccessful) return false
                val raw = response.body?.string().orEmpty()
                val bodyTs = runCatching { JSONObject(raw).optLong("ts", 0L) }.getOrDefault(0L)
                val ts = response.headers.getDate("Date")?.time?.div(1000) ?: bodyTs
                if (ts > 0) clockOffsets[host] = ts - System.currentTimeMillis() / 1000
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun timestamp(host: String) =
        (System.currentTimeMillis() / 1000 + (clockOffsets[host] ?: 0L)).toString()

    private data class Session(
        val deviceId: String,
        val keyId: String,
        val keyPair: KeyPair,
        val secret: ByteArray,
        val authorization: String
    ) {
        fun json(): JSONObject = JSONObject()
            .put("device", deviceId)
            .put("key", keyId)
            .put("private", Base64Compat.encode(keyPair.private.encoded))
            .put("public", Base64Compat.encode(keyPair.public.encoded))
            .put("secret", hex(secret))
            .put("authorization", authorization)

        companion object {
            fun restore(value: JSONObject): Session {
                val factory = KeyFactory.getInstance("EC")
                val pair = KeyPair(
                    factory.generatePublic(X509EncodedKeySpec(Base64Compat.decode(value.getString("public")))),
                    factory.generatePrivate(PKCS8EncodedKeySpec(Base64Compat.decode(value.getString("private"))))
                )
                val secret = hexBytes(value.getString("secret"))
                require(secret.size == 32 && value.getString("key") == hex(sha256(pair.public.encoded)))
                return Session(
                    value.getString("device"),
                    value.getString("key"),
                    pair,
                    secret,
                    value.getString("authorization").also { require(it.isNotBlank()) }
                )
            }
        }
    }

    internal data class Configuration(val domains: List<String>, val posterCdn: String?)

    companion object {
        private const val HOST_COOLDOWN_MS = 180_000L
        const val DEFAULT_HOST = "https://brightpebblenorthfield.shop"
        private val DEFAULT_HOSTS = listOf(
            "https://brightpebblenorthfield.shop",
            "https://copperwillowstationhub.shop",
            "https://emeraldvalleyharborline.shop",
            "https://getmostjson.shop",
            "https://quiet-relay.lumora-edge.workers.dev",
            "https://weathered-forest-d8db.manon-lol2000.workers.dev",
            "https://newresources.shop",
            "https://getallmyres.shop",
            "https://bestonecss.shop",
            "https://api.ossccaarr111.online"
        )
        private const val API_UA = "okhttp/4.12.0"
        private const val CERT = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
        private val CONFIGURATION_URLS = listOf(
            "https://raw.githubusercontent.com/MBoshkash/ostv-config/main/domains.json",
            "https://cdn.jsdelivr.net/gh/MBoshkash/ostv-config@main/domains.json"
        )
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val random = SecureRandom()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()

        private val ironKey: ByteArray by lazy {
            val input = "$CERT|com.drama.mp4".toByteArray()
            val first = "OscarTV".toByteArray()
            val second = "IronGuard".toByteArray()
            val reversed = ByteArray(input.size) {
                (input[it].toInt() xor first[it % first.size].toInt()).toByte()
            }.reversedArray()
            var key = ByteArray(reversed.size) {
                (reversed[it].toInt() xor second[it % second.size].toInt()).toByte()
            }
            repeat(3) { key = sha256(key) }
            key
        }

        internal fun decodeConfiguration(body: String): Configuration {
            val trimmed = body.trim()
            val text = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                trimmed
            } else {
                val bytes = Base64Compat.decode(trimmed)
                require(bytes.size >= 29)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(
                        hexBytes("9f2c4a7e1b6d3f8c0a5e9b2d7f4c1a6e8b3d0f5c9a2e7b4d1f6c8a3e0b5d9f2c"),
                        "AES"
                    ),
                    GCMParameterSpec(128, bytes.copyOfRange(0, 12))
                )
                String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
            }
            fun domain(value: String): String? {
                val normalized = if (value.startsWith("http")) value else "https://$value"
                return normalized.toHttpUrlOrNull()?.takeIf {
                    it.isHttps && it.username.isEmpty() && it.password.isEmpty()
                }?.toString()?.trimEnd('/')
            }
            val root = if (text.trimStart().startsWith("{")) JSONObject(text) else null
            val array = root?.optJSONArray("backup_domains")
                ?: if (root == null) JSONArray(text) else JSONArray()
            val domains = listOfNotNull(root?.text("default_domain")?.let(::domain)) +
                (0 until array.length()).mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() }?.let(::domain) }
            return Configuration(
                domains.distinct(),
                root?.text("poster_cdn")?.let(::domain)
            )
        }

        internal fun signedHeaders(
            request: Request,
            bytes: ByteArray,
            keyPair: KeyPair,
            deviceId: String,
            ts: String,
            nonce: String
        ): Map<String, String> {
            val canonical = listOf(
                request.method,
                request.url.encodedPath,
                hex(sha256(request.url.encodedQuery.orEmpty().toByteArray(Charsets.UTF_8))),
                ts,
                nonce,
                hex(sha256(bytes))
            ).joinToString("\n")
            val signature = Signature.getInstance("SHA256withECDSA").apply {
                initSign(keyPair.private)
                update(canonical.toByteArray(Charsets.UTF_8))
            }.sign()
            return mapOf(
                "X-Key-Id" to hex(sha256(keyPair.public.encoded)),
                "X-Sig-V3" to "ecdsa=${Base64Compat.encode(signature)}",
                "X-V3-Ts" to ts,
                "X-V3-Nonce" to nonce,
                "X-Encrypt-Response" to "1",
                "X-Device-Id" to deviceId,
                "X-App-Ver" to "18"
            )
        }

        private fun ironHeaders(path: String, ts: String): Map<String, String> {
            val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
            return mapOf(
                "X-Iron-Ts" to ts,
                "X-Iron-Nonce" to nonce,
                "X-Iron-Sig" to hex(hmac(ironKey, "$path|$ts|$nonce"))
            )
        }

        internal fun decryptResponse(
            body: String,
            secret: ByteArray,
            keyId: String,
            nonce: String,
            ts: String
        ): String {
            val root = JSONObject(body)
            val key = hmac(secret, "oscar-resp-v1|$keyId|$nonce|$ts")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, Base64Compat.decode(root.getString("iv")))
            )
            cipher.updateAAD(Base64Compat.decode(root.getString("aad")))
            val plain = cipher.doFinal(
                Base64Compat.decode(root.getString("ciphertext")) +
                    Base64Compat.decode(root.getString("tag"))
            )
            return String(plain, Charsets.UTF_8)
        }

        private fun pem(pair: KeyPair) = "-----BEGIN PUBLIC KEY-----\n" +
            Base64Compat.encode(pair.public.encoded).chunked(64).joinToString("\n") +
            "\n-----END PUBLIC KEY-----\n"

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(text.toByteArray(Charsets.UTF_8))
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        private fun hexBytes(value: String): ByteArray {
            require(value.length % 2 == 0 && value.all { it.digitToIntOrNull(16) != null })
            return value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }

        private fun base64Url(bytes: ByteArray) = Base64Compat.encode(bytes, urlSafeNoPad = true)
    }
}
