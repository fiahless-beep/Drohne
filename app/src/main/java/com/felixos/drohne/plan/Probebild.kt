package com.felixos.drohne.plan

import org.json.JSONObject

/**
 * Probebild vor jeder Kamerafahrt (Felix 3.12.2026: „den Plan dynamisch anpassen, auf Basis dessen, was du siehst“).
 * Die Drohne schwebt am Anfang einer Fahrt, Claude sieht ein Standbild und korrigiert nur das Zielen der Kamera:
 * Blickrichtung und Neigung. Die Strecke bleibt, wie sie geprüft wurde; deshalb braucht die Korrektur keine neue Wächterprüfung
 * der Höhen, und ein Fehler von Claude kann die Drohne nirgends hinlenken.
 */
object Probebild {
    const val MAX_DREH = 25.0
    const val MAX_NEIG = 15.0
    /** Kleiner als das lohnt kein neuer Upload. */
    const val SCHWELLE = 2.0

    data class Korrektur(val drehGrad: Double, val neigGrad: Double, val grund: String) {
        val noetig get() = kotlin.math.abs(drehGrad) >= SCHWELLE || kotlin.math.abs(neigGrad) >= SCHWELLE
    }

    const val SYSTEM = "You are the camera operator of a small camera drone. The drone hovers at the first point of a camera move and is about to start recording video. " +
        "You see the live frame exactly as the recording would begin. You may only re-aim the camera: turn left/right and tilt up/down. You cannot move the drone. " +
        "Judge the framing like a cinematographer: is the subject in the frame and well placed, is too much sky or too much ground in the picture, is the horizon where it should be. " +
        "The drone keeps aiming with the same offset for the whole move, so correct only what is clearly off; small imperfections stay. " +
        "Answer with one JSON object and nothing else: {\"turn\": degrees, \"tilt\": degrees, \"why\": \"one short sentence\"}. " +
        "turn: positive turns the camera to the right, negative to the left, at most 25. tilt: positive tilts the camera up, negative down, at most 15. " +
        "The frame is about 70 degrees wide and 40 degrees high: moving the subject by a quarter of the frame width needs a turn of about 17 degrees. " +
        "If the framing is good, answer with turn 0 and tilt 0. If you cannot see the subject at all, answer 0 and 0 and say so."

    fun frage(motiv: String, fahrt: Int, fahrten: Int, neigung: Double, hoeheM: Double) =
        "Camera move $fahrt of $fahrten. Subject and intention: ${motiv.ifBlank { "the property in the middle of the scene" }}\n" +
        "Camera tilt now: ${neigung.toInt()} degrees (0 = horizon, -90 = straight down). Height above the start point: ${hoeheM.toInt()} m."

    /** Antwort lesen; alles Unlesbare heißt „keine Korrektur“. Werte werden begrenzt. */
    fun lesen(antwort: String?): Korrektur {
        val roh = antwort ?: return Korrektur(0.0, 0.0, "no answer")
        val a = roh.indexOf('{'); val b = roh.lastIndexOf('}')
        if (a < 0 || b <= a) return Korrektur(0.0, 0.0, "answer not readable")
        return try {
            val j = JSONObject(roh.substring(a, b + 1))
            val d = j.optDouble("turn", 0.0); val n = j.optDouble("tilt", 0.0)
            if (d.isNaN() || n.isNaN()) Korrektur(0.0, 0.0, "answer not readable")
            else Korrektur(d.coerceIn(-MAX_DREH, MAX_DREH), n.coerceIn(-MAX_NEIG, MAX_NEIG), j.optString("why").take(160))
        } catch (_: Throwable) { Korrektur(0.0, 0.0, "answer not readable") }
    }

    /**
     * Rest des Plans ab dem Fahrtanfang [ab] mit korrigiertem Zielen für genau diese Fahrt (bis einschließlich ihres Stopp-Punkts).
     * Punkte ohne feste Blickrichtung bleiben unverändert in der Richtung (dort zeigt die Drohne in Flugrichtung).
     * Positionen, Höhen und alle späteren Fahrten bleiben, wie sie sind.
     */
    fun rest(m: Mission, ab: Int, k: Korrektur): Mission {
        val ende = (ab until m.waypoints.size).firstOrNull { it > ab && m.waypoints[it].video == 2 } ?: (m.waypoints.size - 1)
        val wps = m.waypoints.drop(ab).mapIndexed { i, w ->
            if (ab + i > ende) w
            else w.copy(gimbalPitchDeg = (w.gimbalPitchDeg + k.neigGrad).coerceIn(-90.0, 0.0), headingDeg = w.headingDeg?.let { ((it + k.drehGrad) % 360 + 360) % 360 })
        }
        return m.copy(name = m.name.removeSuffix("-rest") + "-rest", waypoints = wps, startFromCurrent = true, hoverAtEnd = false)
    }
}
