plugins {
    id("linebreak.android.feature")
}

android {
    namespace = "cc.linebreak.feature.session"
    // Robolectric resolves the composer's drawables and fonts (ComposerIdentityTests hosts SessionView).
    testOptions.unitTests.isIncludeAndroidResources = true
}

// The graph is acyclic: media, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    api(project(":feature:transcript"))
    api(project(":feature:composer"))
    api(project(":feature:media"))
    api(project(":feature:system"))
    // PredictiveBackHandler / LocalOnBackPressedDispatcherOwner for SessionPageStack's back.
    implementation(libs.androidx.activity.compose)
    // android.icu (SessionContextText's compact window) in the ported SessionSheetTests line.
    testImplementation(libs.robolectric)
}
