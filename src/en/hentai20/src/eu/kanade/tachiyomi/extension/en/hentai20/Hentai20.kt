package eu.kanade.tachiyomi.extension.en.hentai20

import eu.kanade.tachiyomi.multisrc.mangathemesia.MangaThemesia
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.model.MangasPage
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document

@Source
abstract class Hentai20 : MangaThemesia() {
    override fun OkHttpClient.Builder.configureClient() = rateLimit(1)

    // KeiSource leaves an empty title unset in the app, which then fails the whole page, so cards without a title are dropped
    override fun searchMangaParse(document: Document): MangasPage = super.searchMangaParse(document).let { page ->
        page.copy(mangas = page.mangas.filter { it.title.isNotEmpty() })
    }
}
