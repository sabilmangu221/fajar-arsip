package eu.kanade.tachiyomi.extension.id.fajar

// Model internal gabungan. File ini murni Kotlin (tanpa Android/OkHttp)
// supaya logika gabungnya bisa di-unit-test di CI.

enum class SitusKode(val kode: String, val nama: String) {
    MW("mw", "MwLand"),
    KD("kd", "Komikdewasa"),
    MS("ms", "Mangasusu"),
    DJ("dj", "Doujindesu"),
    ;

    companion object {
        fun dariKode(kode: String): SitusKode? = entries.firstOrNull { it.kode == kode }
    }
}

// Nilai status mengikuti konstanta SManga Mihon.
object StatusKomik {
    const val UNKNOWN = 0
    const val ONGOING = 1
    const val COMPLETED = 2
    const val ON_HIATUS = 6
}

enum class SortGabung { TERBARU, POPULER, RATING, AZ, CHAPTER }

enum class StatusFilterGabung { SEMUA, ONGOING, TAMAT, HIATUS }

data class GenreKanon(
    val nama: String,
    val mwSlug: String?,
    val kdId: String?,
    val msId: String?,
    val djSlug: String?,
) {
    fun terpetakanDi(situs: SitusKode): Boolean = when (situs) {
        SitusKode.MW -> mwSlug != null
        SitusKode.KD -> kdId != null
        SitusKode.MS -> msId != null
        SitusKode.DJ -> djSlug != null
    }
}

data class FilterGabung(
    val query: String = "",
    val sort: SortGabung = SortGabung.TERBARU,
    val status: StatusFilterGabung = StatusFilterGabung.SEMUA,
    val jenis: Set<String> = emptySet(), // "manhwa" | "manga" | "manhua"
    val genre: List<GenreKanon> = emptyList(),
    val chapterMin: Int = 0,
)

data class Kartu(
    val situs: SitusKode,
    val ref: String, // path relatif situs, mis. /komik/123-slug atau /manga/slug
    val judul: String,
    val thumbnail: String? = null,
    val jenis: String? = null, // manhwa/manga/manhua/doujinshi
    val status: Int? = null,
    val chapterTerakhir: Double? = null,
    val rating: Double? = null,
    val altJudul: List<String> = emptyList(),
    val peringkat: Int = 0, // posisi di halaman situs asalnya
)

data class HasilKartu(
    val kartu: List<Kartu>,
    val hasNext: Boolean,
)

data class DetailSitus(
    val situs: SitusKode,
    val ref: String,
    val judul: String,
    val thumbnail: String? = null,
    val author: String? = null,
    val deskripsi: String? = null,
    val genre: List<String> = emptyList(),
    val status: Int = StatusKomik.UNKNOWN,
    val jenis: String? = null,
    val altJudul: List<String> = emptyList(),
)

data class ChapterSitus(
    val situs: SitusKode,
    val ref: String, // path chapter situs, atau id chapter API Doujindesu
    val nomor: Double,
    val nama: String,
    val tanggal: Long = 0L,
    val terkunci: Boolean = false,
)

// Satu entri hasil gabungan: 1..4 kartu dari situs berbeda yang diyakini seri sama.
data class EntriGabung(
    val kartu: List<Kartu>,
    val skor: Double,
) {
    val utama: Kartu get() = kartu.minByOrNull { it.situs.ordinal } ?: kartu.first()
    val chapterMaks: Double? get() = kartu.mapNotNull { it.chapterTerakhir }.maxOrNull()
}

// Satu chapter hasil gabungan: nomor sama, beberapa referensi cadangan antar-situs.
data class ChapterGabung(
    val nomor: Double,
    val refs: List<ChapterSitus>, // urutan coba di reader
) {
    val utama: ChapterSitus get() = refs.first()
}
