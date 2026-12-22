package com.felixos.drohne

import android.app.Activity
import android.app.AlertDialog
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Felix 22.12.2026: „Send code“, in die Mail-App, zurück: das Fenster für den Code muss noch da sein. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class KontoAnmeldungTest {
    private class Netz : KontoAnmeldung.Dienst {
        var verschickt = 0; var eingeloest: Pair<String, String>? = null; var antwort: String? = null
        override fun codeAnfordern(mail: String): String? { verschickt++; return antwort }
        override fun codeEinloesen(mail: String, code: String): String? { eingeloest = mail to code; return antwort }
        override fun registrieren(mail: String, passwort: String): String? = antwort
        override fun mitPasswort(mail: String, passwort: String): String? = antwort
    }
    private val netz = Netz()
    private val meldungen = mutableListOf<String>()

    /** Wie MainActivity: ein Fensterhalter je Activity, weiter() bei jedem onResume. */
    private fun neu(a: Activity) = KontoAnmeldung(a, netz, { it() }) { _, m -> meldungen += m }
    private fun activity() = Robolectric.buildActivity(Activity::class.java).setup()

    @Before fun leer() { Konto.init(RuntimeEnvironment.getApplication()); Konto.abmelden() }

    private fun ruhe() = shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun alle(v: View): List<View> = if (v is ViewGroup) (0 until v.childCount).flatMap { alle(v.getChildAt(it)) } + v else listOf(v)
    private fun felder(d: AlertDialog) = alle(d.window!!.decorView).filterIsInstance<EditText>()
    private fun texte(d: AlertDialog) = alle(d.window!!.decorView).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }.joinToString("|") { it.text }
    private fun waehle(k: KontoAnmeldung, i: Int) { k.starten(); ruhe(); shadowOf(k.fenster).clickOnItem(i); ruhe() }
    private fun ja(k: KontoAnmeldung) { k.fenster!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); ruhe() }
    private fun codeSenden(k: KontoAnmeldung) { waehle(k, 0); felder(k.fenster!!)[0].setText("pilot@example.com"); ja(k) }

    @Test fun windowIsStillThereAfterSwitchingToTheMailApp() {
        val c = activity(); val k = neu(c.get()); codeSenden(k)
        val d = k.fenster!!
        assertTrue(texte(d), texte(d).contains("We sent a code to pilot@example.com"))
        c.pause().stop(); c.restart().start().resume(); k.weiter(); ruhe()
        assertTrue(d.isShowing); assertEquals("kein zweites Fenster", d, k.fenster)
    }

    @Test fun windowComesBackWhenAndroidRebuildsTheActivityOrTheApp() {
        val c = activity(); val k = neu(c.get()); codeSenden(k); val alt = k.fenster
        c.pause().stop(); k.abbauen(); c.destroy()
        val k2 = neu(activity().get()); k2.weiter(); ruhe()
        assertTrue(k2.fenster!!.isShowing); assertNotSame(alt, k2.fenster)
        felder(k2.fenster!!)[0].setText("123 456"); ja(k2)
        assertEquals("pilot@example.com" to "123456", netz.eingeloest)
        assertEquals("ohne neuen Code", 1, netz.verschickt)
        assertEquals(listOf("Signed in as pilot@example.com."), meldungen)
        assertNull(k2.fenster); k2.weiter(); assertNull("nach der Anmeldung kommt es nicht wieder", k2.fenster)
    }

    @Test fun tappingBesideOrBackKeepsTheWindow() {
        val k = neu(activity().get()); codeSenden(k); val d = k.fenster!!
        val t = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, -500f, -500f, 0); d.onTouchEvent(t); t.recycle()
        d.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)); d.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)); ruhe()
        assertTrue(d.isShowing)
    }

    @Test fun wrongCodeKeepsTheWindowAndSaysWhy() {
        val k = neu(activity().get()); codeSenden(k); val d = k.fenster!!
        netz.antwort = "Wrong or expired code."
        felder(d)[0].setText("000000"); ja(k)
        assertTrue(d.isShowing); assertTrue(texte(d).contains("Wrong or expired code.")); assertTrue(d.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
    }

    @Test fun failedSendKeepsTheAddress() {
        netz.antwort = "A code was just sent. Wait a minute before asking again."
        val k = neu(activity().get()); codeSenden(k)
        assertEquals("pilot@example.com", felder(k.fenster!!)[0].text.toString()); assertTrue(texte(k.fenster!!).contains("Wait a minute"))
        assertFalse(Konto.codeFensterOffen)
    }

    @Test fun iAlreadyHaveACodeAsksForTheAddressWhenThePhoneDoesNotKnowIt() {
        val k = neu(activity().get()); waehle(k, 1)
        val f = felder(k.fenster!!); assertEquals(2, f.size)
        f[0].setText("pilot@example.com"); f[1].setText("654321"); ja(k)
        assertEquals("pilot@example.com" to "654321", netz.eingeloest); assertEquals(0, netz.verschickt)
    }

    @Test fun cancelStaysClosedButTheCodeCanStillBeEntered() {
        val k = neu(activity().get()); codeSenden(k)
        k.fenster!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick(); ruhe()
        k.weiter(); assertNull(k.fenster)
        waehle(k, 1); assertEquals("Adresse ist noch bekannt", 1, felder(k.fenster!!).size)
    }

    @Test fun noWindowOverAFlyingDroneAndItComesBackAfterwards() {
        var amBoden = true
        val k = KontoAnmeldung(activity().get(), netz, { it() }, darf = { amBoden }) { _, m -> meldungen += m }
        waehle(k, 0); felder(k.fenster!!)[0].setText("pilot@example.com"); amBoden = false; ja(k)
        assertNull("Code verschickt, aber die Motoren laufen", k.fenster)
        k.weiter(); assertNull(k.fenster)
        amBoden = true; k.weiter(); ruhe(); assertTrue(texte(k.fenster!!).contains("We sent a code to pilot@example.com"))
    }
}
