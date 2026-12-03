package com.felixos.drohne.plan

import kotlin.math.ceil

/**
 * Akku-Budget: Felix 22.11.2026 nach dem Vermessungsflug: „macht die Grenze dann bei 15 %“ (vorher 20 %).
 * Mini 4 Pro: DJI nennt 34 min, realistisch rechnen wir mit 25 min für 100 % (Wind, Kälte, Steigen).
 */
object Budget {
    const val MINUTES_PER_FULL_BATTERY = 25.0
    const val RESERVE_PERCENT = 15
    private const val CLIMB_MS = 3.0
    private const val CRUISE_MS = 8.0

    data class Estimate(
        val missionMin: Double,
        val transitMin: Double,
        val totalMin: Double,
        val neededPercent: Int,
        val maxDistanceFromHomeM: Double,
    )

    /** Schätzung ab Startpunkt [home]: Steigen, Anflug, Mission, Rückflug, Landen. */
    fun estimate(m: Mission, home: LatLon): Estimate {
        val first = m.waypoints.first()
        val last = m.waypoints.last()
        val maxH = m.waypoints.maxOf { it.heightM }
        val transitSec = Geo.distance(home, first.pos) / CRUISE_MS + Geo.distance(last.pos, home) / CRUISE_MS +
            2 * maxH / CLIMB_MS + 30 // Start + Landung
        val total = (m.durationSec + transitSec) / 60
        val needed = ceil(total / MINUTES_PER_FULL_BATTERY * 100).toInt() + RESERVE_PERCENT
        return Estimate(
            missionMin = m.durationSec / 60,
            transitMin = transitSec / 60,
            totalMin = total,
            neededPercent = needed,
            maxDistanceFromHomeM = m.waypoints.maxOf { Geo.distance(home, it.pos) },
        )
    }

    /**
     * Grobe Restzeit eines laufenden Plans in Sekunden: von [hier] zum Punkt [idx], die übrigen Abschnitte samt Stopp und
     * Foto, dann Abstieg und Landung über dem letzten Punkt (die App hängt den Rückweg als Punkte an den Plan). Dieselben
     * Annahmen wie [Mission.durationSec]; Kurven und Wind sind nicht drin, daher eine Schätzung.
     */
    fun restSek(m: Mission, idx: Int, hier: LatLon?): Int? {
        val w = m.waypoints
        if (idx < 0 || idx >= w.size) return null
        var sek = hier?.let { Geo.distance(it, w[idx].pos) / (w.getOrNull(idx - 1)?.speedMs ?: m.speedMs) } ?: 0.0
        for (i in idx until w.size) {
            sek += w[i].hoverSec + if (w[i].takePhoto) 3 else 0
            if (i + 1 < w.size) sek += Geo.distance(w[i].pos, w[i + 1].pos) / (w[i].speedMs ?: m.speedMs)
        }
        sek += w.last().heightM.coerceAtLeast(0.0) / 2.0 + 20
        return sek.toInt()
    }

    /**
     * Was der Heimweg von hier kostet, in Prozent samt Reserve: Steigen auf Rückkehrhöhe, Strecke, Abstieg, Landung.
     * Dieselbe Rechnung wie die Akku-Umkehr im Planflug (FlightGuard).
     */
    fun heimwegProzent(distM: Double, hoeheM: Double, rueckkehrHoeheM: Double, windMs: Double? = null, windStufe: Int? = null): Int {
        val sec = distM / heimTempo(windMs, windStufe) + kotlin.math.max(0.0, rueckkehrHoeheM - hoeheM) / 3.0 + kotlin.math.max(hoeheM, rueckkehrHoeheM) / 2.0 + 20
        return ceil(sec / 60 / MINUTES_PER_FULL_BATTERY * 100).toInt() + RESERVE_PERCENT
    }

    /**
     * Tempo über Grund auf dem Heimweg (Felix 3.12.2026: Umkehr „nach der Entfernung und dem Wind ausrechnen“). Die Richtung des
     * Winds ist am Gerät nicht gegengeprüft, darum gilt er immer als Gegenwind: 8 m/s minus Wind, nie unter 2 m/s. Ohne Messwert
     * zählt die Windwarnung der Drohne (1 = mäßig, 2 = stark).
     */
    fun heimTempo(windMs: Double?, windStufe: Int?): Double {
        val wind = windMs ?: when (windStufe) { 1 -> 4.0; 2 -> 6.0; else -> 0.0 }
        return (CRUISE_MS - wind.coerceAtLeast(0.0)).coerceAtLeast(2.0)
    }

    /** Stufen der Akku-Anzeige, gemessen am Heimweg von hier statt an festen Prozenten: 0 = gut, 1 = bald umkehren, 2 = jetzt zurück. */
    fun akkuStufe(habenProzent: Int, heimwegProzent: Int): Int = when {
        habenProzent <= heimwegProzent + 3 -> 2
        habenProzent <= heimwegProzent + 10 -> 1
        else -> 0
    }
}
