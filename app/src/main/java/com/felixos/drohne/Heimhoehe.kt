package com.felixos.drohne

import android.content.Context
import android.content.SharedPreferences
import com.felixos.drohne.plan.Buildings
import com.felixos.drohne.plan.LatLon
import com.felixos.drohne.plan.Obstacle
import com.felixos.drohne.plan.Terrain
import com.felixos.drohne.plan.Tiefflug

/**
 * Hüter der Rückkehrhöhe auf der Drohne nach einem Tiefflug (Felix 22.12.2026: höchstens 30 m, auch im Notfall).
 * Die Drohne behält die zuletzt geschriebene Höhe, auch nach Landung und App-Neustart: eine niedrige Höhe, die für
 * EINEN geprüften Plan gilt, wäre beim nächsten Flug eine Falle. Deshalb steht sie in den Einstellungen des Handys, bis
 * die normale Höhe bestätigt zurückgeschrieben ist. Im Flug prüft [pruefen] jede Sekunde den Heimweg von der wirklichen
 * Stelle zum wirklichen Heimpunkt.
 */
object Heimhoehe {
    private const val SCHLUESSEL = "heimhoehe_tief"
    private const val AM_BODEN_MS = 30_000L
    private var prefs: SharedPreferences? = null
    /** Niedrige Rückkehrhöhe auf der Drohne (m); null = normale Höhe. */
    @Volatile var tief: Int? = null; private set
    /** Heimweg unter 30 m gerade nicht frei: dann löst die App keinen Heimflug aus. */
    @Volatile var versperrt = false; private set
    private var abflug: LatLon? = null
    private var letzte = 0L
    private var amBodenSeit = 0L
    private var schreibt = false
    private var letzterFehler = 0L

    // Verbindung zur Drohne, im Test ersetzt.
    internal var schreiben: (Int, (Boolean) -> Unit) -> Unit = { h, done -> DroneManager.setGoHomeHeight(h, done) }
    internal var heimfliegen: () -> Unit = { DroneManager.goHome() }
    internal var sensorenAn: (String) -> Unit = { DroneManager.setObstacleAvoidance(true, it) }
    internal var zustand: () -> Lage = { lage(DroneManager.state) }
    internal var simuliert: () -> Boolean = { Simulator.active }
    /** Ein Plan läuft oder wird gerade gestartet. */
    internal var planLaeuft: () -> Boolean = { MissionController.executing || MissionController.startLaeuft }
    internal var hindernisse: (LatLon, LatLon, LatLon) -> List<Obstacle> = { p, home, bezug -> MissionController.currentMission?.obstacles ?: gebaeude(listOf(p, home), bezug) }
    internal var log: (String) -> Unit = { DroneManager.log(it) }
    internal var melden: (String) -> Unit = { FlightGuard.alert = it; DroneManager.log(it); FlightGuard.onAlert?.invoke(it) }

    /** Was hier von der Drohne zählt, ohne DJI-Typen. */
    class Lage(val connected: Boolean, val flying: Boolean, val motorsOn: Boolean, val ort: LatLon?, val heim: LatLon?)
    fun lage(s: DroneState) = Lage(s.connected, s.flying, s.motorsOn, ort(s.location?.latitude, s.location?.longitude), ort(s.home?.latitude, s.home?.longitude))
    internal var uhr: () -> Long = { System.currentTimeMillis() }

    fun init(c: Context) { prefs = c.getSharedPreferences("drohne", Context.MODE_PRIVATE).also { p -> tief = p.getInt(SCHLUESSEL, 0).takeIf { it > 0 } } }
    private fun merken(h: Int?) { tief = h; if (h == null) versperrt = false; prefs?.edit()?.apply { if (h == null) remove(SCHLUESSEL) else putInt(SCHLUESSEL, h) }?.apply() }

    /**
     * Höhe schreiben und bestätigen lassen; [done] auf dem UI-Thread. Eine niedrige Höhe gilt schon vor dem Schreiben als gesetzt,
     * eine normale erst nach der Bestätigung: bei Zweifel ist die vorsichtigere Annahme „niedrig“.
     */
    fun setzen(h: Int, niedrig: Boolean, startpunkt: LatLon?, done: (Boolean) -> Unit) {
        if (niedrig) amBodenSeit = 0L
        if (niedrig && !simuliert()) { merken(h); versperrt = false; if (startpunkt != null) abflug = startpunkt }
        schreiben(h) { ok -> if (ok && !niedrig && !simuliert()) merken(null); done(ok) }
    }

    private fun ort(lat: Double?, lon: Double?) = if (lat != null && lon != null && lat != 0.0) LatLon(lat, lon) else null
    private fun gebaeude(um: List<LatLon>, bezug: LatLon): List<Obstacle> =
        Buildings.near(um, 300.0).map { it.copy(groundRelM = Terrain.riseM(bezug, it.polygon[0]) ?: 0.0) }

    private fun heimweg(s: Lage, gesetzt: Int): Tiefflug.Heimweg {
        val p = s.ort; val home = s.heim
        if (p == null || home == null) return Tiefflug.Heimweg.Versperrt(null)
        val a = abflug ?: home
        return Tiefflug.heimweg(Tiefflug.bedarf(p, home, a, hindernisse(p, home, a)), gesetzt)
    }

    private fun versperrtText(w: Tiefflug.Heimweg.Versperrt) = "⚠ The straight way home is not clear below 30 m from here" +
        (w.bedarfM?.let { " (needs $it m)" } ?: " (no height data)") + ". Fly back over the planned route by hand. Do not press return to home."

    /** Bei jeder Meldung der Drohne aufgerufen, rechnet höchstens einmal je Sekunde. */
    fun pruefen(s: Lage) {
        val h = tief ?: return
        if (simuliert()) return
        val now = uhr()
        if (now - letzte < 1000) return
        letzte = now
        if (!s.connected) { amBodenSeit = 0L; return }
        if (!s.flying && !s.motorsOn && !planLaeuft()) {
            if (amBodenSeit == 0L) amBodenSeit = now
            if (now - amBodenSeit > AM_BODEN_MS && !schreibt && now - letzterFehler > 15_000) zuruecksetzen {}
            return
        }
        amBodenSeit = 0L
        if (!s.flying) return
        when (val w = heimweg(s, h)) {
            Tiefflug.Heimweg.Frei -> frei()
            is Tiefflug.Heimweg.Anheben -> { frei(); if (!schreibt && now - letzterFehler > 3000) anheben(w.aufM) {} }
            is Tiefflug.Heimweg.Versperrt -> if (!versperrt) {
                versperrt = true
                // Fliegt die Drohne von selbst heim (Funkverlust, leerer Akku), sollen wenigstens die Sensoren bremsen.
                sensorenAn("the way home is not clear below 30 m")
                melden(versperrtText(w))
            }
        }
    }
    private fun frei() { if (versperrt) { versperrt = false; melden("Way home is clear again below 30 m.") } }

    private fun anheben(auf: Int, done: (Boolean) -> Unit) {
        schreibt = true
        log("Tiefflug: Heimweg von hier braucht $auf m, Rückkehrhöhe wird angehoben")
        // Die alte Höhe gilt, bis die neue bestätigt ist.
        schreiben(auf) { ok ->
            schreibt = false
            if (ok) merken(auf) else { letzterFehler = uhr(); melden("⚠ The drone did not accept the return height of $auf m. Fly back over the planned route by hand.") }
            done(ok)
        }
    }

    /**
     * Heimflug, den die App auslöst. Normal sofort. Nach einem Tiefflug erst, wenn der Weg von hier bei der gesetzten
     * Höhe frei ist; sonst schwebt die Drohne und der Pilot fliegt. false = sicher kein Heimflug.
     */
    fun heim(): Boolean {
        val h = tief
        if (h == null || simuliert()) { heimfliegen(); return true }
        return when (val w = heimweg(zustand(), h)) {
            Tiefflug.Heimweg.Frei -> { heimfliegen(); true }
            is Tiefflug.Heimweg.Anheben -> { anheben(w.aufM) { ok -> if (ok) heimfliegen() }; true }
            is Tiefflug.Heimweg.Versperrt -> { versperrt = true; melden("Return NOT started. " + versperrtText(w)); false }
        }
    }

    /** Am Boden: wieder die normale Rückkehrhöhe. */
    fun zuruecksetzen(done: (Boolean) -> Unit) {
        val s = zustand()
        val home = s.heim ?: s.ort
        val h = Tiefflug.normalHoeheM(home, home?.let { gebaeude(listOf(it), it) } ?: emptyList())
        schreibt = true
        setzen(h, niedrig = false, startpunkt = null) { ok ->
            schreibt = false
            if (ok) log("Tiefflug vorbei: Rückkehrhöhe wieder $h m") else letzterFehler = uhr()
            done(ok)
        }
    }
}
