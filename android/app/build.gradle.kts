import com.google.gms.googleservices.GoogleServicesPlugin.GoogleServicesPluginConfig
import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy
import com.google.gms.googleservices.GoogleServicesTask
import java.io.RandomAccessFile
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

plugins {
    id("linebreak.android.application")
}

apply(plugin = "com.google.gms.google-services")
configure<GoogleServicesPluginConfig> {
    missingGoogleServicesStrategy = MissingGoogleServicesStrategy.IGNORE
}

// The plugin skips generation for a missing file but leaves the previous variant resources on disk.
tasks.withType<GoogleServicesTask>().configureEach {
    doFirst {
        val task = this as GoogleServicesTask
        if (task.googleServicesJsonFiles.get().none { file -> file.isFile }) {
            check(task.outputDirectory.get().asFile.deleteRecursively()) { "Could not clear previous Firebase resources" }
        }
    }
}

abstract class AndroidBuildCode : ValueSource<Int, AndroidBuildCode.Parameters> {
    interface Parameters : ValueSourceParameters {
        val counter: RegularFileProperty
    }

    override fun obtain(): Int {
        val epochCode = System.currentTimeMillis() / 1000L - 1_700_000_000L
        val counter = parameters.counter.get().asFile
        counter.parentFile.mkdirs()
        return RandomAccessFile(counter, "rw").use { file ->
            file.channel.lock().use {
                val previous = if (file.length() == 0L) 0 else file.readInt()
                // Keep successive builds increasing within the same second or after a clock correction.
                val next = maxOf(epochCode, previous.toLong() + 1)
                require(next in 1..Int.MAX_VALUE.toLong()) { "Android version code exceeds the positive 32-bit range" }
                file.seek(0)
                file.writeInt(next.toInt())
                next.toInt()
            }
        }
    }
}

val buildCode = providers.environmentVariable("LINEBREAK_VERSION_CODE").map { value ->
    value.toIntOrNull()?.takeIf { it > 0 }
        ?: throw GradleException("LINEBREAK_VERSION_CODE must be a positive 32-bit integer")
}.orElse(providers.of(AndroidBuildCode::class) {
    parameters.counter.set(rootProject.layout.projectDirectory.file(".gradle/linebreak-version-code"))
})
val buildVersion = providers.environmentVariable("LINEBREAK_VERSION_NAME")
    .orElse(providers.fileContents(rootProject.layout.projectDirectory.file("../VERSION")).asText)
    .map(String::trim)

val releaseSigning = listOf(
    "LINEBREAK_KEYSTORE_PATH",
    "LINEBREAK_KEYSTORE_PASSWORD",
    "LINEBREAK_KEY_ALIAS",
    "LINEBREAK_KEY_PASSWORD",
).associateWith { providers.environmentVariable(it).orNull?.takeIf(String::isNotBlank) }
val missingSigning = releaseSigning.filterValues { it == null }.keys

abstract class CheckReleaseSigning : DefaultTask() {
    @get:Input
    abstract val missingVariables: ListProperty<String>

    @TaskAction
    fun check() {
        val missing = missingVariables.get()
        if (missing.isNotEmpty()) {
            throw GradleException("Release signing requires these environment variables: ${missing.joinToString()}")
        }
    }
}
val checkReleaseSigning = tasks.register<CheckReleaseSigning>("checkReleaseSigning") {
    missingVariables.set(missingSigning.toList())
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSigning) }

// Languages bundled with the app.
val appLanguages = listOf(
    "en", "am", "az", "bg", "bn", "bs", "ca", "cs", "da", "de", "dz", "el", "es", "et", "fi", "fo",
    "fr", "hi", "hr", "hu", "hy", "in", "is", "it", "ja", "ka", "km", "ko", "lo", "lt", "lv", "mk",
    "mn", "ms", "my", "nb", "ne", "nl", "pl", "pt-rBR", "ro", "ru", "si", "sk", "sl", "sq", "sr",
    "sv", "tg", "th", "tk", "tr", "uk", "uz", "vi", "zh-rCN", "zh-rTW",
)

android {
    namespace = "cc.linebreak.app"
    defaultConfig {
        applicationId = "cc.linebreak.app"
        versionCode = buildCode.get()
        versionName = buildVersion.get().also { require(it.isNotEmpty()) { "LiNEBREAK version must not be blank" } }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    if (missingSigning.isEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(releaseSigning.getValue("LINEBREAK_KEYSTORE_PATH")!!)
            storePassword = releaseSigning.getValue("LINEBREAK_KEYSTORE_PASSWORD")
            keyAlias = releaseSigning.getValue("LINEBREAK_KEY_ALIAS")
            keyPassword = releaseSigning.getValue("LINEBREAK_KEY_PASSWORD")
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            // R8 is what makes Compose fast in release: it strips the debug-only paths, inlines
            // and devirtualises the runtime. Libraries ship their own keep rules;
            // proguard-rules.pro holds workarounds.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".benchmark"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isProfileable = true
        }
    }
    buildFeatures {
        buildConfig = true
    }
    androidResources {
        // Library (Material, AndroidX) translations are kept only for the app's own languages, so
        // their labels, e.g. a sheet's "Drag handle", never read in a language the app isn't in.
        localeFilters += appLanguages
        // Android's per-app language setting lists the languages that have a values-xx folder.
        generateLocaleConfig = true
    }
}

@CacheableTask
abstract class GenerateShortcutResources : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val template: RegularFileProperty

    @get:Input
    abstract val applicationId: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val shortcuts = outputDirectory.file("xml/shortcuts.xml").get().asFile
        shortcuts.parentFile.mkdirs()
        shortcuts.writeText(template.get().asFile.readText().replace("\${applicationId}", applicationId.get()))
    }
}

androidComponents {
    // Android parses a shortcut's targetPackage as a literal string.
    onVariants { variant ->
        val generateShortcuts = tasks.register<GenerateShortcutResources>("generate${variant.name.replaceFirstChar(Char::uppercaseChar)}ShortcutResources") {
            template.set(layout.projectDirectory.file("src/main/shortcuts.xml"))
            applicationId.set(variant.applicationId)
            outputDirectory.set(layout.buildDirectory.dir("generated/shortcuts/${variant.name}"))
        }
        variant.sources.res?.addGeneratedSourceDirectory(generateShortcuts, GenerateShortcutResources::outputDirectory)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":server"))
    implementation(project(":feature:session"))
    implementation(project(":feature:transcript"))
    implementation(project(":feature:composer"))
    implementation(project(":feature:drawer"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:media"))
    implementation(project(":feature:system"))
    implementation(project(":devtools"))
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.work.runtime)
    debugImplementation(libs.compose.ui.tooling)
    // TestIsolationGuard, WireFixture and the network block.
    testImplementation(testFixtures(project(":server")))
    // AppWideWorkTests: real window stores, whose sends need Android's main looper.
    testImplementation(libs.robolectric)
    constraints {
        implementation(libs.androidx.fragment) {
            because("Firebase Messaging's Play services pull in fragment 1.1.0, which Google Play flags as outdated")
        }
        implementation(libs.androidx.navigationevent) {
            because("1.1.x throws when a popup closes during a predictive back gesture")
        }
    }
}
