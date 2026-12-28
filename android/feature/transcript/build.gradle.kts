plugins {
    id("linebreak.android.feature")
}

android {
    namespace = "cc.linebreak.feature.transcript"
}

// The graph is acyclic: media, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    api(project(":feature:media"))
    implementation(libs.coil.compose)
    implementation(libs.jlatexmath.android)
    testImplementation(libs.androidx.activity.compose)
    // android.icu (time stamps), MimeTypeMap/Uri/ClipData (drag payloads) in JVM tests.
    testImplementation(libs.robolectric)
}
