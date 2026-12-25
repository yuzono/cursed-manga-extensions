import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Hentai20"
    versionCode = 10
    contentWarning = ContentWarning.NSFW
    theme = "mangathemesia"

    source {
        lang = "en"
        baseUrl = "https://hentai20.io"
    }
}
