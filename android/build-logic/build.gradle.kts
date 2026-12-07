plugins {
    `kotlin-dsl`
}

dependencies {
    // On the build classpath (not compileOnly) so every module gets these exact versions.
    implementation(libs.google.services.plugin)
    implementation(libs.android.gradle.plugin)
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.compose.compiler.gradle.plugin)
    implementation(libs.kotlin.serialization.gradle.plugin)
}

gradlePlugin {
    plugins {
        register("library") {
            id = "linebreak.android.library"
            implementationClass = "LiNEBREAKLibraryPlugin"
        }
        register("feature") {
            id = "linebreak.android.feature"
            implementationClass = "LiNEBREAKFeaturePlugin"
        }
        register("application") {
            id = "linebreak.android.application"
            implementationClass = "LiNEBREAKApplicationPlugin"
        }
    }
}
