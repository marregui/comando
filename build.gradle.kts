// The classifier of this build's JavaFX jars, from the system it runs on: ui renders pages with them, and app's tests
// open pages in a child JVM of their own (StoredPageUiTest)
val javafxPlatform by extra(run {
    val os = providers.systemProperty("os.name").get().lowercase()
    val arm = providers.systemProperty("os.arch").get() in listOf("aarch64", "arm64")
    when {
        os.contains("mac") -> if (arm) "mac-aarch64" else "mac"
        os.contains("windows") -> "win"
        else -> if (arm) "linux-aarch64" else "linux"
    }
})

// CI splits a test task over several runners with <k>/<n>: the k-th of n groups of `names`, balanced by greedy
// assignment, longest first, on the times `seconds` holds for this system, so every runner of a system computes the same
// groups and each class is in exactly one. `seconds` has a line per class: its name, `key(name)`, its seconds on macOS and
// on Linux; `other` is what a class not in it counts, null for the median of those that are. Its lines `first shard` and
// `last shard` are what that runner does beside its tests.
val shardOf by extra { names: List<String>, spec: String, seconds: String, other: Double?, key: (String) -> String ->
    val (index, count) = spec.split("/").map(String::toInt)
    require(count >= 1 && index in 1..count) { "a shard is <k>/<n> with 1 <= k <= n, not $spec" }
    val column = if (providers.systemProperty("os.name").get().startsWith("Mac")) 1 else 2
    val measured = seconds.lines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { line ->
        val cells = line.split("\t")
        cells[0] to cells[column].toDouble()
    }
    val known = names.mapNotNull { measured[key(it)] }.sorted()
    val absent = other ?: if (known.isEmpty()) 1.0 else known[known.size / 2]
    val loads = DoubleArray(count)
    loads[0] += measured["first shard"] ?: 0.0
    loads[count - 1] += measured["last shard"] ?: 0.0
    val shards = List(count) { mutableListOf<String>() }
    for (name in names.sortedWith(compareBy<String>({ -(measured[key(it)] ?: absent) }, { it }))) {
        val lightest = loads.indices.minBy { loads[it] }
        loads[lightest] += measured[key(name)] ?: absent
        shards[lightest] += name
    }
    shards[index - 1].toList()
}

// The unit tests' classes, <module>/<path of the class>, of every module: TestDocsTest runs in :ui:testDocs instead.
// CI's shard of them (-PtestShard=<k>/<n>) is null without the property, and they are not looked for: the configuration
// cache would take the folders searched as an input of every build.
val testShard = providers.gradleProperty("testShard").orNull
val unitTests = if (testShard == null) listOf() else fileTree(rootDir) { include("*/src/test/java/**/*Test.java") }.files
    .map { it.relativeTo(rootDir).invariantSeparatorsPath.replace("/src/test/java/", "/").removeSuffix(".java") }
    .filter { !it.endsWith("/TestDocsTest") }.sorted()
val unitShard = testShard?.let { spec ->
    // a class the file leaves out took under a second, 0.13 s on average
    shardOf(unitTests, spec, providers.fileContents(layout.projectDirectory.file("ci/unit-test-seconds.tsv")).asText.get(),
        0.13) { it.substringBefore('/') + '/' + it.substringAfterLast('/') }
}

// What the shard runs, a class per line, for ci/TestReport.java, which fails when one of them left no result.
val unitShardList = tasks.register("unitShardList") {
    val lines = unitShard.orEmpty().joinToString("\n")
    val out = layout.buildDirectory.file("unit-shard.txt")
    inputs.property("lines", lines)
    outputs.file(out)
    doLast { out.get().asFile.writeText(lines) }
}

// Conventions shared by every module: JDK 25 toolchain, strict compilation, JUnit Platform,
// and tests that never touch the user's data root.
subprojects {
    apply(plugin = "java-library")
    apply(plugin = "checkstyle")
    apply(plugin = "jacoco")

    group = "dev.marregui.comando"
    // A release builds with -PreleaseVersion=<the tag without its v>: the packages and their jars are named after it, and
    // app's manifest carries it as the version comando shows.
    version = providers.gradleProperty("releaseVersion").getOrElse("1.0.0-SNAPSHOT")

    repositories {
        mavenCentral()
        // cdb's jar is an asset of its GitHub release; nothing else comes from there
        exclusiveContent {
            forRepository {
                ivy {
                    url = uri("https://github.com/marregui/cdb/releases/download")
                    patternLayout { artifact("v[revision]/[module]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter {
                includeModule("dev.marregui", "cdb")
            }
        }
        // JediTerm, the terminal emulator, is published only to JetBrains' repository; nothing else comes from it
        exclusiveContent {
            forRepository {
                maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
            }
            filter {
                includeGroup("org.jetbrains.jediterm")
            }
        }
    }

    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")

    extensions.configure<JavaPluginExtension> {
        toolchain.languageVersion = JavaLanguageVersion.of(25)
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release = 25
        // every lint as an error (G-10.10), this-escape included (G-9.5); serial excluded, as Swing components are
        // Serializable and comando never serializes one
        options.compilerArgs.addAll(listOf("-Xlint:all,-serial", "-Werror"))
    }

    // the checks of the Java Coding Standard javac cannot make (G-10.2 final, G-10.8 braces, G-10.11 imports), on
    // main and test code; any report fails the build
    extensions.configure<CheckstyleExtension> {
        toolVersion = libs.findVersion("checkstyle").get().requiredVersion
        configFile = rootProject.file("config/checkstyle/checkstyle.xml")
        configProperties = mapOf("projectPackagePattern" to "^dev\\.marregui\\.comando\\.")
        maxWarnings = 0
        isIgnoreFailures = false
    }

    // Checkstyle's worker defaults to 512 MB; its ANTLR parser cache grows with every file parsed and peaked near
    // 500 MB live, which failed CI run 43475075868 with an OutOfMemoryError wrapped as "Error was thrown while
    // processing"
    tasks.withType<Checkstyle>().configureEach {
        maxHeapSize = "1g"
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        systemProperty("java.awt.headless", "true")
        // cdb maps its files through the FFM API
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("comando.home", layout.buildDirectory.dir("test-home").get().asFile.absolutePath)
        // opt-in: the keychain test writes and deletes one item in the login keychain
        systemProperty("comando.keychainTest", providers.gradleProperty("keychainTest").getOrElse("false"))
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    // the coverage of a module's unit tests, on demand: `./gradlew test jacocoTestReport`, HTML and XML in
    // build/reports/jacoco/test; not run by `build`
    extensions.configure<JacocoPluginExtension> {
        toolVersion = libs.findVersion("jacoco").get().requiredVersion
    }
    tasks.named<JacocoReport>("jacocoTestReport") {
        reports {
            xml.required = true
            html.required = true
        }
    }

    // a module's unit tests in up to three JVMs, while the other modules run theirs (gradle.properties);
    // :app:uiTest keeps one JVM at a time, as its windows share one desktop
    tasks.named<Test>("test") {
        maxParallelForks = 3
        if (unitShard != null) {
            // the other shards' classes are left out by class file, so a test class of any other name runs everywhere
            // rather than nowhere; a small module may have none left
            val module = project.name + "/"
            exclude((unitTests - unitShard.toSet()).filter { it.startsWith(module) }.map { it.removePrefix(module) + ".class" })
            failOnNoDiscoveredTests = false
            dependsOn(unitShardList)
        }
    }

    dependencies {
        "compileOnly"(libs.findLibrary("annotations").get())
        "testCompileOnly"(libs.findLibrary("annotations").get())
        "testImplementation"(platform(libs.findLibrary("junit-bom").get()))
        "testImplementation"(libs.findLibrary("junit-jupiter").get())
        "testImplementation"(libs.findLibrary("assertj").get())
        "testRuntimeOnly"(libs.findLibrary("junit-launcher").get())
    }
}
