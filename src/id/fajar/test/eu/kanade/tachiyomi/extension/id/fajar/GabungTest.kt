package eu.kanade.tachiyomi.extension.id.fajar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Fixture bentuk data live 2 Jan 2027 (judul/slug pola nyata antar-situs).
class GabungTest {

    private fun kartu(
        situs: SitusKode,
        ref: String,
        judul: String,
        jenis: String? = "manhwa",
        chapter: Double? = null,
        alt: List<String> = emptyList(),
        peringkat: Int = 0,
    ) = Kartu(situs, ref, judul, jenis = jenis, chapterTerakhir = chapter, altJudul = alt, peringkat = peringkat)

    @Test
    fun `normalisasi judul dan slug`() {
        assertEquals("secret class", normalisasiJudul("Secret Class (Uncensored)"))
        assertEquals("my friend s mom", normalisasiJudul("My Friend’s Mom!"))
        assertEquals(
            "pelajaran rahasia dari bibi secret class",
            normalisasiSlug("/komik/58258-pelajaran-rahasia-dari-bibi-secret-class"),
        )
        assertEquals("secret class", normalisasiSlug("/komik/secret-class/"))
    }

    @Test
    fun `judul sama persis antar situs tergabung`() {
        val mw = kartu(SitusKode.MW, "/komik/58258-secret-class", "Secret Class", chapter = 325.0)
        val dj = kartu(SitusKode.DJ, "/manga/secret-class", "Secret Class", chapter = 340.0)
        assertTrue(kartuCocok(mw, dj))
        val entri = gabungKartu(listOf(listOf(mw), listOf(dj)), SortGabung.TERBARU)
        assertEquals(1, entri.size)
        assertEquals(2, entri[0].kartu.size)
    }

    @Test
    fun `judul beda bahasa tanpa jembatan tidak salah gabung`() {
        // MwLand judul Indonesia, Doujindesu judul Inggris: tanpa judul
        // alternatif tidak boleh digabung (dobel diterima).
        val mw = kartu(
            SitusKode.MW,
            "/komik/58258-pelajaran-rahasia-dari-bibi",
            "Pelajaran Rahasia Dari Bibi",
            chapter = 325.0,
        )
        val dj = kartu(SitusKode.DJ, "/manga/secret-class", "Secret Class", chapter = 340.0)
        assertFalse(kartuCocok(mw, dj))
        // Dengan jembatan judul alternatif dari detail, baru cocok.
        val djAlt = dj.copy(altJudul = listOf("Pelajaran Rahasia Dari Bibi"))
        assertTrue(kartuCocok(mw, djAlt))
    }

    @Test
    fun `sekuel berangka dan judul generik mirip tidak digabung`() {
        val a = kartu(SitusKode.MW, "/komik/1-secret-class", "Secret Class", chapter = 100.0)
        val b = kartu(SitusKode.MS, "/komik/secret-class-2/", "Secret Class 2", chapter = 50.0)
        assertFalse(kartuCocok(a, b))
        val c = kartu(SitusKode.KD, "/komik/istri-temanku/", "Istri Temanku", chapter = 30.0)
        val d = kartu(SitusKode.MS, "/komik/istri-temanku-2/", "Istri Temanku 2", chapter = 28.0)
        assertFalse(kartuCocok(c, d))
    }

    @Test
    fun `chapter berbeda ekstrem menolak gabung`() {
        val a = kartu(SitusKode.MW, "/komik/1-my-mom", "My Mom", chapter = 200.0)
        val b = kartu(SitusKode.DJ, "/manga/my-mom", "My Mom", chapter = 10.0)
        assertFalse(kartuCocok(a, b))
    }

    @Test
    fun `ambigu tidak digabung`() {
        val mw = kartu(SitusKode.MW, "/komik/1-secret-office", "Secret Office", chapter = 40.0)
        val ms1 = kartu(SitusKode.MS, "/komik/secret-office/", "Secret Office", chapter = 41.0)
        val ms2 = kartu(SitusKode.MS, "/komik/secret-office-uncen/", "Secret Office", chapter = 39.0)
        // ms1 dan ms2 satu situs yang sama tidak saling gabung; mw hanya
        // boleh gabung ke salah satu kelompok, bukan keduanya.
        val entri = gabungKartu(listOf(listOf(mw), listOf(ms1, ms2)), SortGabung.TERBARU)
        assertEquals(2, entri.size)
        assertTrue(entri.all { e -> e.kartu.count { it.situs == SitusKode.MS } <= 1 })
    }

    @Test
    fun `url gabungan round trip dan deterministik`() {
        val kartu = listOf(
            kartu(SitusKode.DJ, "/manga/secret-class", "Secret Class"),
            kartu(SitusKode.MW, "/komik/58258-secret-class", "Secret Class"),
        )
        val url = urlEntriGabung(kartu)
        assertTrue(url.startsWith("/gabung/v1/mw-"))
        val refs = parseUrlEntri(url)
        assertNotNull(refs)
        assertEquals(listOf(SitusKode.MW, SitusKode.DJ), refs!!.map { it.situs })
        assertEquals("/komik/58258-secret-class", refs[0].ref)
        assertEquals("/manga/secret-class", refs[1].ref)
        // Urutan penemuan berbeda -> URL sama.
        assertEquals(url, urlEntriGabung(kartu.reversed()))
        assertNull(parseUrlEntri("/komik/58258-secret-class")) // legacy bukan gabungan
    }

    @Test
    fun `url chapter gabungan round trip`() {
        val chapter = ChapterGabung(
            12.5,
            listOf(
                ChapterSitus(SitusKode.MS, "/secret-class-chapter-12-5/", 12.5, "Chapter 12.5"),
                ChapterSitus(SitusKode.MW, "/baca/58258-secret-class/chapter-12.5", 12.5, "Chapter 12.5"),
            ),
        )
        val parsed = parseUrlChapter(urlChapterGabung(chapter))
        assertNotNull(parsed)
        assertEquals(12.5, parsed!!.first, 0.0)
        assertEquals(listOf(SitusKode.MS, SitusKode.MW), parsed.second.map { it.situs })
        assertNull(parseUrlChapter("/baca/58258-secret-class/chapter-12"))
    }

    @Test
    fun `merge chapter fallback vip mwland ke belakang`() {
        val mw = listOf(
            ChapterSitus(SitusKode.MW, "/baca/1-x/chapter-10", 10.0, "Chapter 10", terkunci = true),
            ChapterSitus(SitusKode.MW, "/baca/1-x/chapter-9", 9.0, "Chapter 9"),
        )
        val ms = listOf(
            ChapterSitus(SitusKode.MS, "/x-chapter-10/", 10.0, "Chapter 10"),
            ChapterSitus(SitusKode.MS, "/x-chapter-11/", 11.0, "Chapter 11"),
        )
        val hasil = gabungChapter(listOf(mw, ms))
        assertEquals(listOf(11.0, 10.0, 9.0), hasil.map { it.nomor })
        // Chapter 10 terkunci di MwLand -> Mangasusu dicoba duluan.
        assertEquals(SitusKode.MS, hasil[1].refs.first().situs)
        assertEquals(2, hasil[1].refs.size)
    }

    @Test
    fun `satu sumber kosong tidak menggagalkan merge`() {
        val mw = kartu(SitusKode.MW, "/komik/1-a", "Judul A Panjang Sekali")
        val entri = gabungKartu(
            listOf(listOf(mw), emptyList(), emptyList(), emptyList()),
            SortGabung.POPULER,
        )
        assertEquals(1, entri.size)
    }

    @Test
    fun `filter chapter minimum dan pemetaan genre`() {
        val kecil = EntriGabung(
            listOf(kartu(SitusKode.MW, "/komik/1-a", "A", chapter = 5.0)),
            1.0,
        )
        val besar = EntriGabung(
            listOf(
                kartu(SitusKode.MW, "/komik/2-b", "B", chapter = 5.0),
                kartu(SitusKode.DJ, "/manga/b", "B", chapter = 120.0),
            ),
            1.0,
        )
        val tanpaAngka = EntriGabung(
            listOf(kartu(SitusKode.KD, "/komik/c/", "C", chapter = null)),
            1.0,
        )
        val hasil = saringChapterMin(listOf(kecil, besar, tanpaAngka), 100)
        assertEquals(listOf(besar), hasil)

        val romance = GENRE_KANON.first { it.nama == "Romance" }
        assertEquals("romance", romance.mwSlug)
        assertEquals("6", romance.kdId)
        assertEquals("5", romance.msId)
        assertNull(romance.djSlug)
        // Genre tidak terpetakan -> Doujindesu absen; query+genre -> MwLand absen.
        assertFalse(situsIkut(SitusKode.DJ, FilterGabung(genre = listOf(romance))))
        assertTrue(situsIkut(SitusKode.MW, FilterGabung(genre = listOf(romance))))
        assertFalse(
            situsIkut(SitusKode.MW, FilterGabung(query = "secret", genre = listOf(romance))),
        )
        // Hanya manhua -> Doujindesu absen.
        assertFalse(situsIkut(SitusKode.DJ, FilterGabung(jenis = setOf("manhua"))))
        assertTrue(situsIkut(SitusKode.DJ, FilterGabung(jenis = setOf("manhua", "manhwa"))))
    }

    @Test
    fun `seen set membuang dobel antar halaman`() {
        val seen = mutableSetOf<String>()
        val a = kartu(SitusKode.MW, "/komik/1-a", "Judul A", peringkat = 0)
        val b = kartu(SitusKode.MW, "/komik/2-b", "Judul B", peringkat = 1)
        val hal1 = gabungKartu(listOf(listOf(a, b)), SortGabung.TERBARU, seen)
        assertEquals(2, hal1.size)
        val hal2 = gabungKartu(listOf(listOf(a, b)), SortGabung.TERBARU, seen)
        assertEquals(0, hal2.size)
    }

    @Test
    fun `saring iklan tracker dan ikon dari reader`() {
        // Bentuk live Mangasusu: ikon + tracker + banner cdnfgo.xyz ikut
        // tertangkap #readerarea img di sela halaman asli cdn-2.uqni.net.
        val campuran = listOf(
            "https://mangasusuku.com/wp-content/themes/x/readerarea.svg",
            "https://cdnfgo.xyz/banner/iklan.gif",
            "https://cdn-2.uqni.net/chapter/1/01.jpg",
            "https://sstatic1.histats.com/0.gif",
            "https://cdn-2.uqni.net/chapter/1/02.jpg",
        )
        assertEquals(
            listOf(
                "https://cdn-2.uqni.net/chapter/1/01.jpg",
                "https://cdn-2.uqni.net/chapter/1/02.jpg",
            ),
            saringGambarReader(campuran),
        )
    }

    @Test
    fun `semua gambar dari host iklan tidak dibuang`() {
        // Chapter lama yang gambar aslinya memang di cdnfgo.xyz: daftar
        // harus utuh, probe/fallback yang menangani bila tak terjangkau.
        val semua = listOf(
            "https://cdnfgo.xyz/library/123/01.jpg",
            "https://cdnfgo.xyz/library/123/02.jpg",
        )
        assertEquals(semua, saringGambarReader(semua))
        // Ikon/tracker tetap dibuang walau sisanya host iklan.
        assertEquals(
            semua,
            saringGambarReader(
                listOf("https://mangasusuku.com/readerarea.svg") + semua,
            ),
        )
    }

    @Test
    fun `keputusan probe gambar`() {
        // Gagal koneksi/DNS (sinkhole 0.0.0.0) dan gambar hilang: lanjut.
        assertFalse(probeTerjangkau(null))
        assertFalse(probeTerjangkau(404))
        assertFalse(probeTerjangkau(410))
        // Host menjawab, termasuk 403: pakai sumber itu.
        assertTrue(probeTerjangkau(200))
        assertTrue(probeTerjangkau(206))
        assertTrue(probeTerjangkau(403))
        // Pilihan berurutan: sumber pertama gagal -> berikutnya yang jalan.
        assertEquals(1, pilihSumberProbe(listOf(null, 200, 200)))
        assertEquals(0, pilihSumberProbe(listOf(403, 200)))
        assertEquals(2, pilihSumberProbe(listOf(404, null, 200)))
        // Semua gagal -> sumber pertama, error aslinya yang tampil.
        assertEquals(0, pilihSumberProbe(listOf(null, 404, null)))
    }

    @Test
    fun `sort chapter terbanyak client side`() {
        val a = kartu(SitusKode.MW, "/komik/1-a", "Judul A", chapter = 10.0, peringkat = 0)
        val b = kartu(SitusKode.MW, "/komik/2-b", "Judul B", chapter = 200.0, peringkat = 1)
        val entri = gabungKartu(listOf(listOf(a, b)), SortGabung.CHAPTER)
        assertEquals("Judul B", entri.first().utama.judul)
    }
}
