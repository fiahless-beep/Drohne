package com.felixos.drohne

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Anmeldefenster des Skytac-Kontos. Felix 22.12.2026: Nach „Send code“ in die Mail-App gewechselt, danach war das
 * Eingabefenster weg. Deshalb steht „Code verschickt an …“ auf dem Handy, nicht im Fenster: [weiter] öffnet es nach
 * jedem App-Wechsel, Neuaufbau oder Neustart wieder. Danebentippen und Zurück schließen es nicht, Fehler stehen im Fenster.
 */
class KontoAnmeldung(
    private val a: Activity,
    private val dienst: Dienst = Server,
    private val imHintergrund: (() -> Unit) -> Unit = { Thread(it).start() },
    /** Darf jetzt ein Fenster aufgehen? Nie über einer Drohne, die fliegt oder deren Motoren laufen. */
    private val darf: () -> Boolean = { true },
    private val melden: (String, String) -> Unit,
) {
    /** Netzaufrufe des Kontos (blockieren); null = gelungen, sonst der Fehlertext. */
    interface Dienst {
        fun codeAnfordern(mail: String): String?
        fun codeEinloesen(mail: String, code: String): String?
        fun registrieren(mail: String, passwort: String): String?
        fun mitPasswort(mail: String, passwort: String): String?
    }
    object Server : Dienst {
        override fun codeAnfordern(mail: String) = Konto.codeAnfordern(mail)
        override fun codeEinloesen(mail: String, code: String) = Konto.codeEinloesen(mail, code)
        override fun registrieren(mail: String, passwort: String) = Konto.registrieren(mail, passwort)
        override fun mitPasswort(mail: String, passwort: String) = Konto.mitPasswort(mail, passwort)
    }

    var fenster: AlertDialog? = null; private set
    private val lebt get() = !a.isFinishing && !a.isDestroyed
    private val kann get() = lebt && darf()

    /** Auswahl der Wege. „I already have a code“ steht immer da, auch wenn das Handy vom Versand nichts mehr weiß. */
    fun starten() {
        val wege = listOf<Pair<String, () -> Unit>>(
            "Send me a code by e-mail" to { mail() },
            "I already have a code" to { code() },
            "Sign in with e-mail and password" to { passwort(neu = false) },
            "Create an account" to { passwort(neu = true) })
        // Google fehlt hier mit Absicht: der Anbieter ist auf dem Server nicht eingeschaltet (Konto.googleAdresse bleibt dafür stehen).
        zeigen(AlertDialog.Builder(a).setTitle("Skytac account")
            .setItems(wege.map { it.first }.toTypedArray()) { _, i -> fenster = null; wege[i].second() }
            .setNegativeButton("Cancel", null).create())
    }

    /** Beim Zurückkommen in die App: wartet noch ein Code, steht das Eingabefenster wieder da. */
    fun weiter() {
        if (!kann || Konto.angemeldet || fenster?.isShowing == true) return
        if (Konto.codeFensterOffen) code()
    }

    /** Vor dem Abbau der Oberfläche: Fenster schließen, der Merker bleibt. */
    fun abbauen() { fenster?.let { if (it.isShowing) it.dismiss() }; fenster = null }

    private fun mail() {
        val feld = eingabe("you@example.com", MAIL, Konto.codeAdresse)
        formular("Sign in with a code", "Enter your e-mail address. We send a code to it.", listOf(feld), "Send code") { f ->
            anfordern(f, feld.text.toString().trim())
        }
    }

    private fun anfordern(f: Formular, adresse: String) {
        if (adresse.isBlank()) return f.fehler("Enter your e-mail address first.")
        f.laeuft("Sending …")
        imHintergrund {
            val fehler = dienst.codeAnfordern(adresse)
            // Zuerst merken, dann zeigen: Felix kann schon in der Mail-App sein.
            if (fehler == null) Konto.codeVerschickt(adresse)
            a.runOnUiThread { if (fehler != null) f.fehler(fehler) else { f.schliessen(); if (kann) code() else Konto.codeFensterOffen = true } }
        }
    }

    private fun code() {
        val bekannt = Konto.codeAdresse
        val adresse = eingabe("you@example.com", MAIL, bekannt)
        val code = eingabe("Code", InputType.TYPE_CLASS_NUMBER, null)
        val text = if (bekannt != null) "We sent a code to $bekannt. You can switch to your mail app, this window stays. Only the newest code works."
            else "Enter your e-mail address and the newest code we sent you. A code is valid for one hour."
        Konto.codeFensterOffen = true
        formular("Enter the code", text, if (bekannt != null) listOf(code) else listOf(adresse, code), "Sign in",
            zusatz = "Send a new code" to { f -> f.schliessen(); Konto.codeFensterOffen = false; mail() },
            abbruch = { Konto.codeFensterOffen = false }) { f ->
            val m = bekannt ?: adresse.text.toString().trim()
            val c = code.text.toString().filter { it.isDigit() }
            if (m.isBlank()) return@formular f.fehler("Enter your e-mail address first.")
            if (c.length < 6) return@formular f.fehler("Enter the code from the e-mail.")
            f.laeuft("Signing in …")
            imHintergrund {
                val fehler = dienst.codeEinloesen(m, c)
                if (fehler == null) Konto.codeErledigt()
                a.runOnUiThread { if (fehler != null) f.fehler(fehler) else angemeldet(f, m) }
            }
        }
    }

    private fun passwort(neu: Boolean) {
        val mail = eingabe("you@example.com", MAIL, Konto.codeAdresse)
        val pw = eingabe(if (neu) "Password (8 characters or more)" else "Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, null)
        formular(if (neu) "Create an account" else "Sign in", null, listOf(mail, pw), if (neu) "Create" else "Sign in") { f ->
            val m = mail.text.toString().trim(); val p = pw.text.toString()
            f.laeuft(if (neu) "Creating …" else "Signing in …")
            imHintergrund {
                val r = if (neu) dienst.registrieren(m, p) else dienst.mitPasswort(m, p)
                val codeKommt = neu && r == null
                if (codeKommt) Konto.codeVerschickt(m) else if (r.isNullOrEmpty()) Konto.codeErledigt()
                a.runOnUiThread { when {
                    codeKommt -> { f.schliessen(); if (kann) code() else Konto.codeFensterOffen = true }
                    r.isNullOrEmpty() -> angemeldet(f, m)
                    else -> f.fehler(r)
                } }
            }
        }
    }

    private fun angemeldet(f: Formular, mail: String) {
        f.schliessen()
        if (kann) melden("Skytac account", "Signed in as $mail.")
    }

    private fun eingabe(hinweis: String, art: Int, wert: String?) = EditText(a).apply { hint = hinweis; inputType = art; setText(wert.orEmpty()) }

    /** Fenster, das bei einem Fehler offen bleibt: der Knopf schließt es nicht von selbst. */
    private inner class Formular(val d: AlertDialog, val zeile: TextView) {
        fun knopf(an: Boolean) { d.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = an; d.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = an }
        fun laeuft(t: String) { zeile.text = t; zeile.visibility = View.VISIBLE; knopf(false) }
        fun fehler(t: String) { zeile.text = t; zeile.visibility = View.VISIBLE; knopf(true) }
        fun schliessen() { if (d.isShowing && lebt) d.dismiss(); if (fenster === d) fenster = null }
    }

    private fun formular(titel: String, text: String?, felder: List<View>, ja: String, zusatz: Pair<String, (Formular) -> Unit>? = null, abbruch: () -> Unit = {}, tun: (Formular) -> Unit) {
        val zeile = TextView(a).apply { visibility = View.GONE; setPadding(8, 16, 8, 0) }
        val inhalt = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 8, 48, 0); felder.forEach { addView(it) }; addView(zeile) }
        val b = AlertDialog.Builder(a).setTitle(titel).setView(inhalt).setCancelable(false).setPositiveButton(ja, null).setNegativeButton("Cancel") { _, _ -> fenster = null; abbruch() }
        text?.let { b.setMessage(it) }
        zusatz?.let { b.setNeutralButton(it.first, null) }
        val d = b.create()
        val f = Formular(d, zeile)
        zeigen(d)
        // Erst nach show(): so schließt der Knopf das Fenster nicht von selbst.
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { tun(f) }
        zusatz?.let { z -> d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { z.second(f) } }
    }

    private fun zeigen(d: AlertDialog) { abbauen(); fenster = d; d.show() }

    private companion object { const val MAIL = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS }
}
