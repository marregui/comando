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
