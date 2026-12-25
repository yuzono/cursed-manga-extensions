package eu.kanade.tachiyomi.extension.all.nhentai

private val shortenTitleRegex = Regex("""(\[[^]]*]|[({][^)}]*[)}])""")

fun String.shortenTitle() = replace(shortenTitleRegex, "").trim()
