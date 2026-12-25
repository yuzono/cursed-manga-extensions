package eu.kanade.tachiyomi.extension.all.ehentai

import keiyoushi.source.model.SManga
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val EH_ARTIST_NAMESPACE = "artist"
private const val EH_AUTHOR_NAMESPACE = "author"

private val ONGOING_SUFFIX = arrayOf(
    "[ongoing]",
    "(ongoing)",
    "{ongoing}",
)

val EX_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

fun ExGalleryMetadata.copyTo(manga: SManga) {
    url?.let { manga.url = it }
    thumbnailUrl?.let { manga.thumbnailUrl = it }

    (title ?: altTitle)?.let { manga.title = it }

    // Set artist (if we can find one)
    tags[EH_ARTIST_NAMESPACE]?.let {
        if (it.isNotEmpty()) manga.artist = it.joinToString(transform = Tag::name)
    }
    // Set author (if we can find one)
    tags[EH_AUTHOR_NAMESPACE]?.let {
        if (it.isNotEmpty()) manga.author = it.joinToString(transform = Tag::name)
    }

    // Build genre from all tag namespaces
    // Format: "namespace:tagname" so each chip is distinct and clickable as a valid EH search query.
    val tagGenres = tags
        .flatMap { (namespace, tagList) ->
            tagList.map { tag -> "$namespace:${tag.name}" }
        }
        .sorted()

    manga.genres = tagGenres

    // Try to automatically identify if it is ongoing, we try not to be too lenient here to avoid making mistakes
    // We default to completed
    manga.status = SManga.Status.COMPLETED
    title?.let { t ->
        if (ONGOING_SUFFIX.any {
                t.endsWith(it, ignoreCase = true)
            }
        ) {
            manga.status = SManga.Status.ONGOING
        }
    }

    manga.altTitles = listOfNotNull(title, altTitle)
    manga.rating = SManga.Rating.of(averageRating, max = 5, votes = ratingCount)
    manga.stats = SManga.Stats(followers = favorites?.toLong())
    manga.extraInfo = listOf(
        SManga.ExtraInfo("Parodies", tags["parody"].orEmpty().map(Tag::name)),
        SManga.ExtraInfo("Characters", tags["character"].orEmpty().map(Tag::name)),
        SManga.ExtraInfo("Category", category),
        SManga.ExtraInfo("Language", language?.let { if (translated == true) "$it TR" else it }),
        SManga.ExtraInfo("Length", this@copyTo.length?.let { "$it pages" }),
        SManga.ExtraInfo("File Size", size?.let { humanReadableByteCount(it, true) }),
        SManga.ExtraInfo("Uploader", uploader),
        SManga.ExtraInfo("Posted", datePosted?.let { EX_DATE_FORMAT.withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(it)) }),
        SManga.ExtraInfo("Visible", visible),
    )
}
