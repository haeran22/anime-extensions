import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "AnimeLatinoHD prueba"
    versionCode = 502
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "es"
        baseUrl = "https://www.animelatinohd.com"
    }
}

android {
    defaultConfig {
        applicationId = "eu.kanade.tachiyomi.animeextension.es.animelatinohd.prueba"
    }
}

dependencies {
    implementation(project(":lib:filemoonextractor"))
    implementation(project(":lib:luluextractor"))
    implementation(project(":lib:voeextractor"))
}
