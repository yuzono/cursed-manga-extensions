package eu.kanade.tachiyomi.extension.all.nhentai

private val shortenTitleRegex = Regex("""(\[[^]]*]|[({][^)}]*[)}])""")

fun String.shortenTitle() = replace(shortenTitleRegex, "").trim()

fun getArtists(data: Hentai): String {
    val artists = data.tags.filter { it.type == "artist" }
    return artists.joinToString { it.name }
}

fun getGroups(data: Hentai): List<String> = data.tags.filter { it.type == "group" }.map { it.name }

fun getTagDescription(data: Hentai): String {
    val tags = data.tags.groupBy { it.type }
    return buildString {
        tags["language"]?.joinToString { it.name }?.let {
            append("Languages: ", it, "\n")
        }
        tags["category"]?.joinToString { it.name }?.let {
            append("Categories: ", it, "\n")
        }
        tags["parody"]?.joinToString { it.name }?.let {
            append("Parodies: ", it, "\n")
        }
        tags["character"]?.joinToString { it.name }?.let {
            append("Characters: ", it, "\n")
        }
        append("\n")
    }
}

fun getTags(data: Hentai): List<String> = data.tags.filter { it.type == "tag" }.map { it.name }.sorted()
