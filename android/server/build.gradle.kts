plugins {
    id("linebreak.android.library")
}

android {
    namespace = "cc.linebreak.server"
    // Shared test support (WireFixture, the network block's guard plugin) for modules above.
    testFixtures { enable = true }
}

dependencies {
    api(project(":core"))
    api(libs.okhttp)
    testFixturesApi(testFixtures(project(":core")))
}
