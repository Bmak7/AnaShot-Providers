plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    compileOnly(project(":provider-api"))
    compileOnly("org.json:json:20240303")
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(project(":provider-api"))
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("junit:junit:4.13.2")
}

val generated = layout.buildDirectory.dir("generated/config")
val config = tasks.register("adapterConfig") {
    val bases = listOf("yacine", "oscar", "genral").associateWith {
        providers.gradleProperty(it + "Base").orElse("")
    }
    val yacineRouterUrl = providers.gradleProperty("yacineRouterUrl")
        .orElse(providers.environmentVariable("YACINE_ROUTER_URL"))
        .orElse("")
    val yacineRouterSecret = providers.gradleProperty("yacineRouterSecret")
        .orElse(providers.environmentVariable("YACINE_ROUTER_SECRET"))
        .orElse("")
    inputs.properties(bases)
    inputs.property("yacineRouterUrl", yacineRouterUrl)
    inputs.property("yacineRouterSecret", yacineRouterSecret)
    outputs.dir(generated)
    doLast {
        fun xorMaskHex(plain: String, salt: String): String {
            if (plain.isBlank()) return ""
            val bytes = plain.toByteArray(Charsets.UTF_8)
            val key = salt.toByteArray(Charsets.UTF_8)
            val sb = StringBuilder(bytes.size * 2)
            for (i in bytes.indices) {
                val b = (bytes[i].toInt() xor key[i % key.size].toInt()) and 0xFF
                sb.append(String.format("%02x", b))
            }
            return sb.toString()
        }
        val routerUrl = yacineRouterUrl.get().trim()
        require(routerUrl.isEmpty() || routerUrl.matches(Regex("https://[a-zA-Z0-9./:_-]+"))) {
            "Invalid yacineRouterUrl"
        }
        val routerSecret = yacineRouterSecret.get().trim()
        val output = generated.get().file("Endpoints.kt").asFile
        output.parentFile.mkdirs()
        val lines = mutableListOf("package adapters")
        bases.entries.forEach { (name, base) ->
            val value = base.get().trimEnd('/')
            require(value.isEmpty() || value == "http://127.0.0.1:18731/$name" ||
                value.matches(Regex("https://[a-zA-Z0-9./:_-]+")))
            lines += "internal const val ${name}Base = \"$value\""
        }
        lines += "internal const val yacineRouterUrlMask = \"${xorMaskHex(routerUrl, "anashot-rt-url-v1")}\""
        lines += "internal const val yacineRouterSecretMask = \"${xorMaskHex(routerSecret, "anashot-rt-sec-v1")}\""
        output.writeText(lines.joinToString("\n"))
    }
}
kotlin.sourceSets["main"].kotlin.srcDir(generated)
tasks.named("compileKotlin") { dependsOn(config) }

tasks.register<JavaExec>("genralSmoke") {
    description = "Probe GENRAL TV live catalogs and resolve a supported stream without logging playback URLs."
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("adapters.GenralSmoke")
}

tasks.register<JavaExec>("yacineSmoke") {
    description = "Probe YacineTV live catalogs and resolve a supported stream without logging playback URLs."
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("adapters.YacineSmoke")
}

tasks.register<JavaExec>("koraPlusSmoke") {
    description = "Check the public KoraPlus schedule and count available web broadcasts."
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("adapters.KoraPlusSmoke")
}

tasks.register<JavaExec>("dramaLiveSmoke") {
    description = "Probe DramaLive FG catalogs and direct/redirected HLS manifests without logging playback URLs."
    group = "verification"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("adapters.DramaLiveSmoke")
}
