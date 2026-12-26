package io.github.haigerman.hyperradio

import io.github.haigerman.hyperradio.data.Category
import io.github.haigerman.hyperradio.data.Presets
import io.github.haigerman.hyperradio.data.RadioRepository
import io.github.haigerman.hyperradio.data.hostOf
import io.github.haigerman.hyperradio.data.isValidStreamUrl
import io.github.haigerman.hyperradio.playback.StreamResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StationTest {

    @Test
    fun presetsAreValid() {
        assertEquals(14, Presets.all.size)
        assertEquals(Presets.all.size, Presets.all.map { it.id }.toSet().size)
        Presets.all.forEach { s ->
            assertTrue(s.urls.isNotEmpty())
            s.urls.forEach { assertTrue("${s.name}: $it", isValidStreamUrl(it)) }
        }
    }

    @Test
    fun urlValidation() {
        assertTrue(isValidStreamUrl("https://example.com/stream"))
        assertTrue(isValidStreamUrl("  http://1.2.3.4:8000/live.mp3 "))
        assertFalse(isValidStreamUrl("example.com/stream"))
        assertFalse(isValidStreamUrl("ftp://example.com/x"))
        assertFalse(isValidStreamUrl(""))
        assertEquals("stream.example.com", hostOf("https://www.stream.example.com/x"))
    }

    @Test
    fun customStationsRoundTrip() {
        val a = RadioRepository.customStation("1", " Mein Sender ", " https://example.com/a.mp3 ")
        val b = RadioRepository.customStation("2", "Zwei", "http://example.org/b.pls")
        val decoded = RadioRepository.decodeCustom(RadioRepository.encodeCustom(listOf(a, b)))
        assertEquals(listOf(a, b), decoded)
        assertEquals("Mein Sender", decoded[0].name)
        assertEquals("https://example.com/a.mp3", decoded[0].urls.single())
        assertTrue(decoded.all { it.custom })
        assertEquals(emptyList<Any>(), RadioRepository.decodeCustom("kaputt"))
    }

    @Test
    fun playlistParsing() {
        assertTrue(StreamResolver.looksLikePlaylist("http://x.de/live.m3u?foo=1"))
        assertTrue(StreamResolver.looksLikePlaylist("http://x.de/LIVE.PLS"))
        assertFalse(StreamResolver.looksLikePlaylist("http://x.de/live.m3u8"))
        assertTrue(StreamResolver.isHls("http://x.de/live.m3u8"))

        val m3u = "#EXTM3U\n#EXTINF:-1,Radio\n\nhttp://stream.x.de/live.mp3\nhttp://backup\n"
        assertEquals("http://stream.x.de/live.mp3", StreamResolver.parsePlaylist(m3u))
        val pls = "[playlist]\nNumberOfEntries=1\nFile1=https://stream.x.de/a.aac\nTitle1=Radio\n"
        assertEquals("https://stream.x.de/a.aac", StreamResolver.parsePlaylist(pls))
        assertNull(StreamResolver.parsePlaylist("<html>nope</html>"))
    }
}

class StationOrderTest {
    private fun st(id: String) = io.github.haigerman.hyperradio.data.Station(id, id, listOf("http://x/$id"), "", "📻")

    @Test
    fun appliesSavedOrderAndAppendsNewStations() {
        val stations = listOf(st("a"), st("b"), st("c"), st("new"))
        val ordered = RadioRepository.applyOrder(stations, listOf("c", "a", "gone", "b"))
        assertEquals(listOf("c", "a", "b", "new"), ordered.map { it.id })
        assertEquals(stations, RadioRepository.applyOrder(stations, emptyList()))
    }

    @Test
    fun newPresetLandsAtItsPlaceEvenWithCustomOrder() {
        val custom = RadioRepository.customStation("1", "Mein", "http://x/m")
        val stations = listOf(st("kexp"), st("a"), st("b"), st("c"), custom)
        // gespeicherte Reihenfolge aus der Zeit vor dem neuen Sender
        val ordered = RadioRepository.applyOrder(stations, listOf("c", custom.id, "a", "b"))
        assertEquals(listOf("kexp", "c", custom.id, "a", "b"), ordered.map { it.id })
    }

    @Test
    fun categoriesAsRequested() {
        val byCat = Presets.all.groupBy({ it.categoryId }, { it.id })
        assertEquals(listOf("kexp", "bob-live", "bob-grunge", "virgin", "1fm-blues", "starfm-bluesrock"), byCat[Category.ROCK_ID])
        assertEquals(listOf("smooth-jazz", "lofi-hiphop"), byCat[Category.WORK_ID])
        assertEquals(listOf("bayern1"), byCat[Category.OTHER_ID])
        assertEquals(listOf("rp-main", "rp-mellow", "rp-rock"), byCat[Category.PARADISE_ID])
        assertEquals(listOf("faz-fruehdenker", "tagesschau"), byCat[Category.PODCASTS_ID])
        assertTrue(Presets.all.filter { it.categoryId == Category.PODCASTS_ID }.all { it.podcast })
    }

    @Test
    fun arrangeGroupsByCategoryKeepingOrder() {
        val custom = RadioRepository.customStation("1", "Mein Rock", "http://x/m", Category.ROCK_ID)
        val list = listOf(st("o1"), Presets.all.first { it.id == "smooth-jazz" }, custom, Presets.all.first { it.id == "kexp" })
        assertEquals(listOf(custom.id, "kexp", "smooth-jazz", "o1"), RadioRepository.arrange(list).map { it.id })
        // Kategorie eigener Sender wird gespeichert
        val decoded = RadioRepository.decodeCustom(RadioRepository.encodeCustom(listOf(custom)))
        assertEquals(Category.ROCK_ID, decoded.single().categoryId)
        // alte Einträge ohne Kategorie landen bei "Übrige"
        assertEquals(Category.OTHER_ID, RadioRepository.decodeCustom("[{\"id\":\"custom-9\",\"name\":\"A\",\"url\":\"http://a/b\"}]").single().categoryId)
    }

    @Test
    fun newLastPresetGoesToTheVeryEnd() {
        val custom = RadioRepository.customStation("1", "Mein", "http://x/m")
        val stations = listOf(st("a"), st("b"), st("space"), custom)
        val ordered = RadioRepository.applyOrder(stations, listOf("b", custom.id, "a"))
        assertEquals(listOf("b", custom.id, "a", "space"), ordered.map { it.id })
    }
}

/** Löschen, Rückgängig, Kategorien – über das (nicht initialisierte, also nur im Speicher arbeitende) Repository. */
class StationEditingTest {
    private fun ids(cat: String) = RadioRepository.stations.value.filter { it.categoryId == cat }.map { it.id }

    @Test
    fun deleteUndoMoveAndCategories() {
        val r = RadioRepository
        val before = r.stations.value.map { it.id }

        // löschen + rückgängig
        r.deleteStation("bob-grunge")
        assertNull(r.find("bob-grunge"))
        assertEquals(1, r.hiddenCount.value)
        r.undoDelete()
        assertEquals(before, r.stations.value.map { it.id })
        assertEquals(0, r.hiddenCount.value)

        // löschen + wiederherstellen
        r.deleteStation("virgin")
        r.restoreHiddenPresets()
        assertEquals(before, r.stations.value.map { it.id })

        // in andere Kategorie verschieben → dort ans Ende
        r.setStationCategory("bayern1", Category.ROCK_ID)
        assertEquals(listOf("kexp", "bob-live", "bob-grunge", "virgin", "1fm-blues", "starfm-bluesrock", "bayern1"), ids(Category.ROCK_ID))

        // neue Kategorie kommt vor "Übrige", Sender hinein, Kategorie löschen → Sender nach "Übrige"
        val sport = r.addCategory(" Sport ", "🏃")
        assertEquals("Sport", sport.title)
        assertEquals(
            listOf(Category.ROCK_ID, Category.WORK_ID, Category.PARADISE_ID, Category.PODCASTS_ID, sport.id, Category.OTHER_ID),
            r.categories.value.map { it.id },
        )
        r.setStationCategory("kexp", sport.id)
        assertEquals(listOf("kexp"), ids(sport.id))
        r.moveCategory(sport.id, -4)
        assertEquals(sport.id, r.categories.value.first().id)
        assertEquals("kexp", r.stations.value.first().id) // Liste folgt der Kategorie-Reihenfolge
        r.deleteCategory(sport.id)
        assertEquals(Category.defaults.map { it.id }, r.categories.value.map { it.id })
        assertEquals(Category.OTHER_ID, r.find("kexp")!!.categoryId)

        // "Übrige" lässt sich nicht löschen
        r.deleteCategory(Category.OTHER_ID)
        assertTrue(r.categories.value.any { it.isFallback })

        // eigene Sender löschen
        val mine = r.addCustom("Mein", "http://x/y", Category.WORK_ID)
        assertEquals(mine.id, ids(Category.WORK_ID).last())
        r.deleteStation(mine.id)
        assertNull(r.find(mine.id))
        assertEquals(0, r.hiddenCount.value)
    }

    @Test
    fun newDefaultCategoryIsAddedOnceBeforeOther() {
        val old = listOf(Category("rock", "Rock", "🎸"), Category("c-1", "Sport", "🏃"), Category("other", "Übrige", "📻"))
        // Update: "Paradise" war noch nie da → wird vor "Übrige" eingefügt
        val updated = RadioRepository.addNewDefaults(old, setOf("rock", "work", "other"))
        assertEquals(listOf("rock", "c-1", Category.PARADISE_ID, Category.PODCASTS_ID, "other"), updated.map { it.id })
        // vom Nutzer gelöscht ("work", "paradise" bekannt) → kommt nicht zurück
        assertEquals(old, RadioRepository.addNewDefaults(old, Category.defaults.map { it.id }.toSet()))
    }

    @Test
    fun categoriesSurviveSaving() {
        val cats = Category.defaults + Category("c-1", "Sport", "🏃")
        assertEquals(cats, RadioRepository.decodeCategories(RadioRepository.encodeCategories(cats)))
        // ohne "Übrige" gespeichert → wird ergänzt
        val noOther = RadioRepository.decodeCategories(RadioRepository.encodeCategories(listOf(Category("c-1", "Sport", "🏃"))))
        assertTrue(noOther.any { it.isFallback })
        assertEquals(Category.defaults, RadioRepository.decodeCategories(null))
    }
}

class SpeakerStoreTest {
    private val s = 1000L

    @Test
    fun startRuleAfter30Seconds() {
        val st = io.github.haigerman.hyperradio.data.SpeakerStore
        assertTrue(st.shouldStart(100 * s, null, null))                     // erste Verbindung
        assertTrue(st.shouldStart(300 * s, lastDisconnect = 200 * s, lastStart = 10 * s)) // 100 s getrennt
        assertFalse(st.shouldStart(220 * s, lastDisconnect = 200 * s, lastStart = 10 * s)) // nur 20 s getrennt
        assertFalse(st.shouldStart(30 * s, lastDisconnect = null, lastStart = 10 * s))     // gerade erst gestartet
    }

    @Test
    fun resumesOnHandoverOnlyIfRadioWasPlaying() {
        val st = io.github.haigerman.hyperradio.data.SpeakerStore
        assertTrue(st.shouldResumeOnHandover(otherConnected = true, msSincePlaying = 2_000))
        assertFalse(st.shouldResumeOnHandover(otherConnected = false, msSincePlaying = 2_000))  // kein anderer Lautsprecher
        assertFalse(st.shouldResumeOnHandover(otherConnected = true, msSincePlaying = 120_000)) // war schon pausiert
        assertFalse(st.shouldResumeOnHandover(otherConnected = true, msSincePlaying = null))
    }

    @Test
    fun speakersRoundTrip() {
        val st = io.github.haigerman.hyperradio.data.SpeakerStore
        val list = listOf(io.github.haigerman.hyperradio.data.Speaker("AA:BB:CC:DD:EE:FF", "JBL Flip 6", 3))
        assertEquals(list, st.decode(st.encode(list)))
        assertEquals("AA:BB:CC:00:11:22", st.normalize(" aa:bb:cc:00:11:22 "))
        assertEquals(emptyList<Any>(), st.decode("kaputt"))
    }
}

class CellularFallbackTest {
    private val fb = io.github.haigerman.hyperradio.playback.CellularFallback

    @Test
    fun fallsBackOnlyOnWifiWhenStalledOrFailing() {
        assertTrue(fb.shouldFallBack(enabled = true, onWifi = true, alreadyRequested = false, stalledMs = 9_000, error = false))
        assertTrue(fb.shouldFallBack(enabled = true, onWifi = true, alreadyRequested = false, stalledMs = 0, error = true))
        assertFalse(fb.shouldFallBack(enabled = true, onWifi = true, alreadyRequested = false, stalledMs = 3_000, error = false)) // kurzes Puffern
        assertFalse(fb.shouldFallBack(enabled = true, onWifi = false, alreadyRequested = false, stalledMs = 20_000, error = true)) // schon Mobilfunk
        assertFalse(fb.shouldFallBack(enabled = false, onWifi = true, alreadyRequested = false, stalledMs = 20_000, error = true)) // abgeschaltet
        assertFalse(fb.shouldFallBack(enabled = true, onWifi = true, alreadyRequested = true, stalledMs = 20_000, error = true)) // läuft schon
    }
}
