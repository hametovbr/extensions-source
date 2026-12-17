package eu.kanade.tachiyomi.extension.ru.henchan

import eu.kanade.tachiyomi.multisrc.multichan.MultiChan
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.tryParseDateTime
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

@Source
abstract class HenChan : MultiChan() {

    override fun latestUpdatesUrl(page: Int) = "$baseUrl/manga/newest?offset=${20 * (page - 1)}"

    override fun searchMangaUrl(page: Int, query: String, filters: FilterList): String {
        if (query.isNotEmpty()) {
            val url = baseUrl.toHttpUrl().newBuilder()
                .addQueryParameter("do", "search")
                .addQueryParameter("subaction", "search")
                .addQueryParameter("story", query)
                .addQueryParameter("search_start", page.toString())
                .build()
                .toString()
            return url
        }

        var genres = ""

        filters.forEach { filter ->
            if (filter is GenreList) {
                filter.state
                    .filter { !it.isIgnored() }
                    .forEach { f ->
                        genres += (if (f.isExcluded()) "-" else "") + f.id + '+'
                    }
            }
        }

        val orderBy = filters.firstInstanceOrNull<OrderBy>()
        val url = if (genres.isNotEmpty()) {
            val order = orderBy?.toUriPartWithGenres() ?: ""
            "$baseUrl/tags/${genres.dropLast(1)}&sort=manga$order?offset=${20 * (page - 1)}"
        } else {
            val order = orderBy?.toUriPartWithoutGenres() ?: ""
            "$baseUrl/$order?offset=${20 * (page - 1)}"
        }

        return url
    }

    override fun searchMangaSelector() = ".content_row:not(:has(div.item:containsOwn(Тип)))"

    /**
     * Сайт периодически ломается на счётчике просмотров (`hentai_views is full`) и отдаёт
     * HTTP 200 с килобайтной страницей ошибки вместо контента, а закрытые разделы — с заглушкой
     * `404 not found;`. И то и другое легко принять за валидный документ, поэтому все запросы
     * идут через эту обёртку.
     */
    private suspend fun fetchText(url: String): String {
        var lastWasMysqlError = false
        var lastWasMaintenance = false
        repeat(RETRIES) { attempt ->
            val body = try {
                client.get(url, headersBuilder().add("Accept", "image/webp,image/apng").build(), ensureSuccess = false)
                    .body
                    .string()
            } catch (e: SiteUnavailableException) {
                // Сеть/сервер недоступны — повторять бессмысленно, показываем причину сразу.
                throw e
            } catch (e: IOException) {
                if (attempt == RETRIES - 1) throw SiteUnavailableException(networkFailureText(e))
                delay(RETRY_DELAY_MS * (attempt + 1))
                return@repeat
            }

            when {
                body.isAccessDenied() -> throw IOException("Нужна авторизация: войдите на hentaichan.live через WebView и повторите")
                !body.isBrokenPage() -> return body
                else -> {
                    lastWasMysqlError = body.isMysqlError()
                    lastWasMaintenance = body.isMaintenance()
                    if (attempt < RETRIES - 1) delay(RETRY_DELAY_MS * (attempt + 1))
                }
            }
        }

        throw IOException(
            when {
                lastWasMysqlError -> "Сайт отдаёт MySQL-ошибку счётчика просмотров, попробуйте позже"
                lastWasMaintenance -> "Сайт на техническом обслуживании, попробуйте позже"
                else -> "Сайт вернул пустую страницу"
            },
        )
    }

    /**
     * Сайт периодически отваливается целиком (сброс соединения), и в этом случае хочется
     * видеть причину, а не `Connection reset`. Внешний сервис проверки доступности здесь
     * не подходит: downforeveryoneorjustme.com рендерит вердикт на клиенте и API не отдаёт.
     */
    // Таймауты и раздельный rate limit выровнены с MultiManga: мёртвый CDN-редирект
    // висит на TLS/чтении, поэтому connect 8 с и read 10 с; картинки сайта живут на
    // *.imgschan.xyz, им можно чаще, чем HTML-страницам.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .rateLimit(6) { it.host.endsWith(IMAGE_HOST_SUFFIX) }
        .rateLimit(2)
        .addInterceptor { chain ->
            try {
                chain.proceed(chain.request())
            } catch (e: SiteUnavailableException) {
                throw e
            } catch (e: IOException) {
                // Отмену запроса приложением не подменяем на «сайт недоступен».
                if (e is InterruptedIOException && e !is SocketTimeoutException) throw e
                throw SiteUnavailableException(networkFailureText(e), e)
            }
        }
        // Network-интерсептор обрывает редирект на уже известный мёртвый хост, не дожидаясь
        // таймаута; заглушка внутри обёртки выше подменяет и HTTP-ошибки, и сетевые сбои.
        .addNetworkInterceptor(DeadRedirectInterceptor())
        .addInterceptor(PageImageFallbackInterceptor())

    /**
     * Сайт отдаёт список страниц пачкой URL, и часть из них потом не скачивается: 404,
     * 5xx или HTML-заглушка с кодом 200. Клиент видит только ответ картинки, поэтому
     * помечаем такие запросы — интерсептор подменит битый ответ изображением-заглушкой,
     * и глава скачается целиком.
     */
    override fun imageRequest(page: Page): Request = super.imageRequest(page)
        .newBuilder()
        .tag(PageImageMarker::class.java, PageImageMarker)
        .build()

    private fun networkFailureText(error: IOException): String {
        val host = URL(baseUrl).host
        return when (error) {
            is UnknownHostException -> "Не удалось найти адрес $host — проверьте подключение к интернету"
            is SocketTimeoutException -> "Сайт $host не ответил вовремя — попробуйте позже"
            is SocketException -> "Соединение с $host сброшено: похоже, сайт недоступен или блокируется"
            else -> "Сайт $host не отвечает: ${error.message ?: "сетевая ошибка"}"
        }
    }

    // Сетевые сбои не глотаем: пользователь должен увидеть причину, а не пустую карточку.
    private suspend fun <T> orNullOnBrokenPage(block: suspend () -> T): T? = try {
        block()
    } catch (e: SiteUnavailableException) {
        throw e
    } catch (e: IOException) {
        null
    }

    private fun String.isMysqlError() = contains("MySQL Error") || contains("Error Number: 1114")

    private fun String.isAccessDenied() = length < DENIED_PAGE_MAX_LENGTH && contains("404 not found")

    private fun String.isMaintenance() = contains("Технические работы", ignoreCase = true) || contains("technical maintenance", ignoreCase = true)

    private fun String.isBrokenPage() = length < BROKEN_PAGE_MAX_LENGTH || isMysqlError() || isMaintenance()

    private fun String.getHQThumbnail(): String {
        val isExHenManga = contains("/manganew_thumbs_blur/")
        return replace(manganewThumbsRegex, "showfull_retina/manga")
            // img4 и imgcover отдают 301 на мёртвый megaimg.imgschan.xyz: Suwayomi
            // качает обложки клиентом расширения и ждёт таймаут вместо картинки.
            .replace(coverRedirectRegex, "https://$COVER_HOST/")
            .replace(
                "_".plus(URL(baseUrl).host),
                "_hentaichan.ru",
            ) // domain-related replacing for very old mangas
            .plus(if (isExHenManga) "#" else "")
    }

    override fun popularMangaFromElement(element: Element): SManga {
        val manga = super.popularMangaFromElement(element)
        manga.thumbnail_url = element.selectFirst("img")?.imageUrl()?.getHQThumbnail()
        return manga
    }

    // Автор нужен для схлопывания серий: одноимённые работы разных авторов — не части одной.
    override fun searchMangaFromElement(element: Element): SManga {
        val manga = super.searchMangaFromElement(element)
        manga.author = element.select("div.manga_row3")
            .firstOrNull { it.selectFirst("div.item")?.text()?.contains("Автор") == true }
            ?.selectFirst(".item2")
            ?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return manga
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val result = super.getSearchMangaList(page, query, filters)
        return MangasPage(result.mangas.collapseSeries(), result.hasNextPage)
    }

    /**
     * Сайт заводит части серии отдельными записями, поэтому поиск по автору отдаёт
     * «Katakan - часть 1..9» вместо одной серии. Оставляем одну запись на серию —
     * с минимальным номером части; название приводим к базе, как в карточке.
     */
    private fun List<SManga>.collapseSeries(): List<SManga> {
        fun key(manga: SManga): String? {
            val base = ChapterTitles.parse(manga.title).base ?: return null
            return ChapterTitles.normalizeBase(base) + "\u0000" + (manga.author ?: "")
        }

        fun number(manga: SManga): Float = ChapterTitles.parse(manga.title).number ?: Float.MAX_VALUE

        val representatives = HashMap<String, SManga>()
        for (manga in this) {
            val series = key(manga) ?: continue
            val current = representatives[series]
            if (current == null || number(manga) < number(current)) {
                representatives[series] = manga
            }
        }

        return mapNotNull { manga ->
            val series = key(manga) ?: return@mapNotNull manga
            if (representatives[series] !== manga) return@mapNotNull null
            manga.title = ChapterTitles.parse(manga.title).base ?: manga.title
            manga
        }
    }

    // Раздел «популярное» на сайте отдаёт заглушку «Технические работы», поэтому в этом случае
    // показываем новинки: пустая вкладка хуже, чем список с другой сортировкой.
    override suspend fun getPopularManga(page: Int): MangasPage {
        val offset = 20 * (page - 1)
        val body = client.get("$baseUrl/mostfavorites?offset=$offset", headersBuilder().build(), ensureSuccess = false)
            .body
            .string()

        if (body.isBrokenPage() || body.isAccessDenied()) {
            return mangasPage("$baseUrl/manga/newest?offset=$offset")
        }

        return mangasPage(body.asJsoup(baseUrl))
    }

    private suspend fun mangasPage(url: String): MangasPage = mangasPage(fetchText(url).asJsoup(url))

    private fun mangasPage(document: Document): MangasPage {
        val mangas = document.select(popularMangaSelector()).map { popularMangaFromElement(it) }
        val hasNextPage = document.select(popularMangaNextPageSelector()).isNotEmpty()
        return MangasPage(mangas, hasNextPage)
    }

    override fun mangaDetailsParse(document: Document): SManga {
        val manga = SManga.create()
        manga.title = document.title().substringBefore(" »").trim()

        val rows = document.select("#info_wrap div.row, #info_wrap tr")
        manga.author = rows.firstOrNull { it.text().contains("Автор") }
            ?.selectFirst(".item2")
            ?.cleanText()

        // Метки «Тип» на странице больше нет: категория лежит значением в первой строке.
        val category = rows.firstOrNull { it.text().contains("Аниме/манга") }
            ?.text()
            ?.substringAfter("Аниме/манга")
            ?.cleanText()
        val tags = document.parseTags()
        manga.genre = (listOfNotNull(category) + tags)
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")

        manga.description = document.selectFirst("div#description")
            ?.wholeText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        manga.thumbnail_url = document.selectFirst("img#cover")?.imageUrl()?.getHQThumbnail()
        return manga
    }

    private fun String.cleanText() = replace("\uFEFF", "").replace("\u00A0", " ").trim()

    /**
     * `attr("abs:src")` у пустого `src` возвращает не пустую строку, а base URI страницы:
     * тогда обложкой становится адрес самой карточки, и хост качает HTML вместо картинки.
     * Поэтому сначала проверяем сырое значение, и только потом разворачиваем его в абсолютный URL.
     */
    private fun Element.imageUrl(): String? = attr("src")
        .takeIf { it.isNotBlank() }
        ?.let { absUrl("src").ifBlank { it } }

    private fun Element.cleanText() = text().cleanText()

    // В каждой строке тегов по три ссылки: «+» и «−» для поиска и сам тег последним.
    private fun Document.parseTags() = select(".sidetags li.sidetag a:last-child")
        .map { it.cleanText() }
        .filter { it.isNotEmpty() && it != "+" && it != "-" }

    /**
     * Путь записи на сайте. Поиск и читалка отдают ссылки на зеркало x17, а карточкам
     * и главам нужен относительный путь: `baseUrl + абсолютный URL` склеил бы два хоста.
     */
    private fun String.sitePath(): String? {
        val path = toHttpUrlOrNull()?.encodedPath ?: substringBefore('?').substringBefore('#')
        return path.takeIf { it.startsWith("/") }
    }

    private fun siteUrl(url: String): String = baseUrl + (url.sitePath() ?: url)

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val detailsPage = orNullOnBrokenPage { fetchText(siteUrl(manga.url)).asJsoup(baseUrl) }

        val details = detailsPage?.let { mangaDetailsParse(it) } ?: mangaDetailsFallback(manga)
        details.url = manga.url.sitePath() ?: manga.url

        // У части тайтлов сайт отдаёт карточку с пустым src у обложки, тогда берём первую
        // миниатюру со страницы чтения — она есть всегда, когда есть страницы.
        if (details.thumbnail_url.isNullOrBlank()) {
            details.thumbnail_url = coverFromReaderPage(manga.url)
        }

        val chapterList = fetchChapterList(details, detailsPage ?: Document(baseUrl), chapters)

        // Эталон поведения — MultiManga: у части серии в библиотеке хранится название
        // серии без «глава N», а имя главы — суффикс маркера. Маркер бывает только
        // в переводе в скобках — тогда чистим и скобочный хвост.
        val parsedTitle = ChapterTitles.parse(details.title)
        details.title = parsedTitle.base ?: ChapterTitles.baseOutsideParentheses(details.title) ?: details.title

        return SMangaUpdate(details, chapterList)
    }

    private suspend fun coverFromReaderPage(mangaUrl: String): String? {
        val path = mangaUrl.sitePath() ?: mangaUrl
        val url = baseUrl + path.replace("/manga/", "/online/")
        val body = orNullOnBrokenPage { fetchText(url) } ?: return null
        // Полноразмерная страница даёт читаемую обложку, миниатюра — только запасной вариант:
        // 100x140 в библиотеке выглядит мылом.
        val block = fullimgRegex.find(body)?.groupValues?.get(1)
            ?: thumbsRegex.find(body)?.groupValues?.get(1)
            ?: return null
        return imageUrlRegex.find(block.replace("\\/", "/"))?.value
    }

    // Карточка недоступна: /related/ тоже отключён, поэтому отдаём сохранённые поля.
    // Обложку при необходимости подставит читалка.
    private fun mangaDetailsFallback(manga: SManga): SManga = SManga.create().apply {
        url = manga.url
        title = manga.title
        thumbnail_url = manga.thumbnail_url
        genre = manga.genre
    }

    private suspend fun fetchChapterList(
        manga: SManga,
        mangaPage: Document,
        existing: List<SChapter>,
    ): List<SChapter> {
        // У «размытых» одиночных записей сайт помечает обложку `#`: частей у них нет.
        if (manga.thumbnail_url?.endsWith("#") == true) {
            return existing.ifEmpty { listOf(manga.singleChapter(mangaPage)) }
        }

        val mangaPath = manga.url.sitePath()
        val reader = mangaPath?.let { readerParts(it) }
        val current = reader?.firstOrNull { (chapter, _) -> chapter.url == mangaPath }
        // У сохранённой записи в заголовке уже может быть только база серии, поэтому
        // «свою» запись ищем в читалке: её название — самый свежий источник базы.
        val base = current?.let { ChapterTitles.parse(it.second).base }
            ?: ChapterTitles.parse(manga.title).base

        // Маркера нет: запись одиночная. Если читалка недоступна, не рискуем удалить
        // уже сохранённые главы — отдаём то, что лежит в библиотеке.
        if (base == null) {
            return existing.ifEmpty { listOf(manga.singleChapter(mangaPage, current?.second)) }
        }

        val series = ChapterTitles.normalizeBase(base)
        val parts = reader.orEmpty().filter { (_, title) -> titleMatchesSeries(title, series) }
        if (parts.isNotEmpty()) return assembleChapters(manga, mangaPage, current?.second, parts)

        // Читалка не отдала список: у существующей записи сохраняем главы (Suwayomi удаляет
        // всё, чего нет в ответе), у новой — пробуем поиск по базе названия.
        if (existing.isNotEmpty()) return existing
        val found = searchParts(base).filter { (_, title) -> titleMatchesSeries(title, series) }
        if (found.isEmpty()) return listOf(manga.singleChapter(mangaPage, current?.second))
        return assembleChapters(manga, mangaPage, current?.second, found)
    }

    private fun titleMatchesSeries(fullTitle: String, series: String): Boolean = ChapterTitles.parse(fullTitle).base?.let(ChapterTitles::normalizeBase) == series

    private fun assembleChapters(
        manga: SManga,
        mangaPage: Document,
        currentTitle: String?,
        parts: List<Pair<SChapter, String>>,
    ): List<SChapter> = (listOf(manga.singleChapter(mangaPage, currentTitle ?: manga.title)) + parts.map { it.first })
        .distinctBy { chapterId(it.url) }
        // Suwayomi назначает sourceOrder с конца списка: последняя глава получает 1
        // и показывается первой. Тот же порядок, что и у остальных источников, — от новой к старой.
        .sortedByDescending { it.chapter_number }

    // Вкладка «Все части» (/related/) на сайте отключена и отдаёт заглушку. Тот же список
    // рендерит читалка в select#related: один запрос и полный перечень частей серии.
    private suspend fun readerParts(mangaPath: String): List<Pair<SChapter, String>>? {
        if (!mangaPathRegex.containsMatchIn(mangaPath)) return null
        val url = baseUrl + mangaPath.replace("/manga/", "/online/")
        val document = try {
            fetchText(url).asJsoup(url)
        } catch (e: IOException) {
            return null
        }

        val options = document.select("select#related option")
        if (options.isEmpty()) return null
        return options.mapNotNull { option ->
            val value = option.attr("value").substringBefore('?').trim()
            val title = option.text().trim()
            if (title.isEmpty()) return@mapNotNull null
            val path = when {
                value.toHttpUrlOrNull() != null || value.startsWith("/") -> value.sitePath()
                else -> "/manga/$value".sitePath()
            }
            if (path == null || !mangaPathRegex.matches(path)) return@mapNotNull null

            val chapter = SChapter.create()
            chapter.url = path
            val parts = ChapterTitles.parse(title)
            chapter.name = parts.label ?: title
            chapter.chapter_number = parts.number ?: -1F
            chapter to title
        }
    }

    // Запасной путь: поиск DLE по базе названия ищет части серии, пока читалка недоступна.
    // Индекс поиска может отставать, а выдача ограничена 200 результатами — для новой
    // записи это лучше одной главы, для существующей главы не трогаем.
    private suspend fun searchParts(base: String): List<Pair<SChapter, String>> {
        val parts = mutableListOf<Pair<SChapter, String>>()
        for (page in 1..CHAPTER_SEARCH_MAX_PAGES) {
            val document = searchDocument(page, base) ?: break
            document.select(searchMangaSelector()).forEach { element ->
                val title = element.attr("title").ifBlank {
                    element.selectFirst("h2 a")?.text().orEmpty()
                }.trim()
                val path = element.selectFirst("h2 a")?.attr("abs:href")?.sitePath()
                if (title.isEmpty() || path == null || !mangaPathRegex.matches(path)) return@forEach

                val chapter = SChapter.create()
                chapter.url = path
                val partsOfTitle = ChapterTitles.parse(title)
                chapter.name = partsOfTitle.label ?: title
                chapter.chapter_number = partsOfTitle.number ?: -1F
                parts += chapter to title
            }
            if (document.selectFirst(SEARCH_NEXT) == null) break
        }
        return parts
    }

    private suspend fun searchDocument(page: Int, base: String): Document? = try {
        val url = searchMangaUrl(page, base, FilterList())
        fetchText(url).asJsoup(url)
    } catch (e: IOException) {
        null
    }

    private fun SManga.singleChapter(page: Document? = null, title: String? = null): SChapter {
        val chapter = SChapter.create()
        chapter.url = url.sitePath() ?: url
        val parts = ChapterTitles.parse(title ?: this.title)
        chapter.name = parts.label ?: "Chapter"
        chapter.chapter_number = parts.number ?: 1F
        chapter.date_upload = page?.let { chapterDate(it) } ?: 0L
        return chapter
    }

    private fun chapterId(url: String): String = mangaPathRegex.find(url)?.groupValues?.get(1) ?: url

    private fun chapterDate(document: Document): Long = document.selectFirst("time[datetime]")
        ?.attr("datetime")
        ?.trim()
        ?.let { DATE_FORMAT.tryParseDateTime(it) }
        ?: 0L

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val path = chapter.url.sitePath() ?: chapter.url
        val url = baseUrl + if (path.contains("/manga/")) {
            path.replace("/manga/", "/online/")
        } else {
            path
        }
        return pageListParse(fetchText(url))
    }

    override fun pageListParse(html: String): List<Page> {
        val block = fullimgRegex.find(html)?.groupValues?.get(1)
            ?: throw IOException("Не удалось найти список страниц")
        val urls = urlRegex.findAll(block.replace("\\/", "/"))
            .map { it.value }
            .filter { it.isNotBlank() }
            .toList()

        if (urls.isEmpty()) throw IOException("Список страниц пуст")
        return urls.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        OrderBy(),
        GenreList(getGenreList()),
    )

    companion object {
        private const val RETRIES = 3
        private const val RETRY_DELAY_MS = 700L
        private const val BROKEN_PAGE_MAX_LENGTH = 2000
        private const val DENIED_PAGE_MAX_LENGTH = 200

        private const val IMAGE_HOST_SUFFIX = "imgschan.xyz"
        private const val COVER_HOST = "img.imgschan.xyz"
        private const val SEARCH_NEXT = "a#nextlink"
        private const val CHAPTER_SEARCH_MAX_PAGES = 5

        private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val manganewThumbsRegex = "(?<=/)manganew_thumbs\\w*?(?=/)".toRegex(RegexOption.IGNORE_CASE)
        private val mangaPathRegex = """/manga/(\d+)-[^/]+\.html""".toRegex()
        private val coverRedirectRegex = """^https?://(?:img4|imgcover)\.imgschan\.xyz/(?=showfull_retina/)""".toRegex()
        private val fullimgRegex = """["']?fullimg["']?\s*[:=]\s*\[([^]]*)]""".toRegex()
        private val thumbsRegex = """["']?thumbs["']?\s*[:=]\s*\[([^]]*)]""".toRegex()
        private val urlRegex = """https?://[^'"\s\\]+""".toRegex()
        private val imageUrlRegex = """https?://[^'"\s\\]+\.(?:jpe?g|png|webp|gif)""".toRegex(RegexOption.IGNORE_CASE)
    }
}

/** Сайт недоступен целиком: сеть, DNS, таймаут или сброс соединения. */
class SiteUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)
