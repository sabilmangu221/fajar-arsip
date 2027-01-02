package eu.kanade.tachiyomi.extension.id.fajar

import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.utils.tryParse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLDecoder
import kotlin.math.abs
import kotlin.time.Instant

// Klien API Doujindesu, ditulis ulang sendiri dari fakta endpoint/bentuk
// respons hasil audit kode publik upstream + probe live 2 Jan 2027.
// Respons API terenkripsi XOR dengan kunci turunan per jam; header aplikasi
// wajib untuk host API saja dan tidak pernah dikirim ke host gambar.
// Bila secret/dekripsi berubah, situs ini saja yang down (isolasi error
// di orkestrasi), tiga situs lain tetap jalan.

@Serializable
private class DjEncrypted(
    @SerialName("_enc_resp_") val encrypted: String,
)

@Serializable
private class DjChapter(
    val id: String,
    @SerialName("chapter_number") val nomor: Double = 0.0,
    @SerialName("created_at") val dibuat: String? = null,
    val title: String? = null,
)

@Serializable
private class DjItem(
    val title: String = "",
    val slug: String = "",
    val description: String? = null,
    val author: String? = null,
    val status: String = "",
    val type: String = "",
    val chapters: List<DjChapter> = emptyList(),
    @SerialName("chapter_count") val chapterCount: Int? = null,
    val rating: Double? = null,
    @SerialName("alt_titles") val altTitles: String? = null,
    @SerialName("term_list") val termList: String? = null,
    val terms: String? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
)

@Serializable
private class DjPageList(
    @SerialName("content_urls") val urls: List<String> = emptyList(),
    @SerialName("manga_slug") val mangaSlug: String? = null,
)

class DoujinClient(
    private val client: OkHttpClient,
    private val headers: () -> Headers,
    private val baseProvider: () -> String,
) : KlienSitus {
    override val kode = SitusKode.DJ
    override fun base(): String = baseProvider()

    private val json = Json { ignoreUnknownKeys = true }

    private fun apiHeaders(): Headers = headers().newBuilder()
        .add("Accept", "application/json")
        .add("x-app-secret", APP_SECRET)
        .add("Referer", "${base()}/")
        .build()

    private suspend fun apiGet(url: HttpUrl): Pair<String, Headers> {
        val response = client.get(url, apiHeaders(), Fetch.XHR)
        val body = response.body.string()
        val hdrs = response.headers
        if (!response.isSuccessful) throw Exception("Doujindesu HTTP ${response.code}")
        val teks = if (body.contains("_enc_resp_")) {
            val dto = json.decodeFromString<DjEncrypted>(body)
            dekripsi(dto.encrypted) ?: throw Exception("Dekripsi respons Doujindesu gagal")
        } else {
            body
        }
        return teks to hdrs
    }

    override suspend fun browse(page: Int, filter: FilterGabung): HasilKartu {
        val jenisList = filter.jenis.filter { it in setOf("manhwa", "manga") }
        // type= satu nilai; jenis multi jadi request per jenis.
        if (jenisList.size <= 1) return browseSatu(page, filter, jenisList.firstOrNull())
        val hasil = jenisList.map { jenis ->
            runCatching { browseSatu(page, filter, jenis) }.getOrNull()
        }.filterNotNull()
        if (hasil.isEmpty()) throw Exception("Doujindesu tidak menjawab")
        return HasilKartu(
            hasil.flatMap { it.kartu }.distinctBy { it.ref }
                .mapIndexed { i, k -> k.copy(peringkat = i) },
            hasil.any { it.hasNext },
        )
    }

    private suspend fun browseSatu(page: Int, filter: FilterGabung, jenis: String?): HasilKartu {
        val url = "${base()}/api/manga".toHttpUrl().newBuilder()
            .addQueryParameter("limit", LIMIT.toString())
            .addQueryParameter("offset", ((page - 1) * LIMIT).toString())
            .addQueryParameter(
                "sort",
                when (filter.sort) {
                    SortGabung.TERBARU -> "latest_chapter"
                    // Populer dan rating satu parameter yang sama di situs ini.
                    SortGabung.POPULER, SortGabung.RATING, SortGabung.CHAPTER -> "rating"
                    SortGabung.AZ -> "title_asc"
                },
            )
            .apply {
                if (filter.query.isNotBlank()) addQueryParameter("search", filter.query)
                when (filter.status) {
                    StatusFilterGabung.ONGOING -> addQueryParameter("status", "publishing")
                    StatusFilterGabung.TAMAT -> addQueryParameter("status", "completed")
                    StatusFilterGabung.HIATUS -> addQueryParameter("status", "hiatus")
                    StatusFilterGabung.SEMUA -> Unit
                }
                if (jenis != null) addQueryParameter("type", jenis)
                val slugs = filter.genre.mapNotNull { it.djSlug }
                // Genre multi di API ini bersifat OR (terverifikasi live:
                // total naik), beda dengan situs lain yang AND.
                if (slugs.isNotEmpty()) addQueryParameter("genre", slugs.joinToString(","))
            }
            .build()
        val (teks, hdrs) = apiGet(url)
        val items = json.decodeFromString<List<DjItem>>(teks)
        val total = hdrs["x-total-count"]?.toIntOrNull()
        val hasNext = total?.let { page * LIMIT < it } ?: (items.size >= LIMIT)
        return HasilKartu(items.mapIndexed { i, item -> item.keKartu(i) }, hasNext)
    }

    private fun DjItem.keKartu(peringkat: Int): Kartu = Kartu(
        situs = kode,
        ref = "/manga/$slug",
        judul = title.trim(),
        thumbnail = coverUrl?.let { if (it.startsWith("/")) base() + it else it },
        jenis = type.lowercase().takeIf { it.isNotBlank() },
        status = statusDariTeks(status),
        chapterTerakhir = chapterCount?.toDouble()
            ?: chapters.maxOfOrNull { it.nomor },
        rating = rating,
        altJudul = altTitles?.split('|', ',')?.map { it.trim() }
            ?.filter { it.isNotEmpty() }.orEmpty(),
        peringkat = peringkat,
    )

    private suspend fun item(ref: String): DjItem {
        val slug = ref.trim('/').substringAfterLast('/')
        val (teks, _) = apiGet("${base()}/api/manga/$slug".toHttpUrl())
        return json.decodeFromString<DjItem>(teks)
    }

    override suspend fun detail(ref: String): DetailSitus {
        val item = item(ref)
        val genre = item.termList.orEmpty().split('|')
            .mapNotNull { bagian ->
                val p = bagian.split(':')
                if (p.size == 3 && p[1] == "genre") p[0].trim() else null
            }
            .distinct()
        val deskripsi = item.description?.takeIf { it.isNotBlank() }?.let { mentah ->
            Jsoup.parseBodyFragment(Parser.unescapeEntities(mentah, false)).text().trim()
        }
        return DetailSitus(
            situs = kode,
            ref = ref,
            judul = item.title.trim(),
            thumbnail = item.coverUrl?.let { if (it.startsWith("/")) base() + it else it },
            author = item.author?.takeIf { it.isNotBlank() && !it.equals("N/A", true) },
            deskripsi = deskripsi,
            genre = genre,
            status = statusDariTeks(item.status),
            jenis = item.type.lowercase().takeIf { it.isNotBlank() },
            altJudul = item.altTitles?.split('|', ',')?.map { it.trim() }
                ?.filter { it.isNotEmpty() }.orEmpty(),
        )
    }

    override suspend fun chapters(ref: String): List<ChapterSitus> = item(ref).chapters.map { ch ->
        ChapterSitus(
            situs = kode,
            ref = ch.id,
            nomor = ch.nomor,
            nama = "Chapter ${formatNomor(ch.nomor)}",
            tanggal = ch.dibuat?.let { Instant.tryParse(it) } ?: 0L,
        )
    }

    override suspend fun reader(refChapter: String): List<String> {
        // URL gambar bertanda tangan ±24 jam: selalu ambil segar tiap reader
        // dibuka, jangan pakai URL lama. Referer ditangani getImageRequest.
        val (teks, _) = apiGet("${base()}/api/chapters/$refChapter".toHttpUrl())
        val urls = saringGambarReader(
            json.decodeFromString<DjPageList>(teks).urls
                .map { Parser.unescapeEntities(it, false) }
                .filter { it.startsWith("http") },
        )
        if (urls.isEmpty()) throw Exception("Gambar chapter tidak ditemukan di Doujindesu")
        return urls
    }

    override fun urlWeb(ref: String): String = base() + ref

    // ------------------------------------------------------------ dekripsi

    private fun kunciJam(jam: Long): String {
        val bahan = SALT + "_" + jam
        var hash = 0
        for (c in bahan) {
            hash = (hash shl 5) - hash + c.code
        }
        var state = if (hash != 0 && hash != Int.MIN_VALUE) abs(hash).toLong() else 123456789L
        val sb = StringBuilder()
        repeat(32) {
            state = (state * 1664525L + 1013904223L) % 4294967296L
            sb.append((33 + (state % 93)).toInt().toChar())
        }
        return sb.toString()
    }

    private fun dekripsi(hex: String): String? {
        val bytes = hex.chunked(2).mapNotNull { it.toIntOrNull(16) }
        if (bytes.isEmpty()) return null
        val jam = System.currentTimeMillis() / 3600000L
        for (geser in listOf(0L, -1L, 1L)) {
            val kunci = kunciJam(jam + geser)
            var d = 42
            val hasil = StringBuilder()
            for ((i, b) in bytes.withIndex()) {
                val k = b xor kunci[i % kunci.length].code xor ((i * 13) and 0xFF) xor d
                hasil.append((k and 0xFF).toChar())
                d = (d + b) % 256
            }
            val decoded = runCatching {
                URLDecoder.decode(hasil.toString(), Charsets.UTF_8.name())
            }.getOrNull()
            // Kunci benar menghasilkan JSON; kunci salah menghasilkan sampah.
            if (decoded != null && (decoded.startsWith("[") || decoded.startsWith("{"))) {
                return decoded
            }
        }
        return null
    }

    private companion object {
        const val LIMIT = 24
        const val APP_SECRET = "dfdf72051dbfdc7d76889ebd31324e74"
        const val SALT = "doujindesu-scrapers-cannot-read-this-super-secret-salt-2026-v2"
    }
}
