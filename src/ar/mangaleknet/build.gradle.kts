import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "MangalekNet"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    theme = "madara"

    source {
        name = "MangalekNet (Compressed)"
        lang = "ar"
        baseUrl {
            mirrors("https://mangaleknet.com")
        }
    }
}
