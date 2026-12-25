package eu.kanade.tachiyomi.extension.all.nhentai

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.UpdateStrategy
import keiyoushi.utils.languageTag
import keiyoushi.utils.toMangaLanguage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class NHConfig(
    @SerialName("image_servers") val imageServers: List<String>,
    @SerialName("thumb_servers") val thumbServers: List<String>,
)

@Serializable
class PaginatedResponse<T>(
    val result: List<T> = listOf(),
    @SerialName("per_page") val perPage: Int = 0,
    @SerialName("num_pages") val numPages: Int? = null,
    val total: Int? = null,
)

@Serializable
class GalleryItem(
    private val id: Int,
    private val thumbnail: String,
    @SerialName("english_title") private val englishTitle: String? = null,
    @SerialName("japanese_title") private val japaneseTitle: String? = null,
) {
    fun toSMangaOrNull(thumbServer: String, fullTitle: Boolean): SManga? {
        val rawTitle = englishTitle ?: japaneseTitle ?: return null
        return SManga.create().apply {
            url = "/g/$id/"
            title = if (fullTitle) rawTitle else rawTitle.shortenTitle()
            thumbnailUrl = "$thumbServer/$thumbnail"
            status = SManga.Status.COMPLETED
            updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
        }
    }
}

@Serializable
class Hentai(
    private val id: Int,
    val pages: List<Image> = emptyList(),
    private val thumbnail: Image,
    val tags: List<Tag>,
    private val title: Title,
    @SerialName("upload_date") private val uploadDate: Long,
    @SerialName("num_favorites") private val numFavorites: Long,
    @SerialName("num_pages") private val numPages: Int,
) {
    // "translated" is a language tag too, but not a language
    private val mangaLanguage get() = tagNames("language").mapNotNull(::languageTag).toMangaLanguage()

    private fun tagNames(type: String) = tags.filter { it.type == type }.map { it.name }

    fun toSManga(thumbServer: String, fullTitle: Boolean, setLanguage: Boolean) = SManga.create().apply {
        val titles = this@Hentai.title
        url = "/g/$id/"
        title = if (fullTitle) {
            titles.english ?: titles.japanese ?: titles.pretty!!
        } else {
            titles.pretty ?: (titles.english ?: titles.japanese)!!.shortenTitle()
        }
        thumbnailUrl = "$thumbServer/${thumbnail.path}"
        status = SManga.Status.COMPLETED
        artist = tagNames("artist").joinToString()
        author = tagNames("group").joinToString().ifEmpty { artist }
        altTitles = listOfNotNull(titles.english, titles.japanese)
        stats = SManga.Stats(followers = numFavorites)
        if (setLanguage) language = mangaLanguage
        extraInfo = listOf(
            SManga.ExtraInfo("Parodies", tagNames("parody")),
            SManga.ExtraInfo("Characters", tagNames("character")),
            SManga.ExtraInfo("Pages", numPages.toString()),
            SManga.ExtraInfo("Languages", tagNames("language")),
            SManga.ExtraInfo("Categories", tagNames("category")),
        )
        genres = tagNames("tag").sorted()
        updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE
    }

    fun toSChapter(setLanguage: Boolean) = SChapter.create().apply {
        name = "Chapter"
        if (setLanguage) language = mangaLanguage
        scanlators = tagNames("group")
        dateUpload = uploadDate * 1000
        url = "/g/$id/"
    }
}

@Serializable
class Title(
    val english: String? = null,
    val japanese: String? = null,
    val pretty: String? = null,
)

@Serializable
class Image(
    val path: String,
)

@Serializable
class Tag(
    val name: String,
    val type: String,
)
