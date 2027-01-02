package eu.kanade.tachiyomi.extension.id.fajar

import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Instant

// Klien per situs, ditulis sendiri dari fakta endpoint/selector hasil probe
// live 2 Jan 2027. Satu klien gagal tidak menggagalkan gabungan: orkestrasi
// di Fajar.kt menangkap error per situs.

interface KlienSitus {
    val kode: SitusKode
    fun base(): String
    suspend fun browse(page: Int, filter: FilterGabung): HasilKartu
    suspend fun detail(ref: String): DetailSitus
    suspend fun chapters(ref: String): List<ChapterSitus>
    suspend fun reader(refChapter: String): List<String> // URL gambar berurutan
    fun urlWeb(ref: String): String = base() + ref
}

internal fun statusDariTeks(teks: String?): Int = when {
    teks == null -> StatusKomik.UNKNOWN
    teks.contains("tamat", true) || teks.contains("completed", true) ||
        teks.contains("finished", true) || teks.contains("end", true) -> StatusKomik.COMPLETED
    teks.contains("hiatus", true) -> StatusKomik.ON_HIATUS
    teks.contains("ongoing", true) || teks.contains("berlanjut", true) ||
        teks.contains("berjalan", true) || teks.contains("publishing", true) -> StatusKomik.ONGOING
    else -> StatusKomik.UNKNOWN
}

internal fun parseTanggal(teks: String?): Long {
    val t = teks?.trim().orEmpty()
    if (t.isEmpty()) return 0L
    Instant.tryParse(t)?.let { return it }
    val pola = listOf("d MMMM yyyy", "MMMM d, yyyy", "d MMM yyyy", "yyyy-MM-dd")
    for (locale in listOf(Locale.forLanguageTag("id"), Locale.ENGLISH)) {
        for (p in pola) {
            runCatching {
                return SimpleDateFormat(p, locale).parse(t)?.time ?: 0L
            }
        }
    }
    return 0L
}

// ------------------------------------------------------------------ MwLand

class MwLandClient(
    private val client: OkHttpClient,
    private val headers: () -> Headers,
    private val baseProvider: () -> String,
) : KlienSitus {
    override val kode = SitusKode.MW
    override fun base(): String = baseProvider()

    private suspend fun dokumen(url: HttpUrl): Document = client.get(url, headers(), Fetch.DOCUMENT).asJsoup()

    override suspend fun browse(page: Int, filter: FilterGabung): HasilKartu {
        if (filter.query.isNotBlank()) {
            // /cari hanya menghormati tipe (satu nilai). Status/jenis/chapter
            // disaring client-side dari kartu list; genre sudah membuat
            // MwLand absen di situsIkut().
            if (page > 1) return HasilKartu(emptyList(), false)
            val url = "${base()}/cari".toHttpUrl().newBuilder()
                .addQueryParameter("q", filter.query)
                .addQueryParameter("tampil", "list")
                .apply {
                    if (filter.jenis.size == 1) addQueryParameter("tipe", filter.jenis.first())
                }
                .build()
            var kartu = parseKartu(dokumen(url))
            kartu = saringClient(kartu, filter)
            return HasilKartu(kartu, false)
        }
        val path = if (page > 1) "${base()}/jelajah/page/$page" else "${base()}/jelajah"
        val url = path.toHttpUrl().newBuilder()
            .addQueryParameter("tampil", "list")
            .apply {
                if (filter.jenis.isNotEmpty()) {
                    addQueryParameter("tipe", filter.jenis.sorted().joinToString(","))
                }
                when (filter.status) {
                    StatusFilterGabung.ONGOING -> addQueryParameter("status", "ongoing")
                    StatusFilterGabung.TAMAT -> addQueryParameter("status", "tamat")
                    // status=hiatus diabaikan server (terverifikasi live);
                    // hiatus disaring client-side dari status kartu.
                    else -> Unit
                }
                if (filter.genre.isNotEmpty()) {
                    addQueryParameter("genre", filter.genre.mapNotNull { it.mwSlug }.joinToString(","))
                }
                when (filter.sort) {
                    SortGabung.POPULER, SortGabung.CHAPTER -> addQueryParameter("urut", "populer")
                    SortGabung.RATING -> addQueryParameter("urut", "rating")
                    SortGabung.AZ -> addQueryParameter("urut", "az")
                    SortGabung.TERBARU -> Unit
                }
            }
            .build()
        val doc = dokumen(url)
        var kartu = parseKartu(doc)
        if (filter.status == StatusFilterGabung.HIATUS) {
            kartu = kartu.filter { it.status == StatusKomik.ON_HIATUS }
        }
        val hasNext = doc.select("a[href]").any { it.attr("href").contains("/page/${page + 1}") }
        return HasilKartu(kartu, hasNext)
    }

    private fun saringClient(kartu: List<Kartu>, filter: FilterGabung): List<Kartu> {
        var hasil = kartu
        if (filter.jenis.isNotEmpty()) {
            hasil = hasil.filter { it.jenis == null || it.jenis in filter.jenis }
        }
        when (filter.status) {
            StatusFilterGabung.ONGOING -> hasil = hasil.filter { it.status == StatusKomik.ONGOING }
            StatusFilterGabung.TAMAT -> hasil = hasil.filter { it.status == StatusKomik.COMPLETED }
            StatusFilterGabung.HIATUS -> hasil = hasil.filter { it.status == StatusKomik.ON_HIATUS }
            StatusFilterGabung.SEMUA -> Unit
        }
        return hasil
    }

    internal fun parseKartu(document: Document): List<Kartu> = document
        .select("a.bm-card[href^=/komik/], a.bm-row[href^=/komik/]")
        .mapNotNull { a ->
            val href = a.attr("href")
            val img = a.selectFirst("img")
            val judul = a.selectFirst(".bm-card__title, .bm-row__title")?.text()?.trim()
                ?: img?.attr("alt")?.removePrefix("Sampul ")?.trim()
                ?: return@mapNotNull null
            if (judul.isBlank()) return@mapNotNull null
            val teks = a.text()
            val meta = Regex(
                "(?i)\\b(Manhwa|Manga|Manhua)\\b\\s*·\\s*(Ongoing|Tamat|Hiatus)\\b(?:\\s*·\\s*Ch\\.?\\s*([\\d.]+))?",
            ).find(teks)
            val chSaja = Regex("(?i)Ch\\.?\\s*([\\d.]+)").find(teks)
            Kartu(
                situs = kode,
                ref = href,
                judul = judul,
                thumbnail = img?.let {
                    it.absUrl("src").ifBlank { it.absUrl("data-src") }.ifBlank { null }
                },
                jenis = meta?.groupValues?.get(1)?.lowercase(),
                status = meta?.groupValues?.get(2)?.let { statusDariTeks(it) },
                chapterTerakhir = (
                    meta?.groupValues?.get(3)?.takeIf { it.isNotEmpty() }
                        ?: chSaja?.groupValues?.get(1)
                    )?.toDoubleOrNull(),
            )
        }
        .distinctBy { it.ref }
        .mapIndexed { i, k -> k.copy(peringkat = i) }

    override suspend fun detail(ref: String): DetailSitus {
        val document = dokumen("${base()}$ref".toHttpUrl())
        val info = document.select("dl dt").associate { dt ->
            dt.text().trim() to (dt.nextElementSibling()?.text()?.trim().orEmpty())
        }
        val alt = info.entries
            .filter { (k, _) -> k.contains("alternatif", true) || k.contains("original", true) }
            .flatMap { it.value.split(',', '|', '/') }
            .map { it.trim() }.filter { it.isNotEmpty() }
        val genre = info["Genre"]?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return DetailSitus(
            situs = kode,
            ref = ref,
            judul = document.selectFirst("h1")?.text()?.trim().orEmpty(),
            thumbnail = document.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.isNotBlank() },
            author = info["Cerita oleh"]?.takeIf { it.isNotBlank() },
            deskripsi = deskripsi(document),
            genre = genre,
            status = statusDariTeks(info["Status cerita"]),
            jenis = info["Jenis"]?.lowercase()?.takeIf { it.isNotBlank() },
            altJudul = alt,
        )
    }

    private fun deskripsi(document: Document): String {
        val meta = document.selectFirst("meta[name=description]")?.attr("content").orEmpty()
        val dariMeta = meta.substringAfter("Sinopsis:", "").trim()
        if (dariMeta.isNotEmpty()) return dariMeta
        val faq = document.select("h3, h4")
            .firstOrNull { it.text().contains("inti cerita", true) }
            ?.nextElementSibling()?.text()?.trim().orEmpty()
        return faq.removePrefix("Sinopsis:").trim().ifEmpty { meta }
    }

    override suspend fun chapters(ref: String): List<ChapterSitus> {
        val idSlug = ref.removePrefix("/komik/")
        val slug = idSlug.replace(Regex("^\\d+-"), "")
        val url = "${base()}/api/komik/$slug/chapters".toHttpUrl()
        val apiHeaders = headers().newBuilder().add("Accept", "application/json").build()
        val dto = client.get(url, apiHeaders, Fetch.XHR).parseAs<FajarChaptersDto>()
        return dto.chapters.mapNotNull { entry ->
            val nomorTeks = entry.getOrNull(1)?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val nomor = nomorTeks.toDoubleOrNull() ?: return@mapNotNull null
            ChapterSitus(
                situs = kode,
                ref = "/baca/$idSlug/chapter-$nomorTeks",
                nomor = nomor,
                nama = "Chapter $nomorTeks",
                tanggal = entry.getOrNull(2)?.jsonPrimitive?.contentOrNull
                    ?.let { Instant.tryParse(it) } ?: 0L,
            )
        }
    }

    override suspend fun reader(refChapter: String): List<String> {
        val document = dokumen("${base()}$refChapter".toHttpUrl())
        val gambar = saringGambarReader(
            document.select(".bm-reader__pages img").mapNotNull { img ->
                img.absUrl("src").ifBlank { img.absUrl("data-src") }.ifBlank { null }
            },
        )
        if (gambar.isEmpty() && document.body().text().contains("Gabung VIP untuk membaca")) {
            throw Exception("Chapter ini terkunci VIP di MwLand")
        }
        if (gambar.isEmpty()) throw Exception("Gambar chapter tidak ditemukan di MwLand")
        return gambar
    }
}

// ------------------------------------------------------- MangaThemesia x2

class ThemesiaClient(
    override val kode: SitusKode,
    private val client: OkHttpClient,
    private val headers: () -> Headers,
    private val baseProvider: () -> String,
) : KlienSitus {
    override fun base(): String = baseProvider()

    private suspend fun dokumen(url: HttpUrl): Document = client.get(url, headers(), Fetch.DOCUMENT).asJsoup()

    override suspend fun browse(page: Int, filter: FilterGabung): HasilKartu {
        // type= hanya menerima satu nilai (multi koma = 0 hasil, terverifikasi
        // live di Mangasusu); jenis multi jadi satu request per jenis.
        val jenisList = filter.jenis.sorted().ifEmpty { listOf("") }
        if (jenisList.size == 1) return browseSatu(page, filter, jenisList.first())
        return coroutineScope {
            val hasil = jenisList.map { jenis ->
                async { runCatching { browseSatu(page, filter, jenis) }.getOrNull() }
            }.mapNotNull { it.await() }
            if (hasil.isEmpty()) throw Exception("${kode.nama} tidak menjawab")
            val kartu = hasil.flatMap { it.kartu }
                .distinctBy { it.ref }
                .mapIndexed { i, k -> k.copy(peringkat = i) }
            HasilKartu(kartu, hasil.any { it.hasNext })
        }
    }

    private suspend fun browseSatu(page: Int, filter: FilterGabung, jenis: String): HasilKartu {
        val genreIds = filter.genre.mapNotNull {
            if (kode == SitusKode.KD) it.kdId else it.msId
        }
        val url = "${base()}/komik/".toHttpUrl().newBuilder()
            .addQueryParameter("title", filter.query)
            .addQueryParameter("page", page.toString())
            .apply {
                when (filter.status) {
                    StatusFilterGabung.ONGOING -> addQueryParameter("status", "ongoing")
                    StatusFilterGabung.TAMAT -> addQueryParameter("status", "completed")
                    StatusFilterGabung.HIATUS -> addQueryParameter("status", "hiatus")
                    StatusFilterGabung.SEMUA -> addQueryParameter("status", "")
                }
                addQueryParameter("type", jenis)
                addQueryParameter(
                    "order",
                    when (filter.sort) {
                        SortGabung.TERBARU -> "update"
                        // Tema ini tidak punya urut rating; populer jadi proksi
                        // dan peringkat gabungan dihitung rank fusion.
                        SortGabung.POPULER, SortGabung.RATING, SortGabung.CHAPTER -> "popular"
                        SortGabung.AZ -> "title"
                    },
                )
                genreIds.forEach { addQueryParameter("genre[]", it) }
            }
            .build()
        val doc = dokumen(url)
        val kartu = parseKartu(doc)
        val hasNext = doc.select("a[href]").any { a ->
            val href = a.attr("href")
            val p = Regex("[?&]page=(\\d+)").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("/page/(\\d+)/").find(href)?.groupValues?.get(1)?.toIntOrNull()
            p != null && p > page
        }
        return HasilKartu(kartu, hasNext)
    }

    internal fun parseKartu(document: Document): List<Kartu> = document
        .select(".bsx > a[href], .utao .uta .imgu > a[href]")
        .mapNotNull { a ->
            val href = a.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            val ref = href.encodedPath
            if (!ref.startsWith("/komik/") || ref == "/komik/" || ref.contains("/page/")) {
                return@mapNotNull null
            }
            val judul = a.attr("title").trim()
                .ifBlank { a.selectFirst(".tt")?.text()?.trim().orEmpty() }
            if (judul.isBlank()) return@mapNotNull null
            val img = a.selectFirst("img")
            val epxs = a.selectFirst(".epxs")?.text().orEmpty()
            val chapter = Regex("(?i)chapter\\s*([\\d.]+)").find(epxs)?.groupValues?.get(1)
                ?.toDoubleOrNull()
            val tipeSpan = a.selectFirst("span.type")?.className().orEmpty()
            val jenis = listOf("manhwa", "manga", "manhua")
                .firstOrNull { tipeSpan.contains(it, true) }
            val selesai = a.text().contains("COMPLETED", true) || epxs.contains("End", true)
            Kartu(
                situs = kode,
                ref = ref,
                judul = judul,
                thumbnail = img?.let {
                    it.absUrl("src").ifBlank { it.absUrl("data-src") }.ifBlank { null }
                },
                jenis = jenis,
                status = if (selesai) StatusKomik.COMPLETED else null,
                chapterTerakhir = chapter,
                rating = a.selectFirst(".numscore")?.text()?.trim()?.toDoubleOrNull(),
            )
        }
        .distinctBy { it.ref }
        .mapIndexed { i, k -> k.copy(peringkat = i) }

    override suspend fun detail(ref: String): DetailSitus {
        val document = dokumen("${base()}$ref".toHttpUrl())
        val info = document.select("table.infotable tr").mapNotNull { tr ->
            val td = tr.select("td")
            if (td.size >= 2) td[0].text().trim() to td[1].text().trim() else null
        }.toMap()
        val alt = (info["Alternative"] ?: info["Judul Alternatif"]).orEmpty()
            .split(',', '|').map { it.trim() }.filter { it.isNotEmpty() } +
            listOfNotNull(document.selectFirst(".seriestualt")?.text()?.trim()?.takeIf { it.isNotEmpty() })
        return DetailSitus(
            situs = kode,
            ref = ref,
            judul = document.selectFirst(".entry-title")?.text()?.trim().orEmpty(),
            thumbnail = document.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: document.selectFirst(".thumb img")?.absUrl("src")?.ifBlank { null },
            author = info["Author"]?.takeIf { it.isNotBlank() },
            deskripsi = document.selectFirst(".entry-content, .info-desc, .desc")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() },
            genre = document.select(".seriestugenre a, .mgen a, .gnr a")
                .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct(),
            status = statusDariTeks(info["Status"]),
            jenis = info["Type"]?.lowercase()?.takeIf { it.isNotBlank() },
            altJudul = alt.distinct(),
        )
    }

    override suspend fun chapters(ref: String): List<ChapterSitus> {
        val document = dokumen("${base()}$ref".toHttpUrl())
        return document.select("#chapterlist li, .bxcl li, .cl li").mapNotNull { li ->
            val a = li.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            val nama = li.selectFirst(".chapternum")?.text()?.trim()
                .orEmpty().ifBlank { a.text().trim() }
            val nomor = Regex("(?i)chapter[-\\s]*([\\d]+(?:\\.[\\d]+)?)").find(href.encodedPath)
                ?.groupValues?.get(1)?.toDoubleOrNull()
                ?: Regex("(?i)chapter\\s*([\\d]+(?:\\.[\\d]+)?)").find(nama)
                    ?.groupValues?.get(1)?.toDoubleOrNull()
                ?: return@mapNotNull null // entri anomali tanpa nomor dilewati
            ChapterSitus(
                situs = kode,
                ref = href.encodedPath,
                nomor = nomor,
                nama = nama.ifBlank { "Chapter ${formatNomor(nomor)}" },
                tanggal = parseTanggal(li.selectFirst(".chapterdate")?.text()),
            )
        }.distinctBy { it.ref }
    }

    override suspend fun reader(refChapter: String): List<String> {
        val document = dokumen("${base()}$refChapter".toHttpUrl())
        // #readerarea juga memuat ikon readerarea.svg, tracker histats, dan
        // banner iklan (cdnfgo.xyz); saring non-halaman, tapi jangan buang
        // host iklan bila itu satu-satunya gambar (chapter lama).
        val gambar = saringGambarReader(
            document.select("#readerarea img").mapNotNull { img ->
                listOf("src", "data-src", "data-lazy-src")
                    .firstNotNullOfOrNull { attr -> img.absUrl(attr).ifBlank { null } }
            }.filter { !it.contains("logo", true) },
        )
        if (gambar.isNotEmpty()) return gambar
        // Cadangan: daftar gambar JSON di script ts_reader.run({...}).
        val script = document.select("script").map { it.data() }
            .firstOrNull { it.contains("ts_reader") }.orEmpty()
        val dariScript = Regex("\"images\"\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL)
            .find(script)?.groupValues?.get(1)
            ?.let { arr ->
                Regex("\"([^\"]+)\"").findAll(arr)
                    .map { it.groupValues[1].replace("\\/", "/") }
                    .filter { it.startsWith("http") }
                    .toList()
            }.orEmpty()
        val bersih = saringGambarReader(dariScript)
        if (bersih.isEmpty()) throw Exception("Gambar chapter tidak ditemukan di ${kode.nama}")
        return bersih
    }
}
