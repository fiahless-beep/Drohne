package com.felixos.drohne

import android.content.Context
import android.content.SharedPreferences
import com.felixos.drohne.plan.Buildings
import com.felixos.drohne.plan.LatLon
import com.felixos.drohne.plan.Obstacle
import com.felixos.drohne.plan.Terrain
import com.felixos.drohne.plan.Tiefflug
import com.felixos.drohne.plan.Tiefflug.Heimweg
import kotlin.math.max
import kotlin.math.min

/**
 * Hüter der Rückkehrhöhe auf der Drohne nach einem Tiefflug (Felix 22.12.2026: höchstens 30 m, auch im Notfall).
 * Die Drohne behält die zuletzt geschriebene Höhe, auch nach Landung und App-Neustart: eine niedrige Höhe, die für
 * EINEN geprüften Plan gilt, wäre beim nächsten Flug eine Falle. Deshalb steht sie in den Einstellungen des Handys, bis
 * die normale Höhe bestätigt zurückgeschrieben ist. Im Flug prüft [pruefen] jede Sekunde den Heimweg von der wirklichen
 * Stelle zum wirklichen Heimpunkt. Es schreibt immer nur einer zur selben Zeit ([auftragen]).
 */
object Heimhoehe {
    private const val AM_BODEN_MS = 30_000L
    private var prefs: SharedPreferences? = null
    /** Niedrige Rückkehrhöhe, die auf der Drohne stehen soll (m); null = normale Höhe. */
    @Volatile var tief: Int? = null; private set
    /**
     * Was wirklich auf der Drohne steht, liegt zwischen [unten] und [oben]. Verschieden, solange ein Schreiben nicht bestätigt ist:
     * „frei“ rechnet mit der niedrigeren, heimgeflogen wird erst, wenn beide gleich sind.
     */
    private var unten = 0
    private var oben = 0
    /** Rückkehrhöhe vor dem ersten Tiefflug, 0 = unbekannt: darunter geht das Zurücksetzen nie. */
    private var vorher = 0
    /** Heimweg unter 30 m gerade nicht frei: dann löst die App keinen Heimflug aus. */
    @Volatile var versperrt = false; private set
    private var abflug: LatLon? = null
    private var letzte = 0L
    private var amBodenSeit = 0L
    private var letzterFehler = 0L
    private var versperrtInFolge = 0

    // Verbindung zur Drohne, im Test ersetzt.
    /** Höhe schreiben und bestätigen lassen; streng = nur mit zurückgelesenem Wert. */
    internal var schreiben: (Int, Boolean, (Boolean) -> Unit) -> Unit = { h, streng, done -> DroneManager.setGoHomeHeight(h, streng, done) }
    internal var lesen: ((Int?) -> Unit) -> Unit = { DroneManager.readGoHomeHeight(it) }
    /** Feste Rückkehrhöhe („Preset“) auf der Drohne einstellen; true = von der Drohne bestätigt. */
    internal var festStellen: ((Boolean) -> Unit) -> Unit = { DroneManager.festeRueckkehrhoehe(it) }
    internal var heimfliegen: () -> Unit = { DroneManager.goHome() }
    internal var sensoren: (Boolean, String) -> Unit = { an, warum -> DroneManager.setObstacleAvoidance(an, warum) }
    internal var zustand: () -> Lage = { lage(DroneManager.state) }
    internal var simuliert: () -> Boolean = { Simulator.active }
    /** Ein Plan läuft oder wird gerade gestartet. */
    internal var planLaeuft: () -> Boolean = { MissionController.executing || MissionController.startUnterwegs }
    /** Der laufende Plan hat die Erkennung selbst ausgeschaltet. */
    internal var planOhneSensoren: () -> Boolean = { MissionController.executing && MissionController.currentMission?.sensingOff == true }
    internal var befehl: () -> Int = { MissionController.befehl }
    internal var neuerBefehl: () -> Int = { MissionController.neuerBefehl() }
    internal var hindernisse: (LatLon, LatLon, LatLon) -> List<Obstacle> = { p, home, bezug -> MissionController.currentMission?.obstacles ?: gebaeude(listOf(p, home), bezug) }
    internal var log: (String) -> Unit = { DroneManager.log(it) }
    internal var melden: (String) -> Unit = { FlightGuard.alert = it; DroneManager.log(it); FlightGuard.onAlert?.invoke(it) }
    internal var uhr: () -> Long = { System.currentTimeMillis() }

    /** Was hier von der Drohne zählt, ohne DJI-Typen. */
    class Lage(val connected: Boolean, val flying: Boolean, val motorsOn: Boolean, val ort: LatLon?, val heim: LatLon?)
    fun lage(s: DroneState) = Lage(s.connected, s.flying, s.motorsOn, ort(s.location?.latitude, s.location?.longitude), ort(s.home?.latitude, s.home?.longitude))
    private fun ort(lat: Double?, lon: Double?) = if (lat != null && lon != null && lat != 0.0) LatLon(lat, lon) else null

    fun init(c: Context) {
        val p = c.getSharedPreferences("drohne", Context.MODE_PRIVATE); prefs = p
        tief = p.getInt("heimhoehe_tief", 0).takeIf { it > 0 }
        unten = p.getInt("heimhoehe_unten", tief ?: 0); oben = p.getInt("heimhoehe_oben", tief ?: 0); vorher = p.getInt("heimhoehe_vorher", 0)
        abflug = null; laeuft = false; wartet = null; versperrt = false; versperrtInFolge = 0; amBodenSeit = 0L; letzterFehler = 0L; fest = false; festVersucht = false; festGewarnt = false
    }
    private fun merken(h: Int?, u: Int, o: Int) {
        tief = h; unten = u; oben = o
        if (h == null) { versperrt = false; versperrtInFolge = 0; vorher = 0 }
        prefs?.edit()?.apply {
            if (h == null) { remove("heimhoehe_tief"); remove("heimhoehe_unten"); remove("heimhoehe_oben"); remove("heimhoehe_vorher") }
            else { putInt("heimhoehe_tief", h); putInt("heimhoehe_unten", u); putInt("heimhoehe_oben", o); putInt("heimhoehe_vorher", vorher) }
        }?.apply()
    }
    private val sicher get() = unten == oben

    // ---------------------------------------------------------------- Schreiben, einer nach dem anderen

    private class Auftrag(val h: Int, val niedrig: Boolean, val startpunkt: LatLon?, val gilt: () -> Boolean, val done: (Boolean) -> Unit)
    private var laeuft = false
    /** In „Optimal“ wählt DJI die Rückkehrhöhe selbst (Handbuch S. 53 f.), dann hilft die beste Höhe nichts. Gilt je Verbindung. */
    private var fest = false
    private var festVersucht = false
    /** Am Boden hält eine fehlende Bestätigung den ersten Start auf; der zweite Druck auf Start gilt als „in DJI Fly selbst geprüft“. */
    private var festGewarnt = false
    private fun festDann(nein: () -> Unit, weiter: () -> Unit) {
        if (fest || (festVersucht && zustand().flying)) return weiter()
        festVersucht = true
        festStellen { ok ->
            fest = ok
            if (ok) return@festStellen weiter()
            val halt = !festGewarnt && !zustand().flying
            festGewarnt = true
            melden("⚠ The drone did not confirm a fixed return height, it may choose its own. In DJI Fly set Safety, RTH to Preset." + if (halt) " Then press Start again." else "")
            if (halt) nein() else weiter()
        }
    }
    private var wartet: Auftrag? = null

    /** Rückkehrhöhe schreiben; [done] genau einmal, auf dem UI-Thread. Ein neuerer Auftrag verdrängt einen
     *  wartenden (done(false)). [gilt] wird unmittelbar vor dem Schreiben gefragt: ist der Anlass weg, wird nichts geschrieben. */
    fun setzen(h: Int, niedrig: Boolean, startpunkt: LatLon?, gilt: () -> Boolean = { true }, done: (Boolean) -> Unit) = auftragen(Auftrag(h, niedrig, startpunkt, gilt, done))
    private fun auftragen(a: Auftrag) {
        if (a.niedrig) amBodenSeit = 0L
        if (laeuft) { val alt = wartet; wartet = a; alt?.done?.invoke(false); return }
        laeuft = true
        ausfuehren(a)
    }
    private fun fertig(a: Auftrag, ok: Boolean) {
        val n = wartet; wartet = null
        if (n == null) laeuft = false
        a.done(ok)
        if (n != null) ausfuehren(n)
    }
    private fun ausfuehren(a: Auftrag) {
        if (!a.gilt()) return fertig(a, false)
        if (simuliert()) return schreiben(a.h, false) { fertig(a, it) }
        if (!a.niedrig) return schreiben(a.h, tief != null) { ok ->
            if (ok) merken(null, 0, 0) else { letzterFehler = uhr(); if (tief != null) merken(tief, min(unten, a.h), max(oben, a.h)) }
            fertig(a, ok)
        }
        fun los() {
            if (!a.gilt()) return fertig(a, false)
            // Schon vor dem Schreiben niedrig: bis zur Bestätigung kann die alte oder die neue Höhe gelten.
            if (tief == null) merken(a.h, min(a.h, vorher.takeIf { it > 0 } ?: Tiefflug.MIN_HEIMFLUG_M.toInt()), max(a.h, vorher.takeIf { it > 0 } ?: 120)) else merken(a.h, min(unten, a.h), max(oben, a.h))
            if (a.startpunkt != null) abflug = a.startpunkt
            schreiben(a.h, true) { ok -> if (ok) merken(a.h, a.h, a.h) else letzterFehler = uhr(); fertig(a, ok) }
        }
        festDann(nein = { fertig(a, false) }) { if (tief == null) lesen { v -> vorher = v ?: 0; los() } else los() }
    }

    // ---------------------------------------------------------------- Heimweg

    private fun gebaeude(um: List<LatLon>, bezug: LatLon): List<Obstacle> =
        Buildings.near(um, 300.0).map { it.copy(groundRelM = Terrain.riseM(bezug, it.polygon[0]) ?: 0.0) }

    private fun heimweg(s: Lage, gesetzt: Int): Heimweg {
        val p = s.ort; val home = s.heim
        if (p == null || home == null) return Heimweg.Versperrt(null)
        val a = abflug ?: home
        return Tiefflug.heimweg(Tiefflug.bedarf(p, home, a, hindernisse(p, home, a)), gesetzt)
    }
    private fun versperrtText(w: Heimweg.Versperrt) = "The straight way home is not clear below 30 m from here" +
        (w.bedarfM?.let { " (needs $it m)" } ?: " (no height data)") + ". Fly back over the planned route by hand. Do not press return to home."

    /** Fliegt die Drohne von selbst heim (Funkverlust, leerer Akku), sollen wenigstens die Sensoren bremsen. */
    private fun sperren() { if (!versperrt) { versperrt = true; sensoren(true, "the way home is not clear below 30 m") } }
    private fun frei() {
        versperrtInFolge = 0
        if (!versperrt) return
        versperrt = false
        if (planOhneSensoren()) sensoren(false, "the way home is clear again, the plan marks its route as free")
        melden("Way home is clear again below 30 m.")
    }

    /** Ginge ein Heimflug jetzt, notfalls nach Anheben auf höchstens 30 m? */
    fun kannHeim(): Boolean = tief == null || simuliert() || heimweg(zustand(), Tiefflug.GRENZE_M.toInt()) == Heimweg.Frei

    /** Bei jeder Meldung der Drohne aufgerufen, rechnet höchstens einmal je Sekunde. */
    fun pruefen(s: Lage) {
        if (!s.connected) { fest = false; festVersucht = false }  // festGewarnt bleibt: der Abstecher zu DJI Fly trennt die Verbindung
        val h = tief ?: return
        if (simuliert()) return
        val now = uhr()
        if (now - letzte < 1000) return
        letzte = now
        if (!s.connected) { amBodenSeit = 0L; return }
        if (!s.flying && !s.motorsOn && !planLaeuft()) {
            if (amBodenSeit == 0L) amBodenSeit = now
            if (now - amBodenSeit > AM_BODEN_MS && !laeuft && now - letzterFehler > 15_000) zuruecksetzen {}
            return
        }
        amBodenSeit = 0L
        if (!s.flying) return
        val w = heimweg(s, unten)
        if (w is Heimweg.Versperrt) {
            // Ein einzelner Ausreißer der Position soll keinen Alarm geben.
            if (++versperrtInFolge >= 2 && !versperrt) { sperren(); melden("⚠ " + versperrtText(w)) }
            return
        }
        frei()
        if (laeuft || now - letzterFehler < 3000) return
        if (w is Heimweg.Anheben) anheben(max(w.aufM, h)) {} else if (!sicher) anheben(h) {}
    }

    private fun anheben(auf: Int, done: (Boolean) -> Unit) {
        log("Tiefflug: Rückkehrhöhe wird auf $auf m gesetzt")
        setzen(auf, niedrig = true, startpunkt = null) { ok ->
            if (!ok) melden("⚠ The drone did not confirm the return height of $auf m. Fly back over the planned route by hand.")
            done(ok)
        }
    }

    enum class Ergebnis { GESTARTET, VERSPERRT, FEHLER, ABGEBROCHEN }

    /**
     * Heimflug, den die App auslöst. Normal sofort. Nach einem Tiefflug erst, wenn der Weg von hier bei der bestätigten
     * Höhe frei ist; sonst schwebt die Drohne und der Pilot fliegt. Bewegt er inzwischen einen Stick oder kommt ein anderer
     * Befehl, entfällt der Heimflug.
     */
    fun heim(melde: Boolean = true, ergebnis: (Ergebnis) -> Unit = {}) = heimVersuch(neuerBefehl(), 0, melde) { e ->
        if (e == Ergebnis.GESTARTET) heimflugVerweigert = false else if (e != Ergebnis.ABGEBROCHEN) heimflugVerweigert = true
        ergebnis(e)
    }
    /** Der letzte Heimflug kam nicht zustande: dann darf der Landehelfer nicht dort landen, wo die Drohne gerade schwebt. */
    @Volatile var heimflugVerweigert = false
    private fun heimVersuch(b: Int, versuch: Int, melde: Boolean, ergebnis: (Ergebnis) -> Unit) {
        val h = tief
        if (h == null || simuliert()) { heimfliegen(); return ergebnis(Ergebnis.GESTARTET) }
        when (val w = heimweg(zustand(), unten)) {
            is Heimweg.Versperrt -> { sperren(); if (melde) melden("⚠ Return NOT started. " + versperrtText(w)); ergebnis(Ergebnis.VERSPERRT) }
            Heimweg.Frei, is Heimweg.Anheben -> when {
                w == Heimweg.Frei && sicher && !laeuft -> { heimfliegen(); ergebnis(Ergebnis.GESTARTET) }
                versuch >= 3 -> { melden("⚠ Return NOT started: the drone did not confirm a safe return height. Fly back over the planned route by hand."); ergebnis(Ergebnis.FEHLER) }
                else -> anheben(max(h, (w as? Heimweg.Anheben)?.aufM ?: 0)) { ok -> when {
                    befehl() != b -> { log("Heimflug entfällt: inzwischen kam ein anderer Befehl"); ergebnis(Ergebnis.ABGEBROCHEN) }
                    !ok -> ergebnis(Ergebnis.FEHLER)
                    else -> heimVersuch(b, versuch + 1, melde, ergebnis)
                } }
            }
        }
    }

    /** Am Boden: wieder die normale Rückkehrhöhe, nie niedriger als vor dem Tiefflug. */
    fun zuruecksetzen(done: (Boolean) -> Unit) {
        val s = zustand()
        val home = s.heim ?: s.ort
        val h = max(vorher, Tiefflug.normalHoeheM(home, home?.let { gebaeude(listOf(it), it) } ?: emptyList())).coerceAtMost(120)
        setzen(h, niedrig = false, startpunkt = null) { ok -> if (ok) log("Tiefflug vorbei: Rückkehrhöhe wieder $h m"); done(ok) }
    }
}
