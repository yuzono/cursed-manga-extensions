import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Hentai2Read"
    versionCode = 24
    contentWarning = ContentWarning.NSFW

    source {
        lang = "en"
        baseUrl = "https://hentai2read.com"
    }

    deeplink {
        host("hentai2read.com")
        path("/..*")
    }
}
