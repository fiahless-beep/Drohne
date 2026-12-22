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
    /**
     * So breit nach beiden Seiten muss der Heimweg bei der Planung frei sein. Im Flug zählt [Obstacles.MARGIN_M]: die 4 m dazwischen
     * fangen auf, dass die Drohne nie genau auf der Linie fliegt und der Startpunkt um [HEIM_TOLERANZ_M] wandern darf.
     */
    const val BREITE_M = 12.0
    /** So weit darf der Startpunkt nach der Prüfung noch wandern. */
    const val HEIM_TOLERANZ_M = 4.0
    /** Rückkehrhöhe am Boden, wenn kein Höhenmodell sagt, wie hoch die Umgebung ist. */
    const val NORMAL_OHNE_DATEN_M = 60.0

    class Ergebnis(val transitM: Double, val heimflugM: Double, val ablehnung: String?)

    /** Will der Plan ganz unter der Grenze bleiben? Nur vom Boden aus: Balkonstarts behalten ihre Regeln. */
    fun gewollt(m: Mission, aboveGroundM: Double): Boolean =
        aboveGroundM <= 0.1 && m.transitHeightM != null && m.transitHeightM <= GRENZE_M && m.waypoints.all { it.heightM <= GRENZE_M }

    /** [von] = Position der Drohne, wenn der Plan im Flug beginnt: auch von dort und vom Weg zum ersten Punkt muss sie heim. */
    fun rechnen(m: Mission, home: LatLon, von: LatLon? = null): Ergebnis {
        val transit = max(MIN_TRANSIT_M, m.transitHeightM ?: GRENZE_M)
        fun nein(warum: String) = Ergebnis(transit, GRENZE_M, "This plan stays below ${GRENZE_M.toInt()} m, but $warum Not loaded.")
        val g0 = Terrain.groundM(home) ?: return nein("there is no height data at the start point.")
        if (!Terrain.covers(m, home)) return nein("there is no height data for the whole route.")
        var bedarf = 0.0; var ab = 0
        for ((i, p) in stellen(m, von)) {
            val h = bedarfAuf(p, home, g0, m.obstacles, BREITE_M) ?: return nein("there is no height data on the way home from point ${i + 1}.")
            if (h > bedarf) { bedarf = h; ab = i }
        }
        val heim = ceil(maxOf(transit, bedarf, MIN_HEIMFLUG_M))
        if (heim > GRENZE_M) return nein("the way home from point ${ab + 1} needs ${heim.toInt()} m.")
        return Ergebnis(transit, heim, null)
    }

    /**
     * Nötige Heimflughöhe von [p] nach [home], in Metern über dem Abflugort [abflug] (darauf beziehen sich DJIs Höhen,
     * auch wenn der Heimpunkt im Flug wandert); null = Datenloch.
     */
    fun bedarf(p: LatLon, home: LatLon, abflug: LatLon, obstacles: List<Obstacle>): Double? =
        Terrain.groundM(abflug)?.let { bedarfAuf(p, home, it, obstacles, Obstacles.MARGIN_M) }

    sealed interface Heimweg {
        data object Frei : Heimweg
        /** Frei, sobald die Rückkehrhöhe auf [aufM] steht, höchstens [GRENZE_M]. */
        data class Anheben(val aufM: Int) : Heimweg
        /** Unter [GRENZE_M] kein freier Heimweg ([bedarfM] m nötig, null = keine Höhendaten). */
        data class Versperrt(val bedarfM: Int?) : Heimweg
    }
    /** Felix 22.12.2026: „30 Meter sind genug“, auch im Notfall. Deshalb wird nie über die Grenze angehoben. */
    fun heimweg(bedarfM: Double?, gesetztM: Int): Heimweg = when {
        bedarfM == null -> Heimweg.Versperrt(null)
        bedarfM <= gesetztM -> Heimweg.Frei
        bedarfM <= GRENZE_M -> Heimweg.Anheben(ceil(bedarfM).toInt())
        else -> Heimweg.Versperrt(ceil(bedarfM).toInt())
    }

    /** Rückkehrhöhe für alle anderen Flüge ab [home]: 8 m über Gelände, Bäumen und Gebäuden im Umkreis von 300 m, mindestens 30 m. */
    fun normalHoeheM(home: LatLon?, obstacles: List<Obstacle>): Int {
        val g0 = home?.let { Terrain.groundM(it) } ?: return NORMAL_OHNE_DATEN_M.toInt()
        var hoch = obstacles.maxOfOrNull { it.topM } ?: 0.0
        var loch = false
        for (dn in -300..300 step 5) for (de in -300..300 step 5) {
            if (dn * dn + de * de > 90_000) continue
            val s = Terrain.surfaceM(LatLon(home.lat + dn / 110_540.0, home.lon + de / (111_320.0 * Math.cos(Math.toRadians(home.lat)))))
            if (s == null) loch = true else hoch = max(hoch, s - g0)
        }
        return ceil(maxOf(GRENZE_M, hoch + Obstacles.CLEARANCE_M, if (loch) NORMAL_OHNE_DATEN_M else 0.0)).coerceAtMost(120.0).toInt()
    }

    /** Heimflug beginnt überall, nicht nur an Punkten: alle Punkte und alle höchstens 15 m dazwischen. */
    private fun stellen(m: Mission, von: LatLon?): List<Pair<Int, LatLon>> = buildList {
        fun strecke(i: Int, a: LatLon, b: LatLon) {
            val k = ceil(Geo.distance(a, b) / 15.0).toInt()
            for (j in 1 until k) { val t = j.toDouble() / k; add(i to LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)) }
        }
        von?.let { add(0 to it); strecke(0, it, m.waypoints.first().pos) }
        m.waypoints.forEachIndexed { i, w ->
            add(i to w.pos)
            m.waypoints.getOrNull(i + 1)?.let { strecke(i, w.pos, it.pos) }
        }
    }

    /** Nötige Höhe über dem Start auf der geraden Linie heim, [breite] nach beiden Seiten mitgeprüft; null = Datenloch. */
    private fun bedarfAuf(p: LatLon, home: LatLon, g0: Double, obstacles: List<Obstacle>, breite: Double): Double? {
        var hoch = 0.0
        val quer = Geo.bearing(p, home) + 90.0
        val n = max(1, ceil(Geo.distance(p, home) / 3.0).toInt())
        for (k in 0..n) {
            val t = k.toDouble() / n
            val q = LatLon(p.lat + (home.lat - p.lat) * t, p.lon + (home.lon - p.lon) * t)
            for (s in generateSequence(-breite) { it + 4.0 }.takeWhile { it <= breite }) {
                val surf = Terrain.surfaceM(if (s == 0.0) q else Geo.offset(q, s, quer)) ?: return null
                hoch = max(hoch, surf - g0 + Obstacles.CLEARANCE_M)
            }
        }
        for (o in obstacles) if (o.topM + Obstacles.CLEARANCE_M > hoch && Obstacles.segmentNear(p, home, o.polygon, breite)) hoch = o.topM + Obstacles.CLEARANCE_M
        return hoch
    }
}
