package com.felixos.drohne.plan

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Erfundener Hafen: 40 x 40 Zellen à ~10 m, alles Wasser auf 0 m; einzelne Zellen werden je Test hochgesetzt. */
class TiefflugTest {
    private val lat0 = 10.0; private val lon0 = 20.0; private val d = 0.0001
    private fun ort(r: Int, c: Int) = LatLon(lat0 - (r + 0.5) * d, lon0 + (c + 0.5) * d)
    private fun lade(hoch: Map<Pair<Int, Int>, Double> = emptyMap()) = Terrain.loadForTest(lat0, lon0, d, d,
        Array(40) { DoubleArray(40) }, Array(40) { r -> DoubleArray(40) { c -> hoch[r to c] ?: 0.0 } })
    private val home = ort(20, 5)
    private fun plan(h: Double = 20.0, transit: Double? = 25.0, obstacles: List<Obstacle> = emptyList()) =
        Mission(name = "tief", waypoints = listOf(Waypoint(ort(10, 30), h), Waypoint(ort(30, 30), h)), transitHeightM = transit, obstacles = obstacles)
    private fun haus(r: Int, c: Int, h: Double) = Obstacle("Haus", h, listOf(ort(r, c), ort(r, c + 1), ort(r + 1, c + 1), ort(r + 1, c)))
    @After fun weg() = Terrain.loadForTest(0.0, 0.0, 1e-9, 1e-9, arrayOf(DoubleArray(1)), arrayOf(DoubleArray(1)))

    @Test fun onlyPlansThatAskForItAreLow() {
        assertTrue(Tiefflug.gewollt(plan(), 0.0))
        assertFalse("ohne eigene Transithöhe gilt 30 m", Tiefflug.gewollt(plan(transit = null), 0.0))
        assertTrue("30 m ausdrücklich", Tiefflug.gewollt(plan(transit = 30.0), 0.0)); assertFalse(Tiefflug.gewollt(plan(transit = 30.5), 0.0))
        assertFalse("ein Punkt über 30 m", Tiefflug.gewollt(plan(h = 40.0), 0.0))
        assertFalse("Balkonstart", Tiefflug.gewollt(plan(), 9.0))
    }

    @Test fun openWaterKeepsThePlanHeight() {
        lade(); val e = Tiefflug.rechnen(plan(), home)
        assertNull(e.ablehnung); assertEquals(25.0, e.transitM, 0.0); assertEquals(25.0, e.heimflugM, 0.0)
        val tief = Tiefflug.rechnen(plan(h = 10.0, transit = 5.0), home)
        assertEquals(15.0, tief.transitM, 0.0); assertEquals("DJI geht nicht unter 20 m", 20.0, tief.heimflugM, 0.0)
    }

    @Test fun tallBuildingAwayFromEveryWayHomeDoesNotRaiseTheReturn() {
        lade(); val e = Tiefflug.rechnen(plan(obstacles = listOf(haus(2, 5, 76.0))), home)
        assertNull(e.ablehnung); assertEquals(25.0, e.heimflugM, 0.0)
    }

    @Test fun obstacleOnTheWayHomeRaisesTheReturnOrRejectsThePlan() {
        lade(mapOf((20 to 15) to 20.0))   // nur vom Stück ZWISCHEN den Punkten liegt der Heimweg darüber
        val e = Tiefflug.rechnen(plan(), home); assertNull(e.ablehnung); assertEquals(28.0, e.heimflugM, 0.0)
        lade(mapOf((20 to 15) to 40.0))
        assertTrue(Tiefflug.rechnen(plan(), home).ablehnung!!.contains("needs 48 m"))
        lade(); assertTrue(Tiefflug.rechnen(plan(obstacles = listOf(haus(20, 15, 76.0))), home).ablehnung!!.contains("needs 84 m"))
    }

    @Test fun obstacleBesideTheLineCountsWithinTheMargin() {
        lade(mapOf((21 to 6) to 20.0)); assertEquals("eine Zelle neben dem Heimweg", 28.0, Tiefflug.rechnen(plan(), home).heimflugM, 0.0)
    }

    @Test fun holesInTheHeightDataRejectThePlan() {
        lade(mapOf((20 to 15) to Terrain.NODATA / 10.0))   // nur auf einem Heimweg, nicht auf der Strecke
        assertTrue(Tiefflug.rechnen(plan(), home).ablehnung!!.contains("way home"))
        lade(mapOf((20 to 30) to Terrain.NODATA / 10.0))
        assertTrue(Tiefflug.rechnen(plan(), home).ablehnung!!.contains("whole route"))
        lade(); assertTrue(Tiefflug.rechnen(plan(), LatLon(11.0, 20.0)).ablehnung!!.contains("start point"))
    }

    @Test fun pointsAtExactlyThirtyMetresAreStillLow() {
        assertTrue(Tiefflug.gewollt(plan(h = 30.0), 0.0)); assertFalse(Tiefflug.gewollt(plan(h = 30.1), 0.0))
    }

    @Test fun startingInFlightChecksTheWayHomeFromTheDroneItself() {
        lade(mapOf((5 to 5) to 40.0))   // steht nur zwischen der Drohne und dem Start
        assertNull(Tiefflug.rechnen(plan(), home).ablehnung)
        assertTrue(Tiefflug.rechnen(plan(), home, von = ort(1, 5)).ablehnung!!.contains("needs 48 m"))
    }

    @Test fun needFromOnePlaceFollowsTheRealHomePoint() {
        lade(mapOf((20 to 15) to 20.0))
        assertEquals(28.0, Tiefflug.bedarf(ort(20, 30), home, home, emptyList())!!, 0.0)
        assertEquals("Heimpunkt gewandert, Weg jetzt frei", 8.0, Tiefflug.bedarf(ort(20, 30), ort(35, 30), home, emptyList())!!, 0.0)
        assertNull(Tiefflug.bedarf(LatLon(11.0, 20.0), home, home, emptyList()))
    }

    @Test fun returnHeightIsNeverRaisedAboveThirty() {
        assertEquals(Tiefflug.Heimweg.Frei, Tiefflug.heimweg(24.0, 24))
        assertEquals(Tiefflug.Heimweg.Anheben(25), Tiefflug.heimweg(24.1, 24))
        assertEquals(Tiefflug.Heimweg.Anheben(30), Tiefflug.heimweg(30.0, 24))
        assertEquals(Tiefflug.Heimweg.Versperrt(31), Tiefflug.heimweg(30.1, 24))
        assertEquals("Datenloch ist nicht frei", Tiefflug.Heimweg.Versperrt(null), Tiefflug.heimweg(null, 30))
    }

    @Test fun theCheckedStripIsWiderThanTheHomeTolerance() {
        assertTrue(Tiefflug.BREITE_M >= Obstacles.MARGIN_M + Tiefflug.HEIM_TOLERANZ_M)
    }

    @Test fun normalReturnHeightAfterALowFlight() {
        lade()
        assertEquals("Umkreis ragt über die Daten hinaus", 60, Tiefflug.normalHoeheM(home, emptyList()))
        assertEquals(84, Tiefflug.normalHoeheM(home, listOf(haus(2, 5, 76.0))))
        assertEquals(120, Tiefflug.normalHoeheM(home, listOf(haus(2, 5, 200.0))))
        assertEquals("ohne Höhendaten", 60, Tiefflug.normalHoeheM(LatLon(11.0, 20.0), emptyList())); assertEquals(60, Tiefflug.normalHoeheM(null, emptyList()))
    }

    @Test fun driftOffTheCheckedLineIsNoAlarm() {
        // Silo knapp außerhalb der geplanten 12 m; 3 m Abdrift darf den Heimweg nicht sperren.
        val m = Math.toRadians(10.0).let { Math.cos(it) * 111_320.0 }
        val p = ort(20, 30); val drift = LatLon(p.lat - 3 / 110_540.0, p.lon); val ab = LatLon(home.lat - 13.0 / 110_540.0, home.lon + 100 / m)
        val silo = Obstacle("Silo", 60.0, listOf(ab, LatLon(ab.lat, ab.lon + 10 / m), LatLon(ab.lat - 10 / 110_540.0, ab.lon + 10 / m), LatLon(ab.lat - 10 / 110_540.0, ab.lon)))
        lade()
        assertNull(Tiefflug.rechnen(Mission(name = "s", waypoints = listOf(Waypoint(p, 20.0), Waypoint(ort(19, 30), 20.0)), transitHeightM = 25.0, obstacles = listOf(silo)), home).ablehnung)
        assertEquals(Tiefflug.Heimweg.Frei, Tiefflug.heimweg(Tiefflug.bedarf(drift, home, home, listOf(silo)), 25))
    }

    @Test fun normalReturnHeightSeesHillsAndTrees() {
        lade(mapOf((10 to 10) to 42.0)); assertEquals(60, Tiefflug.normalHoeheM(home, emptyList()))   // Datenlöcher am Rand: mindestens 60
        lade(mapOf((10 to 10) to 70.0)); assertEquals(78, Tiefflug.normalHoeheM(home, emptyList()))
    }
}
