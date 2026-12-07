plugins {
    id("linebreak.android.feature")
}

android {
    namespace = "cc.linebreak.feature.system"
}

// The graph is acyclic: media, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    implementation(libs.glance.appwidget)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.firebase.messaging)
    implementation(libs.androidx.datastore.preferences)
    // Share encoder pixels, AppSearch documents, MimeTypeMap and the live inbox's Context in the ported JVM tests.
    testImplementation(libs.robolectric)
}
