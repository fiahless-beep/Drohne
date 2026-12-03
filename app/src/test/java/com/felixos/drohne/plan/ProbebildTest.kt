package com.felixos.drohne.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbebildTest {
    private fun wp(i: Int, video: Int = 0, yaw: Double? = 90.0, pitch: Double = -20.0) = Waypoint(LatLon(38.9 + i * 0.0002, -9.38), 20.0, gimbalPitchDeg = pitch, takePhoto = false, headingDeg = yaw, video = video)
    private val plan = Mission(name = "film", waypoints = listOf(wp(0), wp(1, 1), wp(2), wp(3, 2), wp(4, 1, yaw = 350.0), wp(5, 2, yaw = null)), probebild = true)

    @Test fun antwortWirdGelesenUndBegrenzt() {
        val k = Probebild.lesen("Sure: {\"turn\": -40, \"tilt\": 99, \"why\": \"house is cut off left\"}")
        assertEquals(-25.0, k.drehGrad, 0.0); assertEquals(15.0, k.neigGrad, 0.0); assertTrue(k.noetig)
        assertEquals("house is cut off left", k.grund)
    }

    @Test fun unlesbaresHeisstKeineKorrektur() {
        for (a in listOf(null, "", "looks fine", "{turn: nope}", "{\"turn\": \"x\"}")) assertFalse("$a", Probebild.lesen(a).noetig)
        assertFalse(Probebild.lesen("{\"turn\": 1, \"tilt\": -1.5}").noetig)
    }

    @Test fun restKorrigiertNurDieseFahrtUndLaesstDieStreckeStehen() {
        val r = Probebild.rest(plan, 1, Probebild.Korrektur(10.0, -5.0, ""))
        assertEquals(5, r.waypoints.size); assertTrue(r.startFromCurrent); assertTrue(r.probebild)
        assertEquals(plan.waypoints.drop(1).map { it.pos to it.heightM }, r.waypoints.map { it.pos to it.heightM })
        assertEquals(listOf(100.0, 100.0, 100.0), r.waypoints.take(3).map { it.headingDeg })
        assertEquals(listOf(-25.0, -25.0, -25.0), r.waypoints.take(3).map { it.gimbalPitchDeg })
        assertEquals(350.0, r.waypoints[3].headingDeg!!, 0.0); assertEquals(-20.0, r.waypoints[3].gimbalPitchDeg, 0.0)
    }

    @Test fun drehungLaeuftUeberNordUndNeigungBleibtImBereich() {
        val r = Probebild.rest(plan, 4, Probebild.Korrektur(20.0, 15.0, ""))
        assertEquals(10.0, r.waypoints[0].headingDeg!!, 1e-9)
        assertEquals(null, r.waypoints[1].headingDeg)
        assertEquals(-5.0, r.waypoints[0].gimbalPitchDeg, 0.0)
        assertEquals(0.0, Probebild.rest(plan.copy(waypoints = listOf(wp(0, 1, pitch = -8.0), wp(1, 2))), 0, Probebild.Korrektur(0.0, 15.0, "")).waypoints[0].gimbalPitchDeg, 0.0)
    }
}
