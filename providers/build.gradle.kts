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
    inputs.properties(bases)
    outputs.dir(generated)
    doLast {
        val output = generated.get().file("Endpoints.kt").asFile
        output.parentFile.mkdirs()
        output.writeText("package adapters\n" + bases.entries.joinToString("\n") { (name, base) ->
            val value = base.get().trimEnd('/')
            require(value.isEmpty() || value == "http://127.0.0.1:18731/$name" ||
                value.matches(Regex("https://[a-zA-Z0-9./:_-]+")))
            "internal const val ${name}Base = \"$value\""
        })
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
