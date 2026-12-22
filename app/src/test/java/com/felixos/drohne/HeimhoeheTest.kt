package com.felixos.drohne

import com.felixos.drohne.plan.LatLon
import com.felixos.drohne.plan.Terrain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Ablauf der Rückkehrhöhe rund um einen Tiefflug, mit erfundener Drohne: setzen, im Flug nachführen, Heimflug, zurücksetzen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class HeimhoeheTest {
    private val lat0 = 10.0; private val lon0 = 20.0; private val d = 0.0001
    private fun ort(r: Int, c: Int) = LatLon(lat0 - (r + 0.5) * d, lon0 + (c + 0.5) * d)
    private fun lade(hoch: Map<Pair<Int, Int>, Double>) = Terrain.loadForTest(lat0, lon0, d, d,
        Array(40) { DoubleArray(40) }, Array(40) { r -> DoubleArray(40) { c -> hoch[r to c] ?: 0.0 } })
    private val home = ort(20, 5)
    private val gesetzt = mutableListOf<Int>(); private var heimfluege = 0; private var sensoren = 0
    private var bestaetigt = true; private var jetzt = uhrStand; private var lage = Heimhoehe.Lage(false, false, false, null, null)
    private val warnungen = mutableListOf<String>()

    private var gelesen: Int? = 88; private var befehl = 0
    /** Antworten der Drohne, die noch ausstehen (nur wenn [spaet]). */
    private var spaet = false; private val offen = mutableListOf<(Boolean) -> Unit>()

    private fun app() = RuntimeEnvironment.getApplication()
    private companion object { var uhrStand = 1_000_000L }  // der Hüter ist ein Singleton, seine Uhr darf zwischen Tests nicht zurückspringen
    @Before fun auf() {
        app().getSharedPreferences("drohne", 0).edit().clear().commit(); Heimhoehe.init(app())
        Heimhoehe.schreiben = { h, _, done -> gesetzt += h; if (spaet) offen += done else done(bestaetigt) }
        Heimhoehe.lesen = { it(gelesen) }
        Heimhoehe.festStellen = { festGefragt++; it(festOk) }; Heimhoehe.heimfliegen = { heimfluege++ }; Heimhoehe.sensoren = { an, _ -> if (an) sensoren++ else sensorenAus++ }
        Heimhoehe.zustand = { lage }; Heimhoehe.uhr = { jetzt }; Heimhoehe.simuliert = { false }; Heimhoehe.planLaeuft = { false }; Heimhoehe.planOhneSensoren = { ohneSensoren }
        Heimhoehe.befehl = { befehl }; Heimhoehe.neuerBefehl = { ++befehl }
        Heimhoehe.hindernisse = { _, _, _ -> emptyList() }; Heimhoehe.log = {}; Heimhoehe.melden = { warnungen += it }
    }
    private var festGefragt = 0; private var festOk = true
    private var sensorenAus = 0; private var ohneSensoren = false
    @After fun zu() { uhrStand = jetzt + 100_000L; Terrain.loadForTest(0.0, 0.0, 1e-9, 1e-9, arrayOf(DoubleArray(1)), arrayOf(DoubleArray(1))) }

    private fun bei(p: LatLon, fliegt: Boolean = true, heim: LatLon = home) {
        lage = Heimhoehe.Lage(true, fliegt, fliegt, p, heim)
        jetzt += 1100; Heimhoehe.pruefen(lage)
    }
    private fun tiefSetzen(h: Int) { var ok = false; Heimhoehe.setzen(h, true, home) { ok = it }; assertTrue(ok) }

    @Test fun raisesInFlightButNeverAboveThirty() {
        lade(mapOf((20 to 15) to 20.0, (35 to 15) to 40.0)); tiefSetzen(24)
        bei(ort(20, 10)); assertEquals("Weg frei", listOf(24), gesetzt)
        bei(ort(20, 25)); assertEquals("28 m nötig", listOf(24, 28), gesetzt); assertEquals(28, Heimhoehe.tief)
        bei(ort(35, 25), heim = ort(35, 5)); assertFalse("ein Ausreißer allein warnt nicht", Heimhoehe.versperrt)
        bei(ort(35, 25), heim = ort(35, 5)); assertEquals("48 m nötig: nicht anheben", listOf(24, 28), gesetzt)
        assertTrue(Heimhoehe.versperrt); assertEquals(1, sensoren); assertTrue(warnungen.last().contains("needs 48 m"))
        bei(ort(35, 25), heim = ort(35, 5)); assertEquals("nur einmal warnen", 1, sensoren)
        ohneSensoren = true; bei(ort(20, 10)); assertFalse(Heimhoehe.versperrt); assertEquals("Plan ohne Erkennung läuft weiter", 1, sensorenAus)
    }

    @Test fun returnHomeWaitsForTheHeightAndIsRefusedWhenBlocked() {
        lade(mapOf((20 to 15) to 20.0, (35 to 15) to 40.0)); tiefSetzen(24)
        lage = Heimhoehe.Lage(true, true, true, ort(20, 25), home)
        bestaetigt = false; Heimhoehe.heim(); assertEquals("ohne Bestätigung kein Heimflug", 0, heimfluege)
        bestaetigt = true; Heimhoehe.heim(); assertEquals(1, heimfluege); assertEquals(28, gesetzt.last())
        bei(ort(35, 25), heim = ort(35, 5)); Heimhoehe.heim(); assertEquals("versperrt: schweben", 1, heimfluege)
    }

    @Test fun normalFlightsReturnAtOnce() { assertNull(Heimhoehe.tief); Heimhoehe.heim(); assertEquals(1, heimfluege); assertTrue(gesetzt.isEmpty()) }

    @Test fun normalHeightComesBackAfterLandingEvenAfterAnAppRestart() {
        lade(emptyMap()); tiefSetzen(24); Heimhoehe.init(app()); assertEquals("überlebt den Neustart", 24, Heimhoehe.tief)
        repeat(20) { bei(home, fliegt = false) }; assertEquals("nicht vor 30 s am Boden", listOf(24), gesetzt)
        bestaetigt = false; repeat(12) { bei(home, fliegt = false) }; assertEquals(24, Heimhoehe.tief)
        bestaetigt = true; repeat(20) { bei(home, fliegt = false) }; assertEquals("nie niedriger als vor dem Tiefflug", 88, gesetzt.last()); assertNull(Heimhoehe.tief)
    }

    @Test fun unconfirmedLowHeightStillCountsAsLow() { bestaetigt = false; Heimhoehe.setzen(24, true, home) {}; assertEquals(24, Heimhoehe.tief) }

    @Test fun aFailedWriteKeepsTheLowerHeightUntilConfirmed() {
        lade(mapOf((20 to 15) to 20.0)); tiefSetzen(20); bestaetigt = false; Heimhoehe.setzen(28, true, null) {}
        lage = Heimhoehe.Lage(true, true, true, ort(20, 25), home)
        Heimhoehe.heim(); assertEquals("auf der Drohne können noch 20 m stehen", 0, heimfluege)
        bestaetigt = true; Heimhoehe.heim(); assertEquals(1, heimfluege)
    }

    @Test fun aFailedFirstLowWriteDoesNotFlyHomeAtTheOldHighOne() {
        lade(emptyMap()); bestaetigt = false; Heimhoehe.setzen(24, true, home) {}
        lage = Heimhoehe.Lage(true, true, true, ort(20, 25), home)
        Heimhoehe.heim(); assertEquals("es könnten noch 88 m gelten", 0, heimfluege)
        bestaetigt = true; bei(ort(20, 25)); jetzt += 4000; bei(ort(20, 25)); Heimhoehe.heim(); assertEquals(1, heimfluege); assertEquals(24, gesetzt.last())
    }

    @Test fun aResetStillRunningCannotEraseTheNextLowFlight() {
        lade(emptyMap()); tiefSetzen(24); spaet = true
        lage = Heimhoehe.Lage(true, false, false, home, home); Heimhoehe.zuruecksetzen {}
        var ok: Boolean? = null; Heimhoehe.setzen(24, true, home) { ok = it }
        assertEquals("wartet, bis das Zurücksetzen fertig ist", listOf(24, 88), gesetzt)
        offen.removeAt(0)(true); assertEquals(listOf(24, 88, 24), gesetzt); assertEquals(24, Heimhoehe.tief)
        offen.removeAt(0)(true); assertEquals(true, ok); assertEquals(24, Heimhoehe.tief)
    }

    @Test fun anotherCommandCancelsAWaitingReturn() {
        lade(mapOf((20 to 15) to 20.0)); tiefSetzen(24); spaet = true; lage = Heimhoehe.Lage(true, true, true, ort(20, 25), home)
        var e: Heimhoehe.Ergebnis? = null; Heimhoehe.heim { e = it }; befehl++   // Stick bewegt
        offen.removeAt(0)(true); assertEquals(0, heimfluege); assertEquals(Heimhoehe.Ergebnis.ABGEBROCHEN, e)
    }

    @Test fun theWayHomeIsCheckedAgainAfterTheHeightIsConfirmed() {
        lade(mapOf((20 to 15) to 20.0, (35 to 15) to 40.0)); tiefSetzen(24); spaet = true; lage = Heimhoehe.Lage(true, true, true, ort(20, 25), home)
        var e: Heimhoehe.Ergebnis? = null; Heimhoehe.heim { e = it }
        lage = Heimhoehe.Lage(true, true, true, ort(35, 25), ort(35, 5)); offen.removeAt(0)(true)
        assertEquals(0, heimfluege); assertEquals(Heimhoehe.Ergebnis.VERSPERRT, e); assertEquals("Sensoren an", 1, sensoren)
    }

    @Test fun aRefusedReturnStopsTheLandingHelperUntilAReturnStarts() {
        lade(mapOf((35 to 15) to 40.0)); tiefSetzen(24); Heimhoehe.heimflugVerweigert = false
        lage = Heimhoehe.Lage(true, true, true, ort(35, 25), ort(35, 5)); Heimhoehe.heim(); assertTrue(Heimhoehe.heimflugVerweigert)
        lage = Heimhoehe.Lage(true, true, true, ort(20, 25), home); Heimhoehe.heim(); assertFalse(Heimhoehe.heimflugVerweigert); assertEquals(1, heimfluege)
    }

    @Test fun aLowFlightAsksForAFixedReturnHeightAndWarnsWithoutIt() {
        lade(emptyMap()); festOk = false; lage = Heimhoehe.Lage(true, false, false, home, home)
        var ok: Boolean? = null; Heimhoehe.setzen(24, true, home) { ok = it }; assertEquals(false, ok)
        assertEquals(1, festGefragt); assertEquals(1, warnungen.size); assertTrue("erster Start wird aufgehalten", gesetzt.isEmpty()); assertNull(Heimhoehe.tief)
        tiefSetzen(24); assertEquals("zweiter Druck gilt", listOf(24), gesetzt)
        festOk = true; tiefSetzen(24); tiefSetzen(24); assertEquals("einmal bestätigt reicht je Verbindung", 3, festGefragt)
        Heimhoehe.setzen(60, false, null) {}; assertEquals("normale Flüge fragen nicht", 3, festGefragt)
    }

    @Test fun aCancelledStartWritesNothing() {
        lade(emptyMap()); var gilt = true; Heimhoehe.lesen = { gilt = false; it(88) }
        var ok: Boolean? = null; Heimhoehe.setzen(24, true, home, gilt = { gilt }) { ok = it }
        assertEquals(false, ok); assertTrue(gesetzt.isEmpty()); assertNull(Heimhoehe.tief)
    }
}
