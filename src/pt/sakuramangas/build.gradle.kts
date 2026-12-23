import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Sakura Mangás"
    versionCode = 16
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        baseUrl = "https://sakuramangas.org"
        lang = "pt-BR"
    }

    deeplink {
        path("/obras/.*")
    }
}

android {
    sourceSets {
        named("test") {
            kotlin.directories.add("tests/kotlin")
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// KSP requires @Source and must not run on test code.
tasks.configureEach {
    if (name.startsWith("ksp") && name.contains("UnitTest")) enabled = false
}

dependencies {
    implementation(project(":lib:webviewpatch"))
    testImplementation(libs.bundles.common)
    testImplementation(libs.tachiyomi.lib.v16)
    testImplementation(libs.junit)
}
