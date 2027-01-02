package eu.kanade.tachiyomi.extension.id.fajar

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.call
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

// Fajar: satu sumber gabungan MwLand + Komikdewasa + Mangasusu + Doujindesu.
// Nama/lang/baseUrl/source ID tidak berubah dari v1.6.1; entri library lama
// /komik/<id-slug> (MwLand) tetap sah, entri baru memakai /gabung/v1/...
@Source
abstract class Fajar :
    KeiSource(),
    ConfigurableSource {
    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .rateLimit(3) { it.host.endsWith("mwland.my") }
        .rateLimit(2) { it.host.startsWith("komikdewasa.") }
        .rateLimit(2) { it.host.endsWith("mangasusuku.com") }
        .rateLimit(3) { it.host.endsWith("desu.xxx") }
        .rateLimit(10)

    private val docHeaders: Headers
        get() = headersBuilder()
            .removeAll("User-Agent")
            .add("User-Agent", USER_AGENT)
            .build()

    // ------------------------------------------------------------- domain

    private fun normalizeBase(raw: String?): String? {
        val trimmed = raw?.trim()?.trimEnd('/') ?: return null
        if (trimmed.isBlank()) return null
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    private fun baseSitus(kode: SitusKode): String = when (kode) {
        SitusKode.MW -> normalizeBase(preferences.getString(PREF_DOMAIN, "")) ?: baseUrl
        SitusKode.KD -> normalizeBase(preferences.getString(PREF_DOMAIN_KD, ""))
            ?: "https://komikdewasa.mom"
        SitusKode.MS -> normalizeBase(preferences.getString(PREF_DOMAIN_MS, ""))
            ?: "https://mangasusuku.com"
        SitusKode.DJ -> normalizeBase(preferences.getString(PREF_DOMAIN_DJ, ""))
            ?: "https://doujin.desu.xxx"
    }

    private val klien: Map<SitusKode, KlienSitus> by lazy {
        mapOf(
            SitusKode.MW to MwLandClient(client, { docHeaders }) { baseSitus(SitusKode.MW) },
            SitusKode.KD to ThemesiaClient(SitusKode.KD, client, { docHeaders }) {
                baseSitus(SitusKode.KD)
            },
            SitusKode.MS to ThemesiaClient(SitusKode.MS, client, { docHeaders }) {
                baseSitus(SitusKode.MS)
            },
            SitusKode.DJ to DoujinClient(client, { docHeaders }) { baseSitus(SitusKode.DJ) },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        fun tambah(key: String, title: String, summary: String) {
            EditTextPreference(screen.context).apply {
                this.key = key
                this.title = title
                this.summary = summary
                setDefaultValue("")
            }.also(screen::addPreference)
        }
        tambah(PREF_DOMAIN, "Domain MwLand (override)", "Kosongkan untuk otomatis.")
        tambah(
            PREF_DOMAIN_KD,
            "Domain Komikdewasa (override)",
            "Kosongkan untuk otomatis (komikdewasa.mom; .art sering kena Cloudflare).",
        )
        tambah(PREF_DOMAIN_MS, "Domain Mangasusu (override)", "Kosongkan untuk otomatis.")
        tambah(PREF_DOMAIN_DJ, "Domain Doujindesu (override)", "Kosongkan untuk otomatis.")
    }

    // ------------------------------------------------------------- browse

    // Anti dobel antar-halaman Mihon per sesi pencarian (hilang saat proses
    // Mihon mati; dobel bisa muncul lagi sesudah itu, diterima sadar).
    private val seenPerPencarian = ConcurrentHashMap<String, MutableSet<String>>()

    private fun seenUntuk(filter: FilterGabung): MutableSet<String> {
        if (seenPerPencarian.size > 20) seenPerPencarian.clear()
        val kunci = listOf(
            filter.query,
            filter.sort,
            filter.status,
            filter.jenis.sorted().joinToString(","),
            filter.genre.joinToString(",") { it.nama },
            filter.chapterMin,
        ).joinToString("|")
        return seenPerPencarian.getOrPut(kunci) {
            java.util.Collections.synchronizedSet(mutableSetOf())
        }
    }

    override suspend fun getPopularManga(page: Int): MangasPage = browseGabung(page, FilterGabung(sort = SortGabung.POPULER))

    override suspend fun getLatestUpdates(page: Int): MangasPage = browseGabung(page, FilterGabung(sort = SortGabung.TERBARU))

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage = browseGabung(page, filters.keFilterGabung(query))

    override fun getFilterList(data: JsonElement?): FilterList = filterListFajar()

    private suspend fun browseGabung(page: Int, filter: FilterGabung): MangasPage {
        val ikut = SitusKode.entries.filter { situsIkut(it, filter) }
        if (ikut.isEmpty()) return MangasPage(emptyList(), false)
        val seen = seenUntuk(filter)
        if (page == 1) seen.clear()

        var halamanSitus = page
        var putaran = 0
        var entri: List<EntriGabung> = emptyList()
        var hasNext = false
        var adaYangBerhasil = false
        // Pengisian terbatas: halaman menyusut karena dedupe/filter chapter
        // minimum -> ambil halaman situs berikutnya, maksimum 3 putaran.
        while (putaran < 3) {
            putaran++
            val hasil = supervisorScope {
                ikut.map { kode ->
                    async {
                        kode to runCatching {
                            withTimeoutOrNull(TIMEOUT_MS) {
                                klien.getValue(kode).browse(halamanSitus, filter)
                            } ?: throw Exception("timeout")
                        }
                    }
                }.map { it.await() }
            }
            val sukses = hasil.mapNotNull { (kode, r) ->
                r.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                r.getOrNull()?.let { kode to it }
            }
            if (sukses.isNotEmpty()) adaYangBerhasil = true
            hasNext = sukses.any { it.second.hasNext }
            val baru = saringChapterMin(
                gabungKartu(sukses.map { it.second.kartu }, filter.sort, seen),
                filter.chapterMin,
            )
            entri = entri + baru
            if (entri.size >= 12 || !hasNext) break
            halamanSitus++
        }
        if (!adaYangBerhasil) {
            throw Exception("Semua situs gabungan tidak menjawab (MwLand/Komikdewasa/Mangasusu/Doujindesu)")
        }
        val mangas = entri.map { e ->
            SManga.create().apply {
                url = urlEntriGabung(e.kartu)
                title = e.utama.judul
                thumbnail_url = e.kartu.firstNotNullOfOrNull { it.thumbnail }
            }
        }
        return MangasPage(mangas, hasNext)
    }

    // ------------------------------------------------------------- detail

    private fun refsDariUrl(url: String): List<RefSitus> = when {
        url.startsWith("/gabung/v1/") -> parseUrlEntri(url).orEmpty()
        url.startsWith("/komik/") -> listOf(RefSitus(SitusKode.MW, url)) // legacy
        else -> emptyList()
    }

    override fun getMangaUrl(manga: SManga): String {
        val refs = refsDariUrl(manga.url)
        val utama = refs.firstOrNull() ?: return baseSitus(SitusKode.MW) + manga.url
        return klien.getValue(utama.situs).urlWeb(utama.ref)
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val gabung = parseUrlChapter(chapter.url)
        if (gabung != null) {
            val ref = gabung.second.first()
            return when (ref.situs) {
                SitusKode.DJ -> "${baseSitus(SitusKode.DJ)}/reader/${ref.ref}"
                else -> klien.getValue(ref.situs).urlWeb(ref.ref)
            }
        }
        return baseSitus(SitusKode.MW) + chapter.url // legacy /baca/...
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val (kode, ref) = when {
            url.host.endsWith("mwland.my") && url.pathSegments.firstOrNull() == "komik" ->
                SitusKode.MW to url.encodedPath
            url.host.startsWith("komikdewasa.") && url.pathSegments.firstOrNull() == "komik" ->
                SitusKode.KD to url.encodedPath
            url.host.endsWith("mangasusuku.com") && url.pathSegments.firstOrNull() == "komik" ->
                SitusKode.MS to url.encodedPath
            url.host.endsWith("desu.xxx") && url.pathSegments.firstOrNull() == "manga" ->
                SitusKode.DJ to url.encodedPath
            else -> return null
        }
        val manga = SManga.create().apply {
            this.url = urlEntriGabung(listOf(Kartu(kode, ref, "")))
        }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val refs = refsDariUrl(manga.url)
        if (refs.isEmpty()) throw Exception("URL entri tidak dikenal: ${manga.url}")

        // Detail semua ref paralel; satu situs down tidak menggagalkan entri.
        val detailPerRef = supervisorScope {
            refs.map { ref ->
                async {
                    ref to runCatching {
                        withTimeoutOrNull(TIMEOUT_MS) {
                            klien.getValue(ref.situs).detail(ref.ref)
                        } ?: throw Exception("timeout")
                    }
                }
            }.map { it.await() }
        }
        val details = detailPerRef.mapNotNull { it.second.getOrNull() }
        if (details.isEmpty() && fetchDetails) {
            throw Exception("Detail tidak bisa dimuat dari situs mana pun")
        }

        // Entri legacy/satu-ref: cari judul + judul alternatif ke situs lain
        // untuk memperkaya chapter/metadata kali ini; URL entri tidak berubah.
        var refsLengkap = refs
        if (refs.size == 1 && details.isNotEmpty()) {
            refsLengkap = refs + cariRefLain(details.first(), refs.first().situs)
        }

        val chapterPerSitus = if (fetchChapters) {
            supervisorScope {
                refsLengkap.map { ref ->
                    async {
                        runCatching {
                            withTimeoutOrNull(TIMEOUT_MS) {
                                klien.getValue(ref.situs).chapters(ref.ref)
                            } ?: throw Exception("timeout")
                        }.getOrNull().orEmpty()
                    }
                }.map { it.await() }
            }
        } else {
            emptyList()
        }
        val chapterGabung = gabungChapter(chapterPerSitus)

        val hasilManga = if (fetchDetails && details.isNotEmpty()) {
            gabungDetail(manga, details, refsLengkap, chapterGabung)
        } else {
            manga
        }
        val hasilChapter = if (fetchChapters) {
            val selesai = hasilManga.status == SManga.COMPLETED
            val maks = chapterGabung.maxOfOrNull { it.nomor }
            chapterGabung.map { ch ->
                SChapter.create().apply {
                    url = urlChapterGabung(ch)
                    name = "Chapter ${formatNomor(ch.nomor)}" +
                        if (selesai && ch.nomor == maks) " END" else ""
                    chapter_number = ch.nomor.toFloat()
                    date_upload = ch.refs.maxOfOrNull { it.tanggal } ?: 0L
                    scanlator = ch.utama.situs.nama
                }
            }
        } else {
            chapters
        }
        return SMangaUpdate(hasilManga, hasilChapter)
    }

    // Cari seri yang sama di situs lain (maks 1 pencarian per situs lain).
    private suspend fun cariRefLain(detail: DetailSitus, asal: SitusKode): List<RefSitus> {
        val kartuAsal = Kartu(
            situs = asal,
            ref = detail.ref,
            judul = detail.judul,
            jenis = detail.jenis,
            status = detail.status,
            altJudul = detail.altJudul,
        )
        val judulCari = listOf(detail.judul) + detail.altJudul
        return supervisorScope {
            SitusKode.entries.filter { it != asal }.map { kode ->
                async {
                    // Doujindesu search mencakup judul alternatif server-side;
                    // situs lain dicoba judul utama dulu, lalu alternatif
                    // pertama bila belum ketemu.
                    var ketemu: Kartu? = null
                    for (judul in judulCari.take(2)) {
                        if (judul.isBlank()) continue
                        val hasil = runCatching {
                            withTimeoutOrNull(TIMEOUT_MS) {
                                klien.getValue(kode).browse(
                                    1,
                                    FilterGabung(query = judul),
                                )
                            }
                        }.getOrNull() ?: continue
                        val kandidat = hasil.kartu.filter { kartuCocok(kartuAsal, it) }
                        // Ambigu di situs yang sama = tidak diambil.
                        if (kandidat.size == 1) {
                            ketemu = kandidat.first()
                            break
                        }
                        if (kandidat.size > 1) break
                    }
                    ketemu?.let { RefSitus(it.situs, it.ref) }
                }
            }.mapNotNull { it.await() }
        }
    }

    private fun gabungDetail(
        manga: SManga,
        details: List<DetailSitus>,
        refs: List<RefSitus>,
        chapterGabung: List<ChapterGabung>,
    ): SManga {
        val urut = details.sortedBy { it.situs.ordinal }
        val utama = urut.first()
        val alt = urut.flatMap { it.altJudul }.distinct()
            .filter { !it.equals(utama.judul, true) }
        val genre = urut.flatMap { it.genre }.distinctBy { it.lowercase() }
        val jenis = urut.firstNotNullOfOrNull { it.jenis }
        // Completed hanya bila ada situs Completed yang chapter-nya mencapai
        // maksimum gabungan; selain itu mayoritas status yang diketahui.
        val maksGabung = chapterGabung.maxOfOrNull { it.nomor }
        val status = when {
            urut.any { it.status == StatusKomik.COMPLETED } &&
                (
                    maksGabung == null || chapterGabung.any { ch ->
                        ch.nomor == maksGabung && ch.refs.any { ref ->
                            urut.any { it.situs == ref.situs && it.status == StatusKomik.COMPLETED }
                        }
                    }
                    ) -> SManga.COMPLETED
            urut.count { it.status == StatusKomik.ONGOING } >=
                urut.count { it.status == StatusKomik.ON_HIATUS } &&
                urut.any { it.status == StatusKomik.ONGOING } -> SManga.ONGOING
            urut.any { it.status == StatusKomik.ON_HIATUS } -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }
        val sumber = refs.map { it.situs.nama }.distinct().joinToString(", ")
        return manga.apply {
            title = utama.judul.ifBlank { title }
            thumbnail_url = urut.firstNotNullOfOrNull { it.thumbnail } ?: thumbnail_url
            author = urut.firstNotNullOfOrNull { it.author } ?: author
            this.genre = (genre + listOfNotNull(jenis?.replaceFirstChar { it.uppercase() }))
                .joinToString()
            this.status = status
            description = buildString {
                append(
                    urut.mapNotNull { it.deskripsi }
                        .maxByOrNull { it.length }.orEmpty(),
                )
                if (alt.isNotEmpty()) {
                    append("\n\nJudul alternatif: ").append(alt.joinToString(", "))
                }
                append("\n\nSumber gabungan: ").append(sumber)
            }.trim()
            initialized = true
        }
    }

    // ------------------------------------------------------------- reader

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val gabung = parseUrlChapter(chapter.url)
        val refs = gabung?.second ?: listOf(RefSitus(SitusKode.MW, chapter.url))
        val errors = mutableListOf<String>()
        // Daftar gambar pertama yang berhasil diambil: cadangan terakhir
        // bila probe semua sumber gagal, supaya error aslinya yang tampil.
        var cadangan: List<String>? = null
        for (ref in refs) {
            val gambar = runCatching {
                withTimeoutOrNull(TIMEOUT_MS) {
                    klien.getValue(ref.situs).reader(ref.ref)
                } ?: throw Exception("timeout")
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                errors.add("${ref.situs.nama}: ${e.message}")
                null
            }
            if (gambar.isNullOrEmpty()) continue
            if (cadangan == null) cadangan = gambar
            // Daftar sukses belum tentu gambarnya terjangkau dari perangkat
            // ini (host gambar bisa disinkhole DNS adblock, mis.
            // cdnfgo.xyz/0.0.0.0 di HP arif). Probe gambar pertama; gagal
            // koneksi/404/410 -> coba sumber berikutnya. Satu sumber saja
            // tidak perlu probe, hasilnya toh daftar itu juga.
            if (refs.size == 1 || probeTerjangkau(probeGambar(gambar.first()))) {
                return gambar.mapIndexed { i, url -> Page(i, imageUrl = url) }
            }
            errors.add("${ref.situs.nama}: host gambar tidak terjangkau")
        }
        cadangan?.let { gambar ->
            return gambar.mapIndexed { i, url -> Page(i, imageUrl = url) }
        }
        throw Exception("Chapter tidak terbuka di sumber mana pun (${errors.joinToString("; ")})")
    }

    // Probe satu URL gambar dengan request persis getImageRequest: HEAD,
    // atau GET Range 1 byte bila server tidak mendukung HEAD (405/501).
    // Mengembalikan kode HTTP, atau null bila gagal koneksi/DNS/timeout.
    // Body selalu ditutup, tidak ada unduhan gambar besar.
    private suspend fun probeGambar(url: String): Int? {
        val dasar = getImageRequest(Page(0, imageUrl = url))
        return try {
            withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                val head = client.call(dasar.newBuilder().head().build(), ensureSuccess = false)
                val kode = head.code
                head.close()
                if (kode == 405 || kode == 501) {
                    val range = dasar.newBuilder()
                        .header("Range", "bytes=0-0")
                        .get()
                        .build()
                    val respons = client.call(range, ensureSuccess = false)
                    val kodeRange = respons.code
                    respons.close()
                    kodeRange
                } else {
                    kode
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override fun getImageRequest(page: Page): Request {
        val url = page.imageUrl!!
        val host = runCatching { url.toHttpUrl().host }.getOrDefault("")
        val referer = when {
            host.endsWith("desu.pics") || host.endsWith("desu.xxx") -> "${baseSitus(SitusKode.DJ)}/"
            host.contains("linksaya") || host.contains("komikdewasa") -> "${baseSitus(SitusKode.KD)}/"
            host.contains("mangasusuku") -> "${baseSitus(SitusKode.MS)}/"
            else -> "${baseSitus(SitusKode.MW)}/"
        }
        val imageHeaders = headersBuilder()
            .removeAll("User-Agent")
            .add("User-Agent", USER_AGENT)
            .add("Referer", referer)
            .add("Accept", "image/avif,image/webp,image/png,image/jpeg,*/*;q=0.8")
            .build()
        return Request.Builder().url(url).headers(imageHeaders).get().build()
    }

    companion object {
        private const val PREF_DOMAIN = "domain"
        private const val PREF_DOMAIN_KD = "domain_kd"
        private const val PREF_DOMAIN_MS = "domain_ms"
        private const val PREF_DOMAIN_DJ = "domain_dj"
        private const val TIMEOUT_MS = 15_000L
        private const val PROBE_TIMEOUT_MS = 6_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 16; V2453) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36"
    }
}
