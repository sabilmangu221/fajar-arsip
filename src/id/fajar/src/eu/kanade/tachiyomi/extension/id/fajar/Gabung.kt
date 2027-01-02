package eu.kanade.tachiyomi.extension.id.fajar

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max

// Logika gabungan murni: normalisasi judul, pencocokan konservatif,
// encode/decode URL entri, rank fusion, merge chapter.
// Ditulis sendiri untuk Fajar; tidak menyalin kode upstream mana pun.

// ---------------------------------------------------------------- genre

// Daftar genre kanonis terkurasi. Pemetaan per situs diambil dari form
// filter live masing-masing situs (probe VM 2 Jan 2027), bukan tebakan:
// null berarti genre itu tidak ada di taksonomi situs tersebut, dan situs
// itu tidak ikut browse saat genre tersebut dipilih (hasil tidak bohong).
val GENRE_KANON: List<GenreKanon> = listOf(
    GenreKanon("Action", "action", "3", "21", null),
    GenreKanon("Adult", "adult", "4", "4", null),
    GenreKanon("Adventure", "adventure", "528", "70", null),
    GenreKanon("Ahegao", "ahegao", "8", null, "ahegao"),
    GenreKanon("Big Breast", "big-breast", "9", null, "big-breast"),
    GenreKanon("Comedy", "comedy", "89", "37", null),
    GenreKanon("Drama", "drama", "24", "8", null),
    GenreKanon("Ecchi", "ecchi", "73", "14", null),
    GenreKanon("Fantasy", "fantasy", "75", "23", null),
    GenreKanon("Full Color", "full-color", "14", null, "full-color"),
    GenreKanon("Gender Bender", "gender-bender", "1939", "41", "gender-bender"),
    GenreKanon("Harem", "harem", "15", "9", "harem"),
    GenreKanon("Historical", "historical", "76", "71", null),
    GenreKanon("Horror", "horror", "2166", "113", null),
    GenreKanon("Isekai", "isekai", "952", "701", null),
    GenreKanon("Josei", "josei", "1263", "74", null),
    GenreKanon("Martial Arts", "martial-arts", "77", "72", null),
    GenreKanon("Mature", "mature", "25", "15", null),
    GenreKanon("Milf", "milf", "16", null, "milf"),
    GenreKanon("Mystery", "mystery", null, "209", null),
    GenreKanon("Psychological", "psychological", "895", "96", null),
    GenreKanon("Romance", "romance", "6", "5", null),
    GenreKanon("School Life", "school-life", "90", "16", null),
    GenreKanon("Sci-fi", "sci-fi", "2678", "77", null),
    GenreKanon("Seinen", "seinen", "68", "6", null),
    GenreKanon("Shounen", "shounen", null, "65", null),
    GenreKanon("Slice of Life", "slice-of-life", "563", "43", null),
    GenreKanon("Smut", "smut", "69", "75", null),
    GenreKanon("Sports", "sports", "71", "25", null),
    GenreKanon("Supernatural", "supernatural", "284", "61", null),
    GenreKanon("Thriller", "thriller", null, null, null),
    GenreKanon("Tragedy", "tragedy", "1210", "39", null),
    GenreKanon("Webtoon", "webtoon", "19", null, "webtoon"),
    GenreKanon("Yaoi", "yaoi", null, null, "yaoi"),
    GenreKanon("Yuri", "yuri", "934", "127", "yuri"),
)

// Situs ikut browse untuk filter ini atau tidak. Aturan kejujuran:
// genre terpilih yang tidak terpetakan di satu situs -> situs itu absen.
// Query teks + genre -> MwLand absen (server /cari mengabaikan genre dan
// kartu pencarian tidak memuat genre, jadi tidak bisa diverifikasi).
fun situsIkut(situs: SitusKode, filter: FilterGabung): Boolean {
    if (filter.genre.any { !it.terpetakanDi(situs) }) return false
    if (situs == SitusKode.MW && filter.query.isNotBlank() && filter.genre.isNotEmpty()) return false
    // Doujindesu tidak punya manhua; bila hanya manhua yang dipilih ia absen.
    if (situs == SitusKode.DJ && filter.jenis.isNotEmpty() && filter.jenis.none { it in setOf("manhwa", "manga") }) {
        return false
    }
    return true
}

// ------------------------------------------------------------ normalisasi

private val TAG_KURUNG = setOf(
    "uncensored", "censored", "bahasa indonesia", "sub indo", "indo", "raw",
    "ongoing", "completed", "tamat", "end", "fix", "reupload", "color",
    "full color", "webtoon", "manhwa", "manga", "manhua", "doujinshi",
)

fun normalisasiJudul(raw: String): String {
    var s = Normalizer.normalize(raw, Normalizer.Form.NFKD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase()
        .replace('’', '\'').replace('‘', '\'').replace('`', '\'')
    // Buang tag kurung yang dikenal saja, bukan semua isi kurung:
    // "(Secret Class)" adalah judul alternatif, bukan tag.
    s = s.replace(Regex("[\\(\\[]([^\\)\\]]*)[\\)\\]]")) { m ->
        val isi = m.groupValues[1].trim().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        if (isi in TAG_KURUNG) " " else " ${m.groupValues[1]} "
    }
    s = s.replace(Regex("[^a-z0-9]+"), " ").trim()
    return s.replace(Regex("\\s+"), " ")
}

// Slug path situs -> bentuk judul ternormalisasi (id numerik MwLand dibuang).
fun normalisasiSlug(ref: String): String {
    val slug = ref.trim('/').substringAfterLast('/')
        .replace(Regex("^\\d+-"), "")
        .replace('-', ' ').replace('_', ' ')
    return normalisasiJudul(slug)
}

private fun token(s: String): Set<String> = s.split(' ').filter { it.isNotEmpty() }.toSet()

private fun angkaDiJudul(s: String): List<String> = Regex("\\d+").findAll(s).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()

private val PENANDA_SEKUEL = setOf(
    "season", "part", "vol", "volume", "2nd", "3rd", "4th", "ii", "iii", "iv",
    "remake", "spin", "side", "extra", "after", "next", "returns", "return",
)

private fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var prev = IntArray(b.length + 1) { it }
    var curr = IntArray(b.length + 1)
    for (i in 1..a.length) {
        curr[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
        }
        val tmp = prev
        prev = curr
        curr = tmp
    }
    return prev[b.length]
}

private fun penjagaLolos(a: Kartu, b: Kartu, judulA: String, judulB: String): Boolean {
    // Angka dalam judul harus identik: "Secret Class" != "Secret Class 2".
    if (angkaDiJudul(judulA) != angkaDiJudul(judulB)) return false
    val sekuelA = token(judulA).intersect(PENANDA_SEKUEL)
    val sekuelB = token(judulB).intersect(PENANDA_SEKUEL)
    if (sekuelA != sekuelB) return false
    // Jenis harus kompatibel bila keduanya diketahui.
    val ja = a.jenis?.lowercase()
    val jb = b.jenis?.lowercase()
    if (ja != null && jb != null && ja != jb) {
        // doujinshi vs manga masih bisa seri yang sama di Doujindesu.
        if (!(setOf(ja, jb) == setOf("doujinshi", "manga"))) return false
    }
    // Chapter maksimum tidak boleh berbeda ekstrem.
    val ca = a.chapterTerakhir
    val cb = b.chapterTerakhir
    if (ca != null && cb != null && ca > 0 && cb > 0) {
        val rasio = max(ca, cb) / minOf(ca, cb)
        if (rasio > 3.0 && abs(ca - cb) > 50) return false
    }
    return true
}

// Apakah dua kartu dari situs berbeda diyakini seri yang sama.
// Konservatif: persis (judul/slug/judul alternatif) atau fuzzy sangat ketat.
fun kartuCocok(a: Kartu, b: Kartu): Boolean {
    if (a.situs == b.situs) return a.ref == b.ref
    val judulA = normalisasiJudul(a.judul)
    val judulB = normalisasiJudul(b.judul)
    if (judulA.isEmpty() || judulB.isEmpty()) return false
    if (!penjagaLolos(a, b, judulA, judulB)) return false

    val namaA = (listOf(judulA, normalisasiSlug(a.ref)) + a.altJudul.map { normalisasiJudul(it) })
        .filter { it.isNotEmpty() }.toSet()
    val namaB = (listOf(judulB, normalisasiSlug(b.ref)) + b.altJudul.map { normalisasiJudul(it) })
        .filter { it.isNotEmpty() }.toSet()
    if (namaA.intersect(namaB).isNotEmpty()) return true

    // Fuzzy hanya untuk judul cukup panjang; judul pendek/generik tidak difuzzy.
    val ta = token(judulA)
    val tb = token(judulB)
    if (ta.size < 3 || tb.size < 3) return false
    val jaccard = ta.intersect(tb).size.toDouble() / ta.union(tb).size.toDouble()
    if (jaccard < 0.9) return false
    val rasioLev = 1.0 - levenshtein(judulA, judulB).toDouble() / max(judulA.length, judulB.length)
    return rasioLev >= 0.92
}

// ------------------------------------------------------------ merge kartu

// Gabung kartu dari beberapa situs jadi entri, urut reciprocal rank fusion
// atas peringkat asal tiap kartu. Ambigu (cocok ke >1 kelompok) = tidak
// digabung, jadi entri sendiri. seen berisi kunci entri yang sudah pernah
// dikembalikan di sesi pencarian yang sama (anti dobel antar-halaman).
fun gabungKartu(
    perSitus: List<List<Kartu>>,
    sort: SortGabung,
    seen: MutableSet<String> = mutableSetOf(),
): List<EntriGabung> {
    val semua = perSitus.flatten()
        .distinctBy { it.situs to it.ref }
        .sortedWith(compareBy({ it.peringkat }, { it.situs.ordinal }))
    val kelompok = mutableListOf<MutableList<Kartu>>()
    for (kartu in semua) {
        val kandidat = kelompok.filter { grup ->
            grup.none { it.situs == kartu.situs } && grup.any { kartuCocok(it, kartu) }
        }
        when {
            kandidat.size == 1 -> kandidat[0].add(kartu)
            else -> kelompok.add(mutableListOf(kartu)) // 0 = baru, >1 = ambigu
        }
    }
    val entri = kelompok.map { grup ->
        val skor = grup.sumOf { 1.0 / (60.0 + it.peringkat) }
        EntriGabung(grup.sortedBy { it.situs.ordinal }, skor)
    }.filter { e ->
        // Buang yang semua ref-nya sudah pernah tampil; yang sebagian baru tetap tampil.
        val kunci = e.kartu.map { "${it.situs.kode}:${it.ref}" }
        val baru = kunci.any { it !in seen }
        seen.addAll(kunci)
        baru
    }
    return when (sort) {
        SortGabung.AZ -> entri.sortedBy { normalisasiJudul(it.utama.judul) }
        SortGabung.CHAPTER -> entri.sortedWith(
            compareByDescending<EntriGabung> { it.chapterMaks ?: -1.0 }.thenByDescending { it.skor },
        )
        else -> entri.sortedByDescending { it.skor }
    }
}

// Saring client-side: chapter minimum dari angka kartu. Kartu tanpa angka
// chapter yang terverifikasi tidak lolos saat filter aktif (jujur, bukan
// ditebak) — kecuali ada kartu lain dalam entri yang angkanya memenuhi.
fun saringChapterMin(entri: List<EntriGabung>, chapterMin: Int): List<EntriGabung> {
    if (chapterMin <= 0) return entri
    return entri.filter { (it.chapterMaks ?: 0.0) >= chapterMin }
}

// ------------------------------------------------------------ URL entri

private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

fun base64UrlEncode(data: ByteArray): String {
    val sb = StringBuilder()
    var i = 0
    while (i < data.size) {
        val b0 = data[i].toInt() and 0xFF
        val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
        sb.append(B64[b0 shr 2])
        sb.append(B64[((b0 and 3) shl 4) or (b1 shr 4)])
        if (i + 1 < data.size) sb.append(B64[((b1 and 15) shl 2) or (b2 shr 6)])
        if (i + 2 < data.size) sb.append(B64[b2 and 63])
        i += 3
    }
    return sb.toString()
}

fun base64UrlDecode(s: String): ByteArray? {
    val rev = IntArray(128) { -1 }
    B64.forEachIndexed { idx, c -> rev[c.code] = idx }
    val out = mutableListOf<Byte>()
    var acc = 0
    var bits = 0
    for (c in s) {
        if (c.code >= 128 || rev[c.code] < 0) return null
        acc = (acc shl 6) or rev[c.code]
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.add(((acc shr bits) and 0xFF).toByte())
        }
    }
    return out.toByteArray()
}

data class RefSitus(val situs: SitusKode, val ref: String)

fun encodeRef(situs: SitusKode, ref: String): String = "${situs.kode}-${base64UrlEncode(ref.toByteArray(Charsets.UTF_8))}"

fun decodeRef(s: String): RefSitus? {
    val kode = s.substringBefore('-', "")
    val situs = SitusKode.dariKode(kode) ?: return null
    val bytes = base64UrlDecode(s.substringAfter('-', "")) ?: return null
    val ref = bytes.toString(Charsets.UTF_8)
    return if (ref.isEmpty()) null else RefSitus(situs, ref)
}

// /gabung/v1/mw-<b64>[.kd-<b64>...] urutan situs tetap, deterministik.
fun urlEntriGabung(kartu: List<Kartu>): String {
    val refs = kartu.sortedBy { it.situs.ordinal }
        .distinctBy { it.situs }
        .joinToString(".") { encodeRef(it.situs, it.ref) }
    return "/gabung/v1/$refs"
}

fun parseUrlEntri(url: String): List<RefSitus>? {
    if (!url.startsWith("/gabung/v1/")) return null
    val refs = url.removePrefix("/gabung/v1/").split('.').map { decodeRef(it) }
    if (refs.any { it == null }) return null
    return refs.filterNotNull().distinctBy { it.situs }.sortedBy { it.situs.ordinal }
}

// /gabung-ch/v1/<nomor>/<ref>[~<ref>...] urutan ref = urutan coba reader.
fun urlChapterGabung(chapter: ChapterGabung): String {
    val nomor = formatNomor(chapter.nomor)
    val refs = chapter.refs.joinToString("~") { encodeRef(it.situs, it.ref) }
    return "/gabung-ch/v1/$nomor/$refs"
}

fun parseUrlChapter(url: String): Pair<Double, List<RefSitus>>? {
    if (!url.startsWith("/gabung-ch/v1/")) return null
    val sisa = url.removePrefix("/gabung-ch/v1/")
    val nomor = sisa.substringBefore('/').toDoubleOrNull() ?: return null
    val refs = sisa.substringAfter('/', "").split('~').map { decodeRef(it) }
    if (refs.isEmpty() || refs.any { it == null }) return null
    return nomor to refs.filterNotNull()
}

fun formatNomor(nomor: Double): String = if (nomor == nomor.toLong().toDouble()) nomor.toLong().toString() else nomor.toString()

// ------------------------------------------------------------ merge chapter

// Kelompokkan chapter per nomor persis (12.5 != 12). Urutan coba reader:
// yang tidak terkunci dulu, lalu preferensi situs MW -> MS -> KD -> DJ;
// chapter MwLand yang diketahui terkunci turun ke belakang.
fun gabungChapter(perSitus: List<List<ChapterSitus>>): List<ChapterGabung> {
    val preferensi = mapOf(
        SitusKode.MW to 0,
        SitusKode.MS to 1,
        SitusKode.KD to 2,
        SitusKode.DJ to 3,
    )
    return perSitus.flatten()
        .groupBy { it.nomor }
        .map { (nomor, refs) ->
            val urut = refs.distinctBy { it.situs to it.ref }
                .sortedWith(
                    compareBy(
                        { if (it.terkunci) 1 else 0 },
                        { preferensi[it.situs] ?: 9 },
                    ),
                )
            ChapterGabung(nomor, urut)
        }
        .sortedByDescending { it.nomor }
}

// ------------------------------------------------------- saring gambar reader

// Host iklan yang pernah ikut tertangkap selector reader (banner GIF di
// HTML chapter Mangasusu; cdnfgo.xyz juga disinkhole DNS adblock di HP
// arif, tes live 2 Jan 2027). Gambar dari host ini hanya dibuang bila
// masih ada gambar lain: chapter lama bisa saja gambar aslinya memang
// di host itu, dan membuang semuanya membuat chapter kosong.
val HOST_IKLAN_READER: Set<String> = setOf("cdnfgo.xyz")

private fun hostDariUrl(url: String): String =
    url.substringAfter("://", "").substringBefore('/').substringBefore(':').lowercase()

// Buang img non-halaman dari daftar gambar reader: ikon readerarea.svg dan
// tracker histats tidak pernah halaman komik. Host iklan dikenal dibuang
// hanya bila tersisa gambar lain sesudahnya.
fun saringGambarReader(gambar: List<String>): List<String> {
    val bersih = gambar.filterNot { url ->
        val rendah = url.lowercase()
        rendah.contains("readerarea.svg") || hostDariUrl(url).contains("histats")
    }
    val tanpaIklan = bersih.filterNot { hostDariUrl(it) in HOST_IKLAN_READER }
    return if (tanpaIklan.isNotEmpty()) tanpaIklan else bersih
}

// ---------------------------------------------------------- probe gambar

// Keputusan probe gambar pertama satu sumber: null berarti request gagal
// total (DNS/koneksi/timeout, mis. host disinkhole 0.0.0.0 oleh DNS
// adblock) -> coba sumber berikutnya. 404/410 berarti gambar memang
// tidak ada -> coba berikutnya. Kode HTTP lain (termasuk 403) berarti
// host terjangkau dari perangkat ini; pakai sumber itu, Mihon yang
// menangani responsnya seperti biasa.
fun probeTerjangkau(kodeHttp: Int?): Boolean =
    kodeHttp != null && kodeHttp != 404 && kodeHttp != 410

// Indeks sumber terpilih dari hasil probe berurutan; bila semua gagal,
// sumber pertama yang daftar gambarnya berhasil diambil tetap dipakai
// supaya error aslinya yang tampil, bukan error buatan.
fun pilihSumberProbe(hasilProbe: List<Int?>): Int {
    val terjangkau = hasilProbe.indexOfFirst { probeTerjangkau(it) }
    return if (terjangkau >= 0) terjangkau else 0
}
