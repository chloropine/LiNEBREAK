plugins {
    id("linebreak.android.feature")
}

android {
    namespace = "cc.linebreak.feature.drawer"
}

// The graph is acyclic: media, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    api(project(":feature:session"))
    api(project(":feature:settings"))
    api(project(":feature:system"))
    // Report a Problem.
    implementation(project(":devtools"))
}

dependencies {
    implementation(libs.androidx.activity.compose)
    // Real Bitmap/Canvas/ImageDecoder pixels for the ported ProjectIcon rendering tests.
    testImplementation(libs.robolectric)
}
