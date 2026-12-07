plugins {
    id("linebreak.android.feature")
}

android {
    namespace = "cc.linebreak.devtools"
}

dependencies {
    // BackHandler for the Developer screen's sub-pages.
    implementation(libs.androidx.activity.compose)
}
