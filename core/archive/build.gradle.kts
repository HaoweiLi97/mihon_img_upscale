plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "mihon.core.archive"
}

dependencies {
    implementation(libs.jsoup)
    implementation(libs.archive)
    implementation(libs.commons.compress)
    implementation(libs.image.decoder)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.okio)
    implementation(libs.unifile)
}
