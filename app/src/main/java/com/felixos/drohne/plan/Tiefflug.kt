package com.felixos.drohne.plan

import kotlin.math.ceil
import kotlin.math.max

/**
 * Pläne, die ganz unter 30 m bleiben sollen (Felix 22.12.2026, Hafen Marvila: „geh unter 30 Meter“).
 * Sonst steigt die App immer auf mindestens 30 m und legt die Heimflughöhe über das höchste Gebäude im Umkreis von 300 m,
 * am Hafen 88 m. Hier zählt nur, was auf den Heimwegen wirklich steht. Dafür muss das Höhenmodell jeden Meter kennen;
 * fehlt etwas oder reicht die Höhe nicht, wird der Plan abgelehnt und nie still höher geflogen. Kräne und Schiffe, die
 * nach der Messung kamen, kennt das Modell nicht: das bleibt Sache des Plans und der Augen.
 */
object Tiefflug {
    /** Darüber ist es kein Tiefflug, dann gelten die alten Regeln. */
    const val GRENZE_M = 30.0
    /** Tiefer als das wird nie angeflogen; die DJI-Heimflughöhe geht nicht unter 20 m. */
    const val MIN_TRANSIT_M = 15.0
    const val MIN_HEIMFLUG_M = 20.0

    class Ergebnis(val transitM: Double, val heimflugM: Double, val ablehnung: String?)

    /** Will der Plan ganz unter der Grenze bleiben? Nur vom Boden aus: Balkonstarts behalten ihre Regeln. */
    fun gewollt(m: Mission, aboveGroundM: Double): Boolean =
        aboveGroundM <= 0.1 && (m.transitHeightM ?: GRENZE_M) < GRENZE_M && m.waypoints.all { it.heightM < GRENZE_M }

    fun rechnen(m: Mission, home: LatLon): Ergebnis {
        val transit = max(MIN_TRANSIT_M, m.transitHeightM ?: GRENZE_M)
        fun nein(warum: String) = Ergebnis(transit, GRENZE_M, "This plan stays below ${GRENZE_M.toInt()} m, but $warum Not loaded.")
        val g0 = Terrain.groundM(home) ?: return nein("there is no height data at the start point.")
        if (!Terrain.covers(m, home)) return nein("there is no height data for the whole route.")
        var bedarf = 0.0; var ab = 0
        for ((i, p) in stellen(m)) {
            val h = bedarfAuf(p, home, g0, m.obstacles) ?: return nein("there is no height data on the way home from point ${i + 1}.")
            if (h > bedarf) { bedarf = h; ab = i }
        }
        val heim = ceil(maxOf(transit, bedarf, MIN_HEIMFLUG_M))
        if (heim > GRENZE_M) return nein("the way home from point ${ab + 1} needs ${heim.toInt()} m.")
        return Ergebnis(transit, heim, null)
    }

    /** Heimflug beginnt überall, nicht nur an Punkten: alle Punkte und alle höchstens 15 m dazwischen. */
    private fun stellen(m: Mission): List<Pair<Int, LatLon>> = buildList {
        m.waypoints.forEachIndexed { i, w ->
            add(i to w.pos)
            val n = m.waypoints.getOrNull(i + 1)?.pos ?: return@forEachIndexed
            val k = ceil(Geo.distance(w.pos, n) / 15.0).toInt()
            for (j in 1 until k) { val t = j.toDouble() / k; add(i to LatLon(w.pos.lat + (n.lat - w.pos.lat) * t, w.pos.lon + (n.lon - w.pos.lon) * t)) }
        }
    }

    /** Nötige Höhe über dem Start auf der geraden Linie heim, 8 m nach beiden Seiten mitgeprüft; null = Datenloch. */
    private fun bedarfAuf(p: LatLon, home: LatLon, g0: Double, obstacles: List<Obstacle>): Double? {
        var hoch = 0.0
        val quer = Geo.bearing(p, home) + 90.0
        val n = max(1, ceil(Geo.distance(p, home) / 3.0).toInt())
        for (k in 0..n) {
            val t = k.toDouble() / n
            val q = LatLon(p.lat + (home.lat - p.lat) * t, p.lon + (home.lon - p.lon) * t)
            for (s in doubleArrayOf(-Obstacles.MARGIN_M, -Obstacles.MARGIN_M / 2, 0.0, Obstacles.MARGIN_M / 2, Obstacles.MARGIN_M)) {
                val surf = Terrain.surfaceM(if (s == 0.0) q else Geo.offset(q, s, quer)) ?: return null
                hoch = max(hoch, surf - g0 + Obstacles.CLEARANCE_M)
            }
        }
        for (o in obstacles) if (o.topM + Obstacles.CLEARANCE_M > hoch && Obstacles.segmentNear(p, home, o.polygon, Obstacles.MARGIN_M)) hoch = o.topM + Obstacles.CLEARANCE_M
        return hoch
    }
}
