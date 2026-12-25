package eu.kanade.tachiyomi.extension.en.hentai2read

import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val MEMO_PAGE_COUNT = "pageCount"

private val dateFormat = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)

@Serializable
class ListingDto(private val props: Props) {
    @Serializable
    class Props(
        val books: Books? = null,
        // Rankings list theirs as `podium` (top three, page 1 only) and `grid` instead, and page with `pages`.
        val podium: List<Book> = emptyList(),
        val grid: List<Book> = emptyList(),
        val pages: Pages? = null,
    )

    @Serializable
    class Books(val data: List<Book> = emptyList(), val page: Int = 1, val lastPage: Int = 1)

    @Serializable
    class Pages(val page: Int = 1, val lastPage: Int = 1)

    @Serializable
    class Book(
        val id: Int,
        private val title: String,
        private val url: String,
        private val cover: String? = null,
        private val artist: TagDto? = null,
        private val chapters: Int? = null,
        val pageCount: Int? = null,
    ) {
        fun toSManga() = SManga.create().apply {
            url = this@Book.url
            title = this@Book.title
            thumbnailUrl = cover
            this@Book.artist?.name?.takeIf { it != "Unknown" }?.let {
                artist = it
                author = it
            }
            // A multi-chapter book's own page has no total, so it's carried over from the listing.
            if ((chapters ?: 0) > 1 && pageCount != null) memo = buildJsonObject { put(MEMO_PAGE_COUNT, pageCount) }
        }
    }

    val books get() = props.books?.data.orEmpty() + props.podium + props.grid
    val hasNextPage get() = props.books?.run { page < lastPage } ?: props.pages?.run { page < lastPage } ?: false
}

@Serializable
class JsonLdDto(
    @SerialName("@type") private val type: String? = null,
    private val numberOfPages: Int? = null,
) {
    val bookPages get() = numberOfPages.takeIf { type == "Book" }
}

@Serializable
class TagPageDto(private val props: Props) {

    @Serializable
    class Props(val tags: Tags)

    @Serializable
    class Tags(
        val data: List<TagDto>,
        val lastPage: Int,
    )

    val tags get() = props.tags.data
    val lastPage get() = props.tags.lastPage
}

@Serializable
class TagDto(
    private val id: Int,
    val name: String,
    val type: String,
    private val url: String,
) {
    internal fun toFilter() = TagFilter(id, name, url)
    internal fun toArtistFilter() = ArtistFilter(id, name, url)
}

@Serializable
class BookPageDto(private val props: Props) {
    @Serializable
    class Props(
        val book: Book,
        val stats: Stats?,
        val chapters: List<Chapter> = emptyList(),
        val related: List<Related> = emptyList(),
        val jsonLd: List<JsonElement> = emptyList(),
    )

    @Serializable
    class Book(
        val id: Int,
        val title: String,
        val url: String,
        val cover: String? = null,
        val alt: String? = null,
        val type: Label? = null,
        val status: Label? = null,
        // Null when the site shows "Unknown".
        val year: Int? = null,
        val tags: List<TagDto> = emptyList(),
        val groups: List<Group> = emptyList(),
    )

    @Serializable
    class Stats(val views: Long?, val rating: Double?, val ratings: Int?)

    @Serializable
    class Label(val label: String)

    // Artist, parody, character and language tags.
    @Serializable
    class Group(val type: String, val tags: List<TagDto> = emptyList())

    @Serializable
    class Chapter(
        private val number: String? = null,
        private val title: String? = null,
        private val url: String,
        private val date: String? = null,
        private val isMembers: Boolean = false,
    ) {
        fun toSChapter(): SChapter {
            val chapterNumber = number?.takeIf { it.isNotEmpty() }
            val label = listOfNotNull(chapterNumber?.let { "Ch. $it" }, title?.ifEmpty { null }).joinToString(" - ").ifEmpty { "Chapter" }
            return SChapter.create().apply {
                url = this@Chapter.url
                name = label
                if (isMembers) contentAccess = SChapter.ContentAccess.Locked
                number = chapterNumber?.toDoubleOrNull() ?: Double.NaN
                dateUpload = dateFormat.tryParseDate(date, ZoneOffset.UTC)
            }
        }
    }

    @Serializable
    class Related(
        private val title: String,
        private val url: String,
        private val cover: String? = null,
    ) {
        fun toSManga() = SManga.create().apply {
            title = this@Related.title
            url = this@Related.url
            thumbnailUrl = cover
        }
    }

    val id get() = props.book.id
    val title get() = props.book.title
    val chapters get() = props.chapters
    val related get() = props.related

    // Only single-chapter books have numberOfPages in their JSON-LD. Entries are decoded one by one, so an
    // unexpected one only loses the count instead of failing the whole page.
    val singleChapterPages get() = props.jsonLd.takeIf { props.chapters.size == 1 }
        ?.firstNotNullOfOrNull { runCatching { it.parseAs<JsonLdDto>() }.getOrNull()?.bookPages }

    fun toSManga(pages: Int?) = SManga.create().apply {
        val book = props.book
        fun group(type: String) = book.groups.filter { it.type == type }.flatMap { it.tags }.map { it.name }

        url = book.url
        title = book.title
        thumbnailUrl = book.cover

        val artists = group("artist").filter { it != "Unknown" }.joinToString().ifEmpty { null }
        artist = artists
        author = artists

        genres = book.tags.map { it.name }
        val statusLabel = book.status?.label.orEmpty().lowercase()
        status = when {
            "ongoing" in statusLabel -> SManga.Status.ONGOING
            "completed" in statusLabel -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }

        // Not split on commas, which titles have too
        altTitles = book.alt?.split(" / ").orEmpty()
        props.stats?.let {
            stats = SManga.Stats(views = it.views)
            if (it.ratings != 0) rating = SManga.Rating.of(it.rating, max = 5, votes = it.ratings)
        }
        extraInfo = listOf(
            SManga.ExtraInfo("Parody", group("parody")),
            SManga.ExtraInfo("Character", group("character")),
            SManga.ExtraInfo("Type", book.type?.label),
            SManga.ExtraInfo("Pages", pages?.toString()),
            SManga.ExtraInfo("Language", group("language")),
            SManga.ExtraInfo("Released", book.year?.toString()),
        )
    }
}

@Serializable
class ReaderDto(private val props: Props) {

    @Serializable
    class Props(
        val book: Book? = null,
        val images: List<String?> = emptyList(),
        val avif: List<String?> = emptyList(),
    )

    @Serializable
    class Book(val url: String)

    val bookUrl get() = props.book?.url

    // `avif` holds the same pages by index, so either list fills a page missing from the other
    fun toPages(preferAvif: Boolean): List<Page> = (0 until maxOf(props.images.size, props.avif.size))
        .mapNotNull {
            val webp = props.images.getOrNull(it)
            val avif = props.avif.getOrNull(it)
            if (preferAvif) avif ?: webp else webp ?: avif
        }
        .mapIndexed { index, url -> Page(index, imageUrl = if (url.startsWith("//")) "https:$url" else url) }
}
