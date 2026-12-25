package eu.kanade.tachiyomi.extension.all.hitomi

import keiyoushi.source.model.SManga
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.languageTag
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl

@Serializable
class Gallery(
    val galleryurl: String,
    val title: String,
    val japaneseTitle: String?,
    val date: String,
    val type: String?,
    val language: String?,
    val tags: List<Tag>?,
    val artists: List<Artist>?,
    val groups: List<Group>?,
    val characters: List<Character>?,
    val parodys: List<Parody>?,
    val files: List<ImageFile>,
    val related: List<Int> = emptyList(),
)

@Serializable
class ImageFile(
    val hash: String,
    private val name: String,
) {
    val isGif get() = name.endsWith(".gif") || name.endsWith(".webp")
}

@Serializable
class Tag(
    private val female: JsonPrimitive?,
    private val male: JsonPrimitive?,
    private val tag: String,
) {
    val formatted get() = if (female?.content == "1") {
        tag.toCamelCase() + " ♀"
    } else if (male?.content == "1") {
        tag.toCamelCase() + " ♂"
    } else {
        tag.toCamelCase()
    }
}

@Serializable
class Artist(
    private val artist: String,
) {
    val formatted get() = artist.toCamelCase()
}

@Serializable
class Group(
    private val group: String,
) {
    val formatted get() = group.toCamelCase()
}

@Serializable
class Character(
    private val character: String,
) {
    val formatted get() = character.toCamelCase()
}

@Serializable
class Parody(
    private val parody: String,
) {
    val formatted get() = parody.toCamelCase()
}

internal fun Gallery.toSManga(setLanguage: Boolean) = SManga.create().apply {
    title = this@toSManga.title
    url = galleryurl
    author = groups?.joinToString { it.formatted } ?: artists?.joinToString { it.formatted }
    artist = artists?.joinToString { it.formatted }
    genres = tags?.map { it.formatted }.orEmpty()
    thumbnailUrl = files.firstOrNull()?.let {
        HttpUrl.Builder().apply {
            scheme("https")
            host(IMAGE_LOOPBACK_HOST)
            addQueryParameter(IMAGE_THUMBNAIL, "true")
            addQueryParameter(IMAGE_GIF, it.isGif.toString())
            fragment(it.hash)
        }.toString()
    }
    altTitles = listOfNotNull(japaneseTitle)
    if (setLanguage) language = this@toSManga.language?.let(::languageTag)
    extraInfo = listOf(
        SManga.ExtraInfo("Series", parodys.orEmpty().map { it.formatted }),
        SManga.ExtraInfo("Characters", characters.orEmpty().map { it.formatted }),
        SManga.ExtraInfo("Type", type),
        SManga.ExtraInfo("Pages", files.size.toString()),
        SManga.ExtraInfo("Language", this@toSManga.language),
    )
    status = SManga.Status.COMPLETED
    updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
}

private fun String.toCamelCase(): String = buildString(length) {
    var capitalize = true
    for (char in this@toCamelCase) {
        append(
            if (capitalize) {
                char.uppercase()
            } else {
                char.lowercase()
            },
        )
        capitalize = char.isWhitespace()
    }
}
