package eu.kanade.tachiyomi.extension.id.fajar

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

// Filter gabungan gaya Shinigami: Sort, Status, Jenis, Genre, Chapter minimum.

class SortFilter :
    Filter.Select<String>(
        "Urutkan",
        arrayOf("Update Terbaru", "Populer", "Rating", "A-Z", "Chapter Terbanyak"),
    ) {
    val sort: SortGabung
        get() = when (state) {
            1 -> SortGabung.POPULER
            2 -> SortGabung.RATING
            3 -> SortGabung.AZ
            4 -> SortGabung.CHAPTER
            else -> SortGabung.TERBARU
        }
}

class StatusFilter :
    Filter.Select<String>(
        "Status",
        arrayOf("Semua", "Ongoing", "Tamat", "Hiatus"),
    ) {
    val status: StatusFilterGabung
        get() = when (state) {
            1 -> StatusFilterGabung.ONGOING
            2 -> StatusFilterGabung.TAMAT
            3 -> StatusFilterGabung.HIATUS
            else -> StatusFilterGabung.SEMUA
        }
}

class JenisOption(nama: String, val nilai: String) : Filter.CheckBox(nama)

class JenisFilter :
    Filter.Group<JenisOption>(
        "Jenis",
        listOf(
            JenisOption("Manhwa", "manhwa"),
            JenisOption("Manga", "manga"),
            JenisOption("Manhua", "manhua"),
        ),
    ) {
    val terpilih: Set<String> get() = state.filter { it.state }.map { it.nilai }.toSet()
}

class GenreOption(val genre: GenreKanon) : Filter.CheckBox(genre.nama)

class GenreFilter :
    Filter.Group<GenreOption>(
        "Genre",
        GENRE_KANON.map { GenreOption(it) },
    ) {
    val terpilih: List<GenreKanon> get() = state.filter { it.state }.map { it.genre }
}

class ChapterMinFilter :
    Filter.Select<String>(
        "Chapter Minimum",
        arrayOf("Semua", "10+", "50+", "100+", "200+"),
    ) {
    val minimum: Int
        get() = when (state) {
            1 -> 10
            2 -> 50
            3 -> 100
            4 -> 200
            else -> 0
        }
}

fun filterListFajar(): FilterList = FilterList(
    Filter.Header("Gabungan MwLand + Komikdewasa + Mangasusu + Doujindesu"),
    Filter.Header("Rating = gabungan peringkat tiap situs, bukan angka sebanding"),
    Filter.Header("Chapter minimum dari angka chapter kartu tiap situs"),
    SortFilter(),
    StatusFilter(),
    JenisFilter(),
    ChapterMinFilter(),
    GenreFilter(),
)

fun FilterList.keFilterGabung(query: String): FilterGabung = FilterGabung(
    query = query.trim(),
    sort = filterIsInstance<SortFilter>().firstOrNull()?.sort ?: SortGabung.TERBARU,
    status = filterIsInstance<StatusFilter>().firstOrNull()?.status ?: StatusFilterGabung.SEMUA,
    jenis = filterIsInstance<JenisFilter>().firstOrNull()?.terpilih ?: emptySet(),
    genre = filterIsInstance<GenreFilter>().firstOrNull()?.terpilih ?: emptyList(),
    chapterMin = filterIsInstance<ChapterMinFilter>().firstOrNull()?.minimum ?: 0,
)
