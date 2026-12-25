package eu.kanade.tachiyomi.extension.all.ehentai

import android.content.SharedPreferences
import android.net.Uri
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDateTime
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URLEncoder
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong

@Source
abstract class EHentai :
    KeiSource(),
    ConfigurableSource {

    private val ehLang: String = when (lang) {
        "ja" -> "japanese"
        "en" -> "english"
        "zh" -> "chinese"
        "nl" -> "dutch"
        "fr" -> "french"
        "de" -> "german"
        "hu" -> "hungarian"
        "it" -> "italian"
        "ko" -> "korean"
        "pl" -> "polish"
        "pt-BR" -> "portuguese"
        "ru" -> "russian"
        "es" -> "spanish"
        "th" -> "thai"
        "vi" -> "vietnamese"
        "none" -> "n/a"
        "other" -> "other"
        else -> ""
    }

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val memberId: String get() = getMemberIdPref()
    private val passHash: String get() = getPassHashPref()
    private val forceEh: Boolean get() = getForceEhPref()

    private var displayFullTitle: Boolean = preferences.getString(TITLE_PREF, "full") == "full"

    // The site itself changes with the login state: exhentai.org when member cookies are set, e-hentai.org otherwise.
    override val baseUrl: String
        get() = when {
            System.getenv("CI") == "true" -> "https://e-hentai.org"
            !forceEh && memberId.isNotEmpty() && passHash.isNotEmpty() -> "https://exhentai.org"
            else -> "https://e-hentai.org"
        }

    // Listings are paged with a "next" cursor (last gallery id of the previous page), not page numbers.
    // Cursors are kept per listing url and page, so interleaved listings and searches can't overwrite each other.
    // The cache is bounded, so a cursor can be evicted: loadListing rebuilds it instead of ending the listing.
    private class Cursor(val requestId: Long, val value: String)

    private val nextCursors = object : LinkedHashMap<String, Cursor>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cursor>): Boolean = size > MAX_CURSORS
    }

    // Ordered by when a listing request was sent, so a slow older response can't replace a newer cursor
    private val listingRequestCounter = AtomicLong()

    private class ListingResult(val page: MangasPage, val nextCursor: String?)

    private fun cursorKey(listingUrl: String, page: Int) = "$listingUrl#$page"

    private fun isLangNatural(): Boolean = lang !in listOf("none", "other")

    override suspend fun getPopularManga(page: Int): MangasPage = if (isLangNatural()) {
        loadListing("$baseUrl/?f_search=${languageTag()}&f_srdd=5&f_sr=on", page)
    } else {
        getLatestUpdates(page)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = if (isLangNatural()) {
        loadListing("$baseUrl/?f_search=${languageTag()}", page)
    } else {
        loadListing(baseUrl, page)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.startsWith(PREFIX_ID_SEARCH)) {
            return MangasPage(listOf(fetchGallery(query.removePrefix(PREFIX_ID_SEARCH))), false)
        }

        val enforceLanguageFilter = filters.firstInstanceOrNull<EnforceLanguageFilter>()?.state == true
        var modifiedQuery = when {
            !isLangNatural() -> query
            query.isBlank() -> languageTag(enforceLanguageFilter)
            else -> languageTag(enforceLanguageFilter).let { if (it.isNotEmpty()) "$query,$it" else query }
        }
        filters.filterIsInstance<TextFilter>().forEach { filter ->
            if (filter.state.isNotEmpty()) {
                val splitted = filter.state.split(",").filter(String::isNotBlank)
                splitted.forEach { tag ->
                    val trimmed = tag.trim().lowercase()
                    val tagName = trimmed.removePrefix("-")
                    val isExclude = trimmed.startsWith('-')
                    modifiedQuery += if (isExclude) {
                        " -${filter.type}:\"$tagName\""
                    } else {
                        " ${filter.type}:\"$tagName\""
                    }
                }
            }
        }
        val baseSearchUrl = "$baseUrl$QUERY_PREFIX&f_search=${URLEncoder.encode(modifiedQuery, "UTF-8")}"
        val uri = Uri.parse(baseSearchUrl).buildUpon()
        // The site returns nothing when no genre is selected, so select them all
        filters.firstInstanceOrNull<GenreGroup>()?.state?.let {
            if (it.none(GenreOption::state)) {
                for (i in it) {
                    i.state = true
                }
            }
        }

        filters.forEach {
            if (it is UriFilter) it.addToUri(uri)
        }

        val listingUrl = uri.toString()
        return loadListing(listingUrl, page, useFrom = listingUrl.contains("f_spf") || listingUrl.contains("f_spt"))
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host.removePrefix("www.") !in setOf("e-hentai.org", "exhentai.org")) return null
        val segments = url.pathSegments
        if (segments.size < 3 || segments[0] != "g") return null
        return fetchGallery("${segments[1]}/${segments[2]}")
    }

    private suspend fun fetchGallery(idAndToken: String): SManga = client.get("$baseUrl/g/$idAndToken", Fetch.DOCUMENT).toMangaDetails()

    override val supportsRelatedMangas = true

    // The site has no related list: other versions of the gallery first, then galleries by its artists or groups
    override suspend fun fetchRelatedMangaList(manga: SManga): List<SManga> = coroutineScope {
        val doc = client.get("$baseUrl${manga.url}", Fetch.DOCUMENT).asJsoup()

        val parentUrl = doc.select("#gdd tr")
            .firstOrNull { it.selectFirst(".gdt1")?.text() == "Parent:" }
            ?.selectFirst(".gdt2 a")?.absUrl("href")
        val parent = parentUrl?.let { async { client.get(it, Fetch.DOCUMENT).toMangaDetails() } }

        val newerVersions = doc.select("#gnd a").map { link ->
            SManga.create().apply {
                url = ExGalleryMetadata.normalizeUrl(link.attr("href"))
                title = formatTitle(link.text())
            }
        }

        val creatorTerms = doc.select("#taglist tr").flatMap { row ->
            val namespace = row.selectFirst(".tc")?.text()?.removeSuffix(":")
            if (namespace !in CREATOR_NAMESPACES) return@flatMap emptyList()
            row.select("div").map { "$namespace:\"${it.text()}$\"" }
        }
        // ~ ORs the terms, so a gallery by any one of them matches
        val sameCreators = async {
            if (creatorTerms.isEmpty()) return@async emptyList()
            val query = if (creatorTerms.size == 1) creatorTerms.single() else creatorTerms.joinToString(" ") { "~$it" }
            getSearchMangaList(1, query, FilterList()).mangas
        }

        (listOfNotNull(parent?.await()) + newerVersions + sameCreators.await())
            .distinctBy { it.url }
            .filterNot { it.url == manga.url }
    }

    private suspend fun loadListing(listingUrl: String, page: Int, useFrom: Boolean = false): MangasPage {
        // Resume from the nearest page whose cursor is still cached, or from the first page if none is
        var current = 1
        var cursor: String? = null
        for (candidate in page downTo 2) {
            val cached = synchronized(nextCursors) { nextCursors[cursorKey(listingUrl, candidate)] }
            if (cached != null) {
                current = candidate
                cursor = cached.value
                break
            }
        }

        while (true) {
            val result = fetchListingPage(listingUrl, current, cursor, useFrom)
            if (current == page) return result.page
            if (!result.page.hasNextPage) return MangasPage(emptyList(), false)
            cursor = result.nextCursor ?: return MangasPage(emptyList(), false)
            current++
        }
    }

    private suspend fun fetchListingPage(listingUrl: String, page: Int, cursor: String?, useFrom: Boolean): ListingResult {
        val requestId = listingRequestCounter.incrementAndGet()
        var url = listingUrl
        if (cursor != null) {
            if (useFrom) url = addParam(url, "from", cursor)
            url = addParam(url, "next", cursor)
        }
        return parseMangaPage(client.get(url, Fetch.DOCUMENT), listingUrl, page, requestId)
    }

    private fun languageTag(enforceLanguageFilter: Boolean = false): String = if (enforceLanguageFilter || getEnforceLanguagePref()) "language:$ehLang" else ""

    private fun parseMangaPage(response: Response, listingUrl: String, page: Int, requestId: Long): ListingResult {
        val doc = response.asJsoup()
        // Support Minimal/Compact (td.glname), Extended (table.itg.glte tr), and Thumbnail (div.itg.gld .gl1t)
        val rawElements = doc.select("table.itg td.glname")
            .ifEmpty { doc.select("table.itg.glte tr").filter { it.selectFirst(".gl1e a") != null } }
            .ifEmpty { doc.select("div.itg.gld .gl1t") }

        val mangaElements = if (isLangNatural() && getEnforceLanguagePref()) {
            // elements without a language tag are kept
            rawElements.filter { element ->
                element.selectFirst("div[title^=language]")?.let { it.text() == ehLang } ?: true
            }
        } else {
            rawElements
        }

        val mangas = mangaElements.mapNotNull { element ->
            val link = element.selectFirst(".gl2e a, .gl1e a, a") ?: return@mapNotNull null
            val galleryTitle = element.selectFirst(".glink")?.text()
                ?: link.selectFirst("img")?.attr("title")?.takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val thumbImg = element.selectFirst(".gl1e img, img")
                ?: element.parent()?.selectFirst(".glthumb img")
            SManga.create().apply {
                title = formatTitle(galleryTitle)
                url = ExGalleryMetadata.normalizeUrl(link.attr("href"))
                thumbnail_url = thumbImg?.let { img ->
                    img.absUrl("data-src").ifEmpty { img.absUrl("src") }.ifEmpty { null }
                }
            }
        }

        val nextId = doc.selectFirst("a#unext[href]")?.absUrl("href")?.toHttpUrlOrNull()?.queryParameter("next")
            ?: rawElements.lastOrNull()?.selectFirst(".gl2e a, .gl1e a, a")
                ?.let { ExGalleryMetadata.galleryId(it.attr("href")) }
        nextId?.let { id ->
            val key = cursorKey(listingUrl, page + 1)
            synchronized(nextCursors) {
                val existing = nextCursors[key]
                if (existing == null || existing.requestId <= requestId) {
                    nextCursors[key] = Cursor(requestId, id)
                }
            }
        }

        val hasNextPage = doc.select("a#unext[href]").hasText()

        return ListingResult(MangasPage(mangas, hasNextPage), nextId)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val showVersions = fetchChapters && getShowVersionsPref()
        val initialDoc = if (fetchDetails || showVersions) {
            client.get("$baseUrl${manga.url}", Fetch.DOCUMENT).asJsoup()
        } else {
            null
        }
        val updatedManga = if (fetchDetails && initialDoc != null) {
            initialDoc.toMangaDetails(manga.url)
        } else {
            manga
        }
        val updatedChapters = when {
            !fetchChapters -> chapters

            showVersions && initialDoc != null -> fetchVersionChapters(manga.url, initialDoc)

            else -> listOf(
                SChapter.create().apply {
                    url = manga.url
                    name = "Chapter"
                    chapter_number = 1f
                },
            )
        }
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    // Walks Parent links to the root gallery and lists #gnd newer versions as chapters (matching Komikku/SY)
    private suspend fun fetchVersionChapters(startUrl: String, startDoc: Document): List<SChapter> {
        var currentUrl = startUrl
        var doc = startDoc
        val visited = mutableSetOf(ExGalleryMetadata.galleryId(startUrl))

        while (true) {
            val parentLink = doc.select("#gdd .gdt1")
                .firstOrNull { it.text().equals("parent:", ignoreCase = true) }
                ?.nextElementSibling()
                ?.selectFirst("a")
                ?.attr("href")
                ?: break
            val parentId = ExGalleryMetadata.galleryId(parentLink)
            if (!visited.add(parentId)) break
            currentUrl = ExGalleryMetadata.normalizeUrl(parentLink)
            doc = client.get("$baseUrl$currentUrl", Fetch.DOCUMENT).asJsoup()
        }

        val galleryPath = doc.location().ifEmpty { currentUrl }
        val rootUrl = if (ExGalleryMetadata.hasToken(galleryPath)) {
            ExGalleryMetadata.normalizeUrl(galleryPath)
        } else {
            currentUrl
        }
        val rootPosted = doc.select("#gdd .gdt1")
            .firstOrNull { it.text().equals("posted:", ignoreCase = true) }
            ?.nextElementSibling()
            ?.text()
        val self = SChapter.create().apply {
            url = rootUrl
            name = "v1: ${doc.selectFirst("#gn")?.text().orEmpty()}"
            chapter_number = 1f
            date_upload = rootPosted?.let { EX_DATE_FORMAT.tryParseDateTime(it, ZoneOffset.UTC) } ?: 0L
        }

        val newerChapters = doc.select("#gnd a").mapIndexed { index, newGallery ->
            val link = newGallery.attr("href")
            val posted = (newGallery.nextSibling() as? TextNode)?.text()?.removePrefix(", added ")?.trim()
            SChapter.create().apply {
                url = ExGalleryMetadata.normalizeUrl(link)
                name = "v${index + 2}: ${newGallery.text()}"
                chapter_number = index + 2f
                date_upload = posted?.let { EX_DATE_FORMAT.tryParseDateTime(it, ZoneOffset.UTC) } ?: 0L
            }
        }

        return newerChapters.reversed() + self
    }

    private fun Response.toMangaDetails(storedUrl: String? = null): SManga = asJsoup().toMangaDetails(storedUrl)

    private fun Document.toMangaDetails(storedUrl: String? = null): SManga {
        val galleryPath = location().toHttpUrlOrNull()?.encodedPath ?: storedUrl.orEmpty()
        val doc = this
        return with(ExGalleryMetadata()) {
            // Same url form as the listing, so a gallery has one stored url however it was added.
            // Entries saved by the old id search have a tokenless /g/<id>/ path: keep it as stored when the site doesn't redirect to a tokenized one
            url = if (ExGalleryMetadata.hasToken(galleryPath)) {
                ExGalleryMetadata.normalizeUrl(galleryPath)
            } else {
                storedUrl ?: galleryPath
            }
            title = doc.select("#gn").text().nullIfBlank()

            altTitle = doc.select("#gj").text().nullIfBlank()

            // Thumbnail is set as background of element in style attribute
            thumbnailUrl = doc.select("#gd1 div").attr("style").nullIfBlank()?.let {
                it.substring(it.indexOf('(') + 1 until it.lastIndexOf(')'))
            }
            category = doc.select("#gdc div").text().nullIfBlank()?.lowercase()

            uploader = doc.select("#gdn").text().nullIfBlank()

            doc.select("#gdd tr").forEach {
                it.select(".gdt1")
                    .text()
                    .nullIfBlank()
                    ?.let { left ->
                        it.select(".gdt2")
                            .text()
                            .nullIfBlank()
                            ?.let { right ->
                                ignore {
                                    when (
                                        left.removeSuffix(":")
                                            .lowercase()
                                    ) {
                                        "posted" -> datePosted = EX_DATE_FORMAT.tryParseDateTime(right, ZoneOffset.UTC).takeIf { it != 0L }

                                        "visible" -> visible = right.nullIfBlank()

                                        "language" -> {
                                            language = right.removeSuffix(TR_SUFFIX).trim().nullIfBlank()
                                            translated = right.endsWith(TR_SUFFIX, true)
                                        }

                                        "file size" -> size = parseHumanReadableByteCount(right)?.toLong()

                                        "length" -> length = right.removeSuffix("pages").trim().nullIfBlank()?.toInt()

                                        "favorited" -> favorites = right.removeSuffix("times").trim().nullIfBlank()?.toInt()
                                    }
                                }
                            }
                    }
            }

            ignore {
                averageRating = doc.select("#rating_label")
                    .text()
                    .removePrefix("Average:")
                    .trim()
                    .nullIfBlank()
                    ?.toDouble()
                ratingCount = doc.select("#rating_count")
                    .text()
                    .nullIfBlank()
                    ?.toInt()
            }

            doc.select("#taglist tr").forEach {
                val namespace = it.select(".tc").text().removeSuffix(":")
                val currentTags = it.select("div").map { element ->
                    Tag(
                        element.text(),
                        element.hasClass("gtl"),
                    )
                }
                tags[namespace] = currentTags
            }

            SManga.create().apply {
                copyTo(this)
                (this@with.title ?: this@with.altTitle)?.let { title = formatTitle(it) }
                update_strategy = if (getShowVersionsPref()) UpdateStrategy.ALWAYS_UPDATE else UpdateStrategy.ONLY_FETCH_ONCE
            }
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pageUrls = mutableListOf<String>()
        var next: String? = "$baseUrl${chapter.url}"
        while (next != null) {
            val doc = client.get(next, Fetch.DOCUMENT).asJsoup()
            val hrefs = doc.select("#gdt a").map { it.attr("abs:href") }
            // Newer layout links every thumbnail to the multi-page viewer
            hrefs.firstOrNull { "/mpv/" in it }?.let { return getMpvPages(it) }
            pageUrls += hrefs
            next = nextPageUrl(doc)
        }
        return pageUrls.mapIndexed { index, url -> Page(index, url = url) }
    }

    private suspend fun getMpvPages(mpvHref: String): List<Page> {
        val scripts = client.get(mpvHref.substringBefore('#'), Fetch.DOCUMENT).asJsoup()
            .select("script")
            .joinToString("\n") { it.data() }
        val gid = GID_REGEX.find(scripts)?.groupValues?.get(1)
            ?: throw Exception("Could not find gallery id on MPV page")
        val imageList = IMAGE_LIST_REGEX.find(scripts)?.groupValues?.get(1)
            ?: throw Exception("Could not find image list on MPV page")
        return imageList.parseAs<List<MpvImageDto>>().mapIndexed { index, image ->
            Page(index, url = "$baseUrl/s/${image.key}/$gid-${index + 1}")
        }
    }

    private fun nextPageUrl(element: Element) = element.select("a[onclick=return false]").last()?.let {
        if (it.text() == ">") it.attr("abs:href") else null
    }

    override suspend fun getImageUrl(page: Page): String = imageUrlParse(client.get(page.url, Fetch.DOCUMENT), true)

    private fun imageUrlParse(response: Response, isGetBakImageUrl: Boolean): String {
        val doc = response.asJsoup()
        val imgUrl = doc.select("#img").attr("abs:src")
        val nlValue = NL_REGEX.find(doc.selectFirst("#loadfail")?.attr("onclick").orEmpty())?.groupValues?.get(1)

        if (getOriginalImagePref()) {
            val originalUrl = doc.selectFirst("a[href*=/fullimg/]")?.attr("abs:href")
            if (!originalUrl.isNullOrEmpty()) {
                return originalUrl.toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("nl", nlValue)
                    .build()
                    .toString()
            }
        }

        if (imgUrl.isEmpty()) {
            val reason = doc.body().text().take(200).ifEmpty { "empty response" }
            throw Exception("Could not find image on page: $reason")
        }

        if (!isGetBakImageUrl) return imgUrl
        if (nlValue.isNullOrEmpty()) return imgUrl
        val bakUrl = response.request.url.newBuilder()
            .addQueryParameter("nl", nlValue)
            .toString()
        return "$imgUrl#$bakUrl"
    }

    override fun getFilterList(data: JsonElement?) = getFilters(getEnforceLanguagePref())

    private val languageMappings = listOf(
        Pair("japanese", listOf("0", "1024", "2048")),
        Pair("english", listOf("1", "1025", "2049")),
        Pair("chinese", listOf("10", "1034", "2058")),
        Pair("dutch", listOf("20", "1044", "2068")),
        Pair("french", listOf("30", "1054", "2078")),
        Pair("german", listOf("40", "1064", "2088")),
        Pair("hungarian", listOf("50", "1074", "2098")),
        Pair("italian", listOf("60", "1084", "2108")),
        Pair("korean", listOf("70", "1094", "2118")),
        Pair("polish", listOf("80", "1104", "2128")),
        Pair("portuguese", listOf("90", "1114", "2138")),
        Pair("russian", listOf("100", "1124", "2148")),
        Pair("spanish", listOf("110", "1134", "2158")),
        Pair("thai", listOf("120", "1144", "2168")),
        Pair("vietnamese", listOf("130", "1154", "2178")),
        Pair("n/a", listOf("254", "1278", "2302")),
        Pair("other", listOf("255", "1279", "2303")),
    )

    private fun buildUConfig(requestUrl: HttpUrl): String {
        // "prn_n" hides the "popular right now" pane we can't parse.
        // Existing WebView uconfig flags (e.g. account filters) are preserved when present.
        val existingTokens = network.client.cookieJar.loadForRequest(requestUrl)
            .firstOrNull { it.name == "uconfig" }
            ?.value
            ?.split('-')
            ?.filter { it.isNotBlank() && !it.startsWith("prn_") }
            .orEmpty()

        val hasExcludedLangs = existingTokens.any { it.startsWith("xl_") }
        val excludedLanguages = languageMappings.filter { it.first != ehLang }
            .flatMap { it.second }
            .joinToString("x")

        return buildList {
            addAll(existingTokens)
            add("prn_n")
            if (!hasExcludedLangs) {
                add("xl_$excludedLanguages")
            }
        }.joinToString("-")
    }

    private fun buildCookieHeader(requestUrl: HttpUrl): String = listOf(
        "uconfig" to buildUConfig(requestUrl),
        // Bypass "Offensive For Everyone" content warning
        "nw" to "1",
        "ipb_member_id" to getCookieValueForRequest(requestUrl, MEMBER_ID_PREF_TITLE, MEMBER_ID_PREF_DEFAULT_VALUE, MEMBER_ID_PREF_KEY),
        "ipb_pass_hash" to getCookieValueForRequest(requestUrl, PASS_HASH_PREF_TITLE, PASS_HASH_PREF_DEFAULT_VALUE, PASS_HASH_PREF_KEY),
        "ipb_session_id" to getCookieValueForRequest(requestUrl, SESSION_ID_PREF_TITLE, SESSION_ID_PREF_DEFAULT_VALUE, SESSION_ID_PREF_KEY),
        "sk" to getCookieValueForRequest(requestUrl, SK_PREF_TITLE, SK_PREF_DEFAULT_VALUE, SK_PREF_KEY),
        "igneous" to getCookieValueForRequest(requestUrl, IGNEOUS_PREF_TITLE, IGNEOUS_PREF_DEFAULT_VALUE, IGNEOUS_PREF_KEY),
    ).filter { it.second.isNotEmpty() }
        .joinToString("; ") { "${it.first}=${it.second}" }

    private fun formatTitle(title: String): String = if (displayFullTitle) title else title.shortenTitle()

    private fun String.shortenTitle(): String = replace(SHORTEN_TITLE_REGEX, "").trim().ifEmpty { this }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = cookieJar(CookieJar.NO_COOKIES)
        .addInterceptor { chain -> proceedWithImageFallback(chain) }
        .addInterceptor { chain -> proceedWithSiteCookies(chain) }

    // A plain header rather than addCookie, which would also write these into the WebView cookie store and
    // replace a newer WebView login, and the user's own uconfig there, with this source's values
    private fun proceedWithSiteCookies(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = baseUrl.toHttpUrl().host
        if (request.url.host != host && !request.url.host.endsWith(".$host")) return chain.proceed(request)
        return chain.proceed(request.newBuilder().header("Cookie", buildCookieHeader(request.url)).build())
    }

    // Image urls carry the backup page url as a fragment: if the image fails to load, resolve a fresh one from it
    private fun proceedWithImageFallback(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val result = runCatching { chain.proceed(request) }
        val bakUrl = request.url.fragment ?: return result.getOrThrow()

        val response = result.getOrNull()
        val isUsableImage = response?.isSuccessful == true &&
            runCatching { response.hasValidImageHeader() }.getOrDefault(false)
        if (isUsableImage) return result.getOrThrow()

        val bakHttpUrl = bakUrl.toHttpUrlOrNull()
        val sourceHost = baseUrl.toHttpUrl().host
        if (bakHttpUrl == null ||
            !(bakHttpUrl.host == sourceHost || bakHttpUrl.host.endsWith(".$sourceHost"))
        ) {
            return result.getOrThrow()
        }
        response?.close()
        val bakRequest = Request.Builder().url(bakHttpUrl).headers(headers).build()
        val newImageUrl = try {
            imageUrlParse(chain.proceed(bakRequest), false)
        } catch (e: Exception) {
            result.exceptionOrNull()?.let { throw it }
            throw java.io.IOException("Image fallback failed (HTTP ${response?.code})", e)
        }
        return chain.proceed(request.newBuilder().url(newImageUrl).build())
    }

    private fun Response.hasValidImageHeader(): Boolean {
        val header = peekBody(IMAGE_HEADER_SIZE).bytes()
        return IMAGE_SIGNATURES.any { header.startsWith(it) } ||
            (header.startsWith(RIFF_SIGNATURE) && header.startsWith(WEBP_SIGNATURE, 8)) ||
            header.startsWith(FTYP_SIGNATURE, 4)
    }

    private fun ByteArray.startsWith(signature: ByteArray, offset: Int = 0): Boolean = size >= offset + signature.size && signature.indices.all { this[offset + it] == signature[it] }

    private fun addParam(url: String, param: String, value: String) = Uri.parse(url)
        .buildUpon()
        .appendQueryParameter(param, value)
        .toString()

    @Serializable
    class MpvImageDto(
        @SerialName("k") val key: String,
    )

    companion object {
        const val QUERY_PREFIX = "?f_apply=Apply+Filter"
        const val PREFIX_ID_SEARCH = "id:"
        private val CREATOR_NAMESPACES = setOf("artist", "group")
        private val FORUMS_URL = "https://forums.e-hentai.org".toHttpUrl()
        const val TR_SUFFIX = "TR"

        private const val MAX_CURSORS = 100

        private val NL_REGEX = Regex("nl\\('(.+?)'\\)")
        private val GID_REGEX = Regex("""var\s+gid\s*=\s*(\d+)""")
        private val IMAGE_LIST_REGEX = Regex("""var\s+imagelist\s*=\s*(\[.*?\]);""", RegexOption.DOT_MATCHES_ALL)
        private val SHORTEN_TITLE_REGEX = Regex("""(\[[^]]*]|[({][^)}]*[)}])""")

        private const val IMAGE_HEADER_SIZE = 12L
        private val IMAGE_SIGNATURES = listOf(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            "GIF87a".toByteArray(),
            "GIF89a".toByteArray(),
            // JPEG XL codestream and container
            byteArrayOf(0xFF.toByte(), 0x0A),
            byteArrayOf(0, 0, 0, 0x0C, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87.toByte(), 0x0A),
        )
        private val RIFF_SIGNATURE = "RIFF".toByteArray()
        private val WEBP_SIGNATURE = "WEBP".toByteArray()

        // ISO-BMFF box type, as in AVIF/HEIF
        private val FTYP_SIGNATURE = "ftyp".toByteArray()

        // Preferences vals
        private const val ENFORCE_LANGUAGE_PREF_KEY = "ENFORCE_LANGUAGE"
        private const val ENFORCE_LANGUAGE_PREF_TITLE = "Enforce Language"
        private const val ENFORCE_LANGUAGE_PREF_SUMMARY = "If checked, forces browsing of manga matching a language tag"
        private const val ENFORCE_LANGUAGE_PREF_DEFAULT_VALUE = false

        private const val ORIGINAL_IMAGE_PREF_KEY = "ORIGINAL_IMAGE"
        private const val ORIGINAL_IMAGE_PREF_TITLE = "Original Image"
        private const val ORIGINAL_IMAGE_PREF_SUMMARY = "If checked, if your account has permission, it will use the original image and the image enhancement process will be slower"
        private const val ORIGINAL_IMAGE_PREF_DEFAULT_VALUE = false

        private const val MEMBER_ID_PREF_KEY = "MEMBER_ID"
        private const val MEMBER_ID_PREF_TITLE = "ipb_member_id"
        private const val MEMBER_ID_PREF_SUMMARY = "ipb_member_id value"
        private const val MEMBER_ID_PREF_DEFAULT_VALUE = ""

        private const val PASS_HASH_PREF_KEY = "PASS_HASH"
        private const val PASS_HASH_PREF_TITLE = "ipb_pass_hash"
        private const val PASS_HASH_PREF_SUMMARY = "ipb_pass_hash value"
        private const val PASS_HASH_PREF_DEFAULT_VALUE = ""

        private const val IGNEOUS_PREF_KEY = "IGNEOUS"
        private const val IGNEOUS_PREF_TITLE = "igneous"
        private const val IGNEOUS_PREF_SUMMARY = "igneous value override"
        private const val IGNEOUS_PREF_DEFAULT_VALUE = ""

        private const val SK_PREF_KEY = "SK"
        private const val SK_PREF_TITLE = "sk"
        private const val SK_PREF_SUMMARY = "sk cookie value (used for MyTags and favorites)"
        private const val SK_PREF_DEFAULT_VALUE = ""

        private const val SESSION_ID_PREF_KEY = "IPB_SESSION_ID"
        private const val SESSION_ID_PREF_TITLE = "ipb_session_id"
        private const val SESSION_ID_PREF_SUMMARY = "ipb_session_id cookie value"
        private const val SESSION_ID_PREF_DEFAULT_VALUE = ""

        private const val TITLE_PREF = "Display manga title as:"

        private const val SHOW_VERSIONS_PREF_KEY = "SHOW_VERSIONS"
        private const val SHOW_VERSIONS_PREF_TITLE = "Show gallery versions as chapters"
        private const val SHOW_VERSIONS_PREF_SUMMARY = "Load newer gallery versions as separate chapters (for apps without built-in E-Hentai support)"
        private const val SHOW_VERSIONS_PREF_DEFAULT_VALUE = false

        private const val FORCE_EH = "FORCE_EH"
        private const val FORCE_EH_TITLE = "Force e-hentai"
        private const val FORCE_EH_SUMMARY = "Force e-hentai to avoid content on exhentai"
        private const val FORCE_EH_DEFAULT_VALUE = true
    }

    // Preferences

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val forceEhPref = CheckBoxPreference(screen.context).apply {
            key = FORCE_EH
            title = FORCE_EH_TITLE
            summary = FORCE_EH_SUMMARY
            setDefaultValue(FORCE_EH_DEFAULT_VALUE)
        }

        val enforceLanguagePref = CheckBoxPreference(screen.context).apply {
            key = "${ENFORCE_LANGUAGE_PREF_KEY}_$lang"
            title = ENFORCE_LANGUAGE_PREF_TITLE
            summary = ENFORCE_LANGUAGE_PREF_SUMMARY
            setDefaultValue(ENFORCE_LANGUAGE_PREF_DEFAULT_VALUE)
        }

        val originalImagePref = CheckBoxPreference(screen.context).apply {
            key = "${ORIGINAL_IMAGE_PREF_KEY}_$lang"
            title = ORIGINAL_IMAGE_PREF_TITLE
            summary = ORIGINAL_IMAGE_PREF_SUMMARY
            setDefaultValue(ORIGINAL_IMAGE_PREF_DEFAULT_VALUE)
        }

        val memberIdPref = EditTextPreference(screen.context).apply {
            key = MEMBER_ID_PREF_KEY
            title = MEMBER_ID_PREF_TITLE
            summary = MEMBER_ID_PREF_SUMMARY

            setDefaultValue(MEMBER_ID_PREF_DEFAULT_VALUE)
        }

        val passHashPref = EditTextPreference(screen.context).apply {
            key = PASS_HASH_PREF_KEY
            title = PASS_HASH_PREF_TITLE
            summary = PASS_HASH_PREF_SUMMARY

            setDefaultValue(PASS_HASH_PREF_DEFAULT_VALUE)
        }

        val igneousPref = EditTextPreference(screen.context).apply {
            key = IGNEOUS_PREF_KEY
            title = IGNEOUS_PREF_TITLE
            summary = IGNEOUS_PREF_SUMMARY

            setDefaultValue(IGNEOUS_PREF_DEFAULT_VALUE)
        }

        val skPref = EditTextPreference(screen.context).apply {
            key = SK_PREF_KEY
            title = SK_PREF_TITLE
            summary = SK_PREF_SUMMARY

            setDefaultValue(SK_PREF_DEFAULT_VALUE)
        }

        val sessionIdPref = EditTextPreference(screen.context).apply {
            key = SESSION_ID_PREF_KEY
            title = SESSION_ID_PREF_TITLE
            summary = SESSION_ID_PREF_SUMMARY

            setDefaultValue(SESSION_ID_PREF_DEFAULT_VALUE)
        }

        val titlePref = ListPreference(screen.context).apply {
            key = TITLE_PREF
            title = TITLE_PREF
            entries = arrayOf("Full Title", "Short Title")
            entryValues = arrayOf("full", "short")
            summary = "%s"
            setDefaultValue("full")

            setOnPreferenceChangeListener { _, newValue ->
                displayFullTitle = newValue == "full"
                true
            }
        }

        val showVersionsPref = CheckBoxPreference(screen.context).apply {
            key = SHOW_VERSIONS_PREF_KEY
            title = SHOW_VERSIONS_PREF_TITLE
            summary = SHOW_VERSIONS_PREF_SUMMARY
            setDefaultValue(SHOW_VERSIONS_PREF_DEFAULT_VALUE)
        }

        screen.addPreference(forceEhPref)
        screen.addPreference(memberIdPref)
        screen.addPreference(passHashPref)
        screen.addPreference(sessionIdPref)
        screen.addPreference(skPref)
        screen.addPreference(igneousPref)
        screen.addPreference(titlePref)
        screen.addPreference(showVersionsPref)
        screen.addPreference(originalImagePref)
        screen.addPreference(enforceLanguagePref)
    }

    private fun getEnforceLanguagePref(): Boolean = preferences.getBoolean("${ENFORCE_LANGUAGE_PREF_KEY}_$lang", ENFORCE_LANGUAGE_PREF_DEFAULT_VALUE)

    private fun getOriginalImagePref(): Boolean = preferences.getBoolean("${ORIGINAL_IMAGE_PREF_KEY}_$lang", ORIGINAL_IMAGE_PREF_DEFAULT_VALUE)

    private fun getShowVersionsPref(): Boolean = preferences.getBoolean(SHOW_VERSIONS_PREF_KEY, SHOW_VERSIONS_PREF_DEFAULT_VALUE)

    private fun getCookieValue(cookieTitle: String, defaultValue: String, prefKey: String): String {
        // The app's cookie jar holds the WebView login; this source's own client sends no cookie jar.
        // Query FORUMS_URL here because baseUrl itself depends on memberId/passHash.
        val value = network.client.cookieJar.loadForRequest(FORUMS_URL)
            .firstOrNull { it.name == cookieTitle }
            ?.value

        return value ?: preferences.getString(prefKey, defaultValue) ?: defaultValue
    }

    private fun getCookieValueForRequest(requestUrl: HttpUrl, cookieTitle: String, defaultValue: String, prefKey: String): String {
        val value = (
            network.client.cookieJar.loadForRequest(requestUrl) +
                network.client.cookieJar.loadForRequest(FORUMS_URL)
            )
            .firstOrNull { it.name == cookieTitle }
            ?.value

        return value ?: preferences.getString(prefKey, defaultValue) ?: defaultValue
    }

    private fun getPassHashPref(): String = getCookieValue(PASS_HASH_PREF_TITLE, PASS_HASH_PREF_DEFAULT_VALUE, PASS_HASH_PREF_KEY)

    private fun getMemberIdPref(): String = getCookieValue(MEMBER_ID_PREF_TITLE, MEMBER_ID_PREF_DEFAULT_VALUE, MEMBER_ID_PREF_KEY)

    private fun getForceEhPref(): Boolean = preferences.getBoolean(FORCE_EH, FORCE_EH_DEFAULT_VALUE)
}
