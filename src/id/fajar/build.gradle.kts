import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Fajar"
    versionCode = 3
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"

    deeplink {
        host("mwland.my")
        host("*.mwland.my")
        host("komikdewasa.mom")
        host("komikdewasa.art")
        host("mangasusuku.com")
        host("doujin.desu.xxx")
        path("/komik/..*")
        path("/manga/..*")
    }

    source {
        lang = "id"
        baseUrl = "https://beta.mwland.my"
    }
}

// Unit test logika gabungan murni (di luar sourceSet main "src").
android {
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    sourceSets {
        named("test") {
            java.directories.clear()
            java.directories.add("test")
            kotlin.directories.clear()
            kotlin.directories.add("test")
        }
    }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.stdlib)
}

// KSP compiler sumber tidak perlu jalan di unit test (tidak ada @Source di sana).
tasks.matching { it.name == "kspDebugUnitTestKotlin" }.configureEach {
    enabled = false
}
