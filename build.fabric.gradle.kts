plugins {
    // Applies the correct loom variant based on the Minecraft version.
    id("dev.kikugie.loom-back-compat")
}

version = "${property("mod.version")}+${sc.current.version}"
base.archivesName = "${property("mod.id") as String}-fabric"

val requiredJava: JavaVersion = when {
    sc.current.parsed >= "26.1" -> JavaVersion.VERSION_25
    sc.current.parsed >= "1.20.5" -> JavaVersion.VERSION_21
    sc.current.parsed >= "1.18" -> JavaVersion.VERSION_17
    sc.current.parsed >= "1.17" -> JavaVersion.VERSION_16
    else -> JavaVersion.VERSION_1_8
}

val compatibleVersions: List<String> = sc.properties.rawOrNull("mod", "mc_releases")
    ?.asList().orEmpty().map { it.toString() }

repositories {
    fun strictMaven(url: String, alias: String, vararg groups: String) = exclusiveContent {
        forRepository { maven(url) { name = alias } }
        filter { groups.forEach(::includeGroup) }
    }
    strictMaven("https://www.cursemaven.com", "CurseForge", "curse.maven")
    strictMaven("https://api.modrinth.com/maven", "Modrinth", "maven.modrinth")
    maven("https://raw.githubusercontent.com/Fuzss/modresources/main/maven/") { name = "Fuzs Mod Resources" }
    maven("https://maven.daqem.com/releases") { name = "DAQEM" }
    maven("https://maven.architectury.dev/") { name = "Architectury" }
}


dependencies {
    minecraft("com.mojang:minecraft:${sc.current.version}")
    loomx.applyMojangMappings()

    modImplementation("net.fabricmc:fabric-loader:${property("deps.fabric_loader")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${sc.properties.get<String>("deps.fabric_api")}")

    // Configuration library shared with the Forge/NeoForge nodes. Exclude its transitive older
    // aggregate fabric-api so compile and runtime resolve to the declared deps.fabric_api version.
    modImplementation("fuzs.forgeconfigapiport:forgeconfigapiport-fabric:${sc.properties.get<String>("deps.fcap")}") {
        exclude(group = "net.fabricmc.fabric-api")
    }

    // Pure Java storage engine dependency: on the classpath in dev, jar-in-jar in production.
    implementation("com.github.luben:zstd-jni:${property("deps.zstd")}")
    include("com.github.luben:zstd-jni:${property("deps.zstd")}")

    // Optional client UI. Loom remaps both jars from intermediary for compile and dev runtime;
    // production users install them separately, so nothing is embedded. UILib has no 1.21.4 build,
    // so that node compiles without it; its legacy screen is condition-wrapped in the sources.
    val uilibVersion = sc.properties.getOrNull<String>("deps.uilib")
    val architecturyVersion = sc.properties.getOrNull<String>("deps.architectury")
    if (uilibVersion != null) {
        modCompileOnly("maven.modrinth:ui-lib:$uilibVersion")
        modRuntimeOnly("maven.modrinth:ui-lib:$uilibVersion")
    }
    if (architecturyVersion != null) {
        modCompileOnly("dev.architectury:architectury-fabric:$architecturyVersion")
        modRuntimeOnly("dev.architectury:architectury-fabric:$architecturyVersion")
    }
}

// run/mods is shared by every node, so drop jars left behind by another loader/version.
val cleanUiMods = tasks.register("cleanUiMods") {
    doFirst {
        rootProject.layout.projectDirectory.dir("run/mods").asFile
            .listFiles { file ->
                file.name.startsWith("uilib-") || file.name.startsWith("ui-lib-")
                    || file.name.startsWith("architectury-")
            }
            ?.forEach { it.delete() }
    }
}

tasks.matching { it.name.startsWith("run") || it.name.startsWith("prepare") }.configureEach {
    dependsOn(cleanUiMods)
}

loom {
    fabricModJsonPath = rootProject.file("src/main/resources/fabric.mod.json")

    decompilerOptions.named("vineflower") {
        options.put("mark-corresponding-synthetics", "1")
    }

    runConfigs.all {
        preferGradleTask = true
        generateRunConfig = true
        runDirectory = rootProject.file("run")
        jvmArguments.add("-Dmixin.debug.export=true")
        // Loom picks a random dev name (Player123), which cannot be pre-opped. Forge and NeoForge
        // both default to "Dev"; use the same name so every node's dev client is an operator.
        // Only the client takes --username; the dedicated server rejects it.
        if (name == "client") {
            programArgs("--username", "Dev")
        }
    }
}

// Loader-independent adapters shared by both nodes of the same Minecraft version.
sourceSets.main { java.srcDir(rootProject.file("src/${sc.current.version}/java")) }

java {
    withSourcesJar()
    targetCompatibility = requiredJava
    sourceCompatibility = requiredJava

    toolchain {
        languageVersion = JavaLanguageVersion.of(requiredJava.majorVersion)
    }
}

tasks {
    processResources {
        fun MutableMap<String, String>.register(key: String, value: String) {
            inputs.property(key, value)
            set(key, value)
        }

        filteringCharset = "UTF-8"
        val props = buildMap {
            register("id", sc.properties["mod.id"])
            register("name", sc.properties["mod.name"])
            register("version", sc.properties["mod.version"])
            register("minecraft", sc.properties["mod.mc_compat"])
            register("loader", Regex("\\d+\\.\\d+").find(sc.properties.get<String>("deps.fabric_loader"))!!.value)
            register("license", sc.properties["mod.license"])
            register("authors", sc.properties["mod.authors"])
            register("description", sc.properties["mod.description"])
            register("fcap", sc.properties["deps.fcap"])
            register("mixin_config", sc.properties["mixin_config"])
            register("uilib_range", sc.properties["mod.uilib_range"])
        }

        filesMatching("fabric.mod.json") { expand(props) }

        val mixinJava = "JAVA_${requiredJava.majorVersion}"
        filesMatching("*.mixins.json") {
            if (name != props["mixin_config"]) exclude()
            else expand("java" to mixinJava, "refmap" to "")
        }
        exclude("META-INF/neoforge.mods.toml", "META-INF/mods.toml")
    }

    withType<Jar> {
        val name = project.property("mod.id")
        inputs.property("mod_id", name)
        from("../../LICENSE") { rename { "$it-$name" } }
    }

    register<Copy>("buildAndCollect") {
        group = "build"
        description = "Builds mod jars and copies results to build/libs/{mod version}/"
        inputs.property("version", project.property("mod.version"))
        from(loomx.modJar.flatMap { it.archiveFile }, loomx.modSourcesJar.flatMap { it.archiveFile })
        into(rootProject.layout.buildDirectory.file("libs/${project.property("mod.version")}"))
    }
}

// The engine and hook suites run outside Gradle (build.sh / tests/test-hooks.sh). Stonecutter shares the
// root test tree with every node, which has no JUnit tests, so the default Test task would fail.
tasks.matching { it.name == "test" }.configureEach { enabled = false }
