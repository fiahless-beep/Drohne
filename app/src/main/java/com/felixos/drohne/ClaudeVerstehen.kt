package com.felixos.drohne

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.felixos.drohne.sprache.Aufruf
import com.felixos.drohne.sprache.Befehl
import com.felixos.drohne.sprache.Deutung
import com.felixos.drohne.sprache.Katalog
import com.felixos.drohne.sprache.Quelle
import com.felixos.drohne.sprache.Verstehen
import org.json.JSONObject

/**
 * Stufe 1 der Sprachbedienung über Claude (Felix 3.12.2026: die Regeln verstehen zu wenig, „kannst du da einfach so eine
 * Art Channel zu dir aufmachen“). Was die Regeln nicht deuten, geht als Text an Claude; zurück kommt genau ein Befehl aus
 * dem festen Katalog oder die Weitergabe an Central Command. Anhalten bleibt bei den Regeln und wartet nie. Jede Deutung
 * geht wie bisher durch die Prüfschicht; Abheben, Starten, Landen und Steuern kann auch Claude nicht auslösen.
 * Ohne Schlüssel und ohne Konto ist die Stufe nicht bereit, dann gelten nur die Regeln.
 */
class ClaudeVerstehen(private val c: Context) : Verstehen {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var lauf = 0

    override val bereit: Boolean get() = ClaudeLink.key(c) != null

    override fun verstehe(text: String, sprache: String, erlaubt: Set<Class<out Befehl>>, z: CockpitZustand, fertig: (Deutung?) -> Unit) {
        val key = ClaudeLink.key(c) ?: return fertig(null)
        val nr = ++lauf
        val system = auftrag(erlaubt, z, sprache)
        Thread({
            val roh = try { ClaudeLink.deuten(key, system, text) } catch (_: Throwable) { null }
            val d = roh?.let { lesen(it, text, erlaubt) }
            ui.post { if (nr == lauf) fertig(d) }
        }, "cc-verstehen").start()
    }

    override fun abbrechen() { lauf++ }

    companion object {
        /** Katalogname je Befehl und was Claude dazu wissen muss. */
        private val NAMEN: List<Triple<Class<out Befehl>, String, String>> = listOf(
            Triple(Befehl.AnsichtZeigen::class.java, "ansicht_zeigen", "sicht = KARTE | LIVE | DREI_D. Show the map, the live camera picture or the 3D view."),
            Triple(Befehl.FlaecheOeffnen::class.java, "flaeche_oeffnen", "sicht = SYS | MSN | LOG | SET. Open system status, missions, the log or settings."),
            Triple(Befehl.FlaecheSchliessen::class.java, "flaeche_schliessen", "Close the open panel."),
            Triple(Befehl.Vollbild::class.java, "vollbild", "an = true | false. Full screen on or off."),
            Triple(Befehl.Einpassen::class.java, "einpassen", "Fit the plan into the view."),
            Triple(Befehl.SprechSprache::class.java, "sprech_sprache", "kuerzel = de | en. Only when the pilot names the language."),
            Triple(Befehl.Frage::class.java, "frage", "was = AKKU | RESTZEIT | HOEHE | TEMPO | ENTFERNUNG_HEIM | WIND | GPS | VERBINDUNG | SENSOREN | STARTKLAR | PLAN | FORTSCHRITT | NAECHSTES | WARNUNG | BRIEF_FEHLT | FUNKABRISS | HOEHENLIMIT | TAGESLICHT | STATUS. A question the app answers from its own instruments."),
            Triple(Befehl.MissionWaehlen::class.java, "mission_waehlen", "art = 1 fly a plan | 2 subject on the way | 3 check a place | 4 find a spot | 5 follow me | 6 survey a property | 7 atmosphere | 0 none."),
            Triple(Befehl.FeldSetzen::class.java, "feld_setzen", "id = h (height) | r (radius) | d (distance), wert = whole metres, exactly as spoken."),
            Triple(Befehl.BriefText::class.java, "brief_text", "text = the question (mission 3) or what to look for (mission 4), copied word for word from the sentence."),
            Triple(Befehl.OrtWaehlen::class.java, "ort_waehlen", "Open the map to pick the place by finger."),
            Triple(Befehl.OrtZurueck::class.java, "ort_zurueck", "Undo the last tapped point."),
            Triple(Befehl.OrtFertig::class.java, "ort_fertig", "The place is complete."),
            Triple(Befehl.KandidatWaehlen::class.java, "kandidat_waehlen", "nr = number of the candidate, as spoken."),
            Triple(Befehl.BriefAendern::class.java, "brief_aendern", "Change the brief again."),
            Triple(Befehl.VermessungVorbereiten::class.java, "vermessung_vorbereiten", "Prepare a survey flight first."),
            Triple(Befehl.Anhalten::class.java, "anhalten", "Stop and hover. Anything that means stop, wait, hold."),
            Triple(Befehl.Heim::class.java, "heim", "Come home (the app shows a button, the pilot presses it)."),
            Triple(Befehl.Fortsetzen::class.java, "fortsetzen", "Continue the paused plan (button)."),
            Triple(Befehl.PlanHolen::class.java, "plan_holen", "Get the current flight plan from the cloud (button)."),
            Triple(Befehl.Hochladen::class.java, "hochladen", "Upload the plan to the drone (button)."),
            Triple(Befehl.BriefPlanen::class.java, "brief_planen", "Build the plan from the brief (button)."),
            Triple(Befehl.FolgenBeginnen::class.java, "folgen_beginnen", "Start following the pilot (button to hold)."),
            Triple(Befehl.NochmalFragen::class.java, "nochmal_fragen", "Repeat the last Claude request (button)."),
            Triple(Befehl.Abgelehnt::class.java, "abgelehnt", "was = ABHEBEN | STARTEN | LANDEN | HINDERNISERKENNUNG | WAECHTER | STEUERN | BESTAETIGEN | EINSTELLUNG | ORT. The pilot asks for something voice never does: take off, start the plan, land, switch off obstacle sensing or guards, steer, confirm, change a setting, name a place."),
            Triple(Befehl.AnClaude::class.java, "an_claude", "Anything else: a question about what the camera sees, an explanation, advice. Central Command answers with the picture and the telemetry."),
        )

        /** Der Auftrag an Claude: Lage, erlaubte Befehle, Form der Antwort. */
        fun auftrag(erlaubt: Set<Class<out Befehl>>, z: CockpitZustand, sprache: String): String {
            val liste = NAMEN.filter { it.first in erlaubt }.joinToString("\n") { "- ${it.second}: ${it.third}" }
            val lage = listOfNotNull(
                "phase ${z.phaseText}", if (z.fliegt) "flying" else "on the ground",
                z.akkuProzent?.let { "battery $it %" }, z.hoeheM?.let { "height ${Math.round(it)} m" },
                "plan ${z.plan.name}", z.auftrag.art.takeIf { it > 0 }?.let { "mission $it ${z.auftrag.titel}" }).joinToString(", ")
            return "You turn one spoken sentence of a drone pilot into exactly one command of the pilot's app (DJI Mini 4 Pro). " +
                "The sentence comes from the phone's speech recognition set to ${if (sprache == "de") "German" else "English"}. The pilot mixes German and English, " +
                "and the recognition mishears words: read the sentence for what the pilot most plausibly meant in this situation, the way a colleague would. " +
                "Situation: $lage.\n" +
                "Commands possible right now:\n$liste\n" +
                "Answer with one JSON object and nothing else: {\"name\": \"<command>\", \"werte\": {\"<key>\": \"<value>\"}}. " +
                "Use only a command from the list. Numbers only when the pilot said them. " +
                "When the sentence is a question or a wish none of the commands covers, use an_claude. " +
                "When you cannot tell what the pilot meant, answer {\"name\": \"unklar\", \"werte\": {}}."
        }

        /** Claudes Antwort in genau einen Befehl übersetzen; alles Unpassende ergibt keine Deutung. */
        fun lesen(roh: String, text: String, erlaubt: Set<Class<out Befehl>>): Deutung? {
            val a = roh.indexOf('{'); val e = roh.lastIndexOf('}')
            if (a < 0 || e <= a) return null
            val j = try { JSONObject(roh.substring(a, e + 1)) } catch (_: Throwable) { return null }
            val name = j.optString("name").trim().lowercase(java.util.Locale.ROOT)
            val werte = HashMap<String, String>()
            j.optJSONObject("werte")?.let { w -> w.keys().forEach { k -> werte[k] = w.opt(k)?.toString() ?: "" } }
            // Die Frage an Central Command ist immer der gesprochene Satz selbst, nie eine Umformulierung.
            if (name == "an_claude") werte["frage"] = text
            val b = Katalog.ausAufrufen(listOf(Aufruf(name, werte)))
            if (b is Befehl.Unklar || b.javaClass !in erlaubt) return null
            return Deutung(b, Quelle.MODELL, roh.take(300))
        }
    }
}
