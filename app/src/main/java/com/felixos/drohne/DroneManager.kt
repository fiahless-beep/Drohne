package com.felixos.drohne

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import dji.sdk.keyvalue.key.BatteryKey
import dji.sdk.keyvalue.key.DJIKey
import dji.sdk.keyvalue.key.DJIKeyInfo
import dji.sdk.keyvalue.key.FlightAssistantKey
import dji.sdk.keyvalue.key.FlightControllerKey
import dji.sdk.keyvalue.value.flightassistant.AuxiliaryLightMode
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.key.AirLinkKey
import dji.sdk.keyvalue.key.ProductKey
import dji.sdk.keyvalue.key.RemoteControllerKey
import dji.sdk.keyvalue.value.common.LocationCoordinate2D
import dji.sdk.keyvalue.value.common.LocationCoordinate3D
import dji.v5.common.error.IDJIError
import dji.v5.common.register.DJISDKInitEvent
import dji.v5.manager.KeyManager
import dji.v5.manager.SDKManager
import dji.v5.manager.interfaces.SDKManagerCallback
import dji.v5.network.DJINetworkManager
import dji.v5.network.IDJINetworkStatusListener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Aktueller Zustand von SDK und Drohne, so wie ihn die Oberfläche anzeigt. */
data class DroneState(
    val registered: Boolean = false,
    val registerError: String? = null,
    val connected: Boolean = false,
    val batteryPercent: Int? = null,
    val satellites: Int? = null,
    val location: LocationCoordinate3D? = null,
    val home: LocationCoordinate2D? = null,
    val headingDeg: Double? = null,
    val flying: Boolean = false,
    val motorsOn: Boolean = false,
    val rcConnected: Boolean = false,
    val airLinkConnected: Boolean = false,
    val productType: String? = null,
    /** Seriennummer des Fluggeräts (für Polizei, Versicherung, DJI-Reparatur). */
    val serial: String? = null,
    val landingConfirmationNeeded: Boolean = false,
    val landing: Boolean = false,
    /** Hinderniserkennung: null = unbekannt, "aktiv", "aus", oder "blind: vorn, hinten, …" (Sensoren sehen nichts, z. B. im Dunkeln). */
    val sensors: String? = null,
    /** DJI-Höhenlimit in m (Einstellung/Zone); fliegt die Mission höher, kappt die Drohne stillschweigend. */
    val heightLimitM: Int? = null,
    /** Windwarnung der Drohne: 0 = keine, 1 = mäßig, 2 = stark. */
    val windWarning: Int? = null,
    /** Wind, wie ihn die Drohne selbst aus ihrer Schräglage schätzt (nur im Flug sinnvoll): Stärke in m/s; null = kein Wert. */
    val windMs: Double? = null,
    /** Windrichtung laut Drohne als DJI-Name (NORTH, SOUTH_WEST, WINDLESS …). Ob DJI „Wind aus“ oder „Wind nach“ meint, ist am Gerät noch nicht gegengeprüft. */
    val windDir: String? = null,
    /** Kameraneigung (Gimbal) in Grad, −90 = senkrecht nach unten; null = unbekannt (nur Simulation gesetzt). */
    val gimbalPitchDeg: Double? = null,
) {
    val sensorsOk: Boolean get() = sensors == "aktiv"
}

/**
 * Verbindet die App mit dem DJI Mobile SDK v5: Initialisierung, Registrierung (App-Key),
 * Verbindung zur Drohne und Telemetrie (Akku, GPS, Position, Flugstatus).
 */
object DroneManager {
    private const val TAG = "Drohne"
    private val main = Handler(Looper.getMainLooper())

    @Volatile var state = DroneState()
        private set

    private val stateListeners = CopyOnWriteArrayList<(DroneState) -> Unit>()
    private val logListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val logLines = ArrayDeque<String>()

    fun addStateListener(l: (DroneState) -> Unit) { stateListeners += l; l(state) }
    fun removeStateListener(l: (DroneState) -> Unit) { stateListeners -= l }
    fun addLogListener(l: (String) -> Unit) { logListeners += l; synchronized(logLines) { logLines.forEach(l) } }
    fun removeLogListener(l: (String) -> Unit) { logListeners -= l }
    fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

    fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(Date()) + "  " + msg
        Log.i(TAG, msg)
        synchronized(logLines) {
            logLines.addLast(line)
            while (logLines.size > 200) logLines.removeFirst()
        }
        main.post { logListeners.forEach { it(line) } }
    }

    /** Echter Zustand (SDK/Drohne), auch während der Simulation weitergeführt. */
    @Volatile private var realState = DroneState()

    /** Time of the last value received from the drone (for the "still alive" display). */
    @Volatile var lastUpdateMs = 0L; private set

    private fun update(f: (DroneState) -> DroneState) {
        lastUpdateMs = System.currentTimeMillis()
        realState = f(realState)
        if (Simulator.active) return  // Simulation zeigt ihren eigenen Zustand
        state = realState
        val s = state
        main.post { stateListeners.forEach { it(s) } }
    }

    /** Zustand aus der Simulation anzeigen; null = Simulation beendet, zurück zum echten Zustand. */
    fun simulated(s: DroneState?) {
        state = s ?: realState
        val v = state
        main.post { stateListeners.forEach { it(v) } }
    }

    /** true, sobald SDKManager.init aufgerufen wurde (nur einmal pro App-Start). */
    @Volatile var initStarted = false
        private set
    /** true, sobald das SDK fertig initialisiert ist. Vorher dürfen keine SDK-Funktionen aufgerufen werden. */
    @Volatile var sdkReady = false
        private set

    /** Prüft vor einer Drohnen-Aktion, ob das SDK bereit ist; sonst Hinweis im Protokoll. */
    fun requireSdk(what: String): Boolean {
        if (sdkReady) return true
        log("$what geht noch nicht: DJI-SDK ist noch nicht gestartet")
        return false
    }

    /** Führt eine SDK-Aktion aus, ohne dass ein Fehler die App beendet. */
    fun safe(what: String, block: () -> Unit) {
        if (!requireSdk(what)) return
        try { block() } catch (t: Throwable) {
            log("$what fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun init(context: Context) {
        if (initStarted) return
        initStarted = true
        log("SDK wird gestartet …")
        SDKManager.getInstance().init(context, object : SDKManagerCallback {
            override fun onInitProcess(event: DJISDKInitEvent?, totalProcess: Int) {
                if (event == DJISDKInitEvent.INITIALIZE_COMPLETE) {
                    sdkReady = true
                    log("SDK bereit, registriere App bei DJI …")
                    SDKManager.getInstance().registerApp()
                }
            }

            override fun onRegisterSuccess() {
                log("Registrierung erfolgreich (App-Key gültig)")
                update { it.copy(registered = true, registerError = null) }
                startTelemetry()
                SelfTest.startListening()
                MissionController.init(context)
            }

            override fun onRegisterFailure(error: IDJIError?) {
                log("Registrierung fehlgeschlagen: ${error?.description() ?: error}")
                update { it.copy(registered = false, registerError = error?.description() ?: "unbekannt") }
            }

            override fun onProductConnect(productId: Int) {
                log("Drohne/Controller verbunden (Produkt $productId)")
                main.postDelayed({ logSnapshot("3 s nach Verbinden") }, 3000)
                main.postDelayed({ logSnapshot("10 s nach Verbinden") }, 10000)
            }

            override fun onProductDisconnect(productId: Int) {
                log("Verbindung getrennt (Produkt $productId)")
            }

            override fun onProductChanged(productId: Int) {
                log("Produkt gewechselt: $productId")
            }

            override fun onDatabaseDownloadProgress(current: Long, total: Long) {
                if (total > 0 && current == total) log("Flugsperrzonen-Datenbank aktualisiert")
            }

            override fun onRemoteServerStateUpdated(state: dji.open.pilot.client.manager.ServerState?) {}
            override fun onRemoteServerCompatibleError(error: IDJIError?) {}
        })

        // Ohne Internet beim ersten Start schlägt die Registrierung fehl; sobald Netz da ist, erneut versuchen.
        DJINetworkManager.getInstance().addNetworkStatusListener(object : IDJINetworkStatusListener {
            override fun isNetworkAvailable(available: Boolean) {
                if (available && !SDKManager.getInstance().isRegistered) {
                    log("Netz verfügbar, Registrierung erneut")
                    SDKManager.getInstance().registerApp()
                }
            }
        })
    }

    private val holder = Any()

    /** Alle beobachteten Werte, damit sie zusätzlich regelmäßig abgefragt werden können. */
    private val polls = CopyOnWriteArrayList<() -> Unit>()
    private val pollErrors = HashSet<String>()
    private var polling = false

    private fun <T> watch(info: DJIKeyInfo<T>, apply: (DroneState, T?) -> DroneState) {
        val key: DJIKey<T> = KeyTools.createKey(info)
        val name = info.toString().substringAfterLast('.')
        try {
            KeyManager.getInstance().listen(key, holder) { _, new -> update { apply(it, new) } }
        } catch (t: Throwable) { log("Beobachten von $name fehlgeschlagen: ${t.message}") }
        // Rückfall: Wert auch direkt abfragen (falls Meldungen ausbleiben).
        polls += {
            try {
                val v = KeyManager.getInstance().getValue(key)
                if (v != null) update { apply(it, v) }  // null = kein Wert, nicht „Wert weg“
            } catch (t: Throwable) {
                if (pollErrors.add(name)) log("Abfrage $name: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        polls[polls.size - 1]()
    }

    private fun startPolling() {
        if (polling) return
        polling = true
        val tick = object : Runnable {
            override fun run() {
                Thread { polls.forEach { it() } }.start()
                main.postDelayed(this, 2000)
            }
        }
        main.postDelayed(tick, 2000)
    }

    /** Einmalige Momentaufnahme ins Protokoll, um Verbindungsprobleme einzugrenzen. */
    fun logSnapshot(reason: String) {
        val s = state
        log("[$reason] Contr=${s.rcConnected} Funk=${s.airLinkConnected} Drohne=${s.connected} Typ=${s.productType} SN=${s.serial} Akku=${s.batteryPercent}")
    }

    private fun startTelemetry() {
        watch(RemoteControllerKey.KeyConnection) { s, v -> s.copy(rcConnected = v == true) }
        try {
            KeyManager.getInstance().listen(KeyTools.createKey(RemoteControllerKey.KeyPairingStatus), this) { _, v ->
                log("Kopplung: $v")
            }
        } catch (t: Throwable) { log("Kopplungsstatus nicht lesbar: ${t.message}") }
        watch(AirLinkKey.KeyConnection) { s, v -> s.copy(airLinkConnected = v == true) }
        watch(ProductKey.KeyProductType) { s, v -> s.copy(productType = v?.name) }
        watch(FlightControllerKey.KeySerialNumber) { s, v -> val sn = v?.toString()?.takeIf { it.isNotBlank() }; if (sn != null && sn != s.serial) log("Seriennummer Fluggerät: $sn"); s.copy(serial = sn ?: s.serial) }
        watch(FlightControllerKey.KeyConnection) { s, v -> s.copy(connected = v == true) }
        watch(BatteryKey.KeyChargeRemainingInPercent) { s, v -> s.copy(batteryPercent = v) }
        watch(FlightControllerKey.KeyGPSSatelliteCount) { s, v -> s.copy(satellites = v) }
        watch(FlightControllerKey.KeyAircraftLocation3D) { s, v -> s.copy(location = v) }
        watch(FlightControllerKey.KeyHomeLocation) { s, v -> s.copy(home = v) }
        watch(FlightControllerKey.KeyCompassHeading) { s, v -> s.copy(headingDeg = v) }
        watch(FlightControllerKey.KeyIsFlying) { s, v -> s.copy(flying = v == true) }
        watch(dji.sdk.keyvalue.key.GimbalKey.KeyGimbalAttitude) { s, v -> s.copy(gimbalPitchDeg = v?.pitch ?: s.gimbalPitchDeg) }
        // Stick deflection during a plan pauses it (pilot takes over).
        listOf(RemoteControllerKey.KeyStickLeftHorizontal, RemoteControllerKey.KeyStickLeftVertical, RemoteControllerKey.KeyStickRightHorizontal, RemoteControllerKey.KeyStickRightVertical).forEach { info ->
            try { KeyManager.getInstance().listen(KeyTools.createKey(info), holder) { _, v ->
                val aus = v != null && kotlin.math.abs(v.toInt()) > 200
                if (aus) stickAus.add(info) else if (stickAus.remove(info)) lastStickMs = System.currentTimeMillis()
                if (aus) { lastStickMs = System.currentTimeMillis(); MissionController.stickMoved(); FollowController.stickMoved() } } }
            catch (t: Throwable) { log("Stick watch failed: ${t.message}") }
        }
        watch(FlightControllerKey.KeyAreMotorsOn) { s, v -> s.copy(motorsOn = v == true) }
        // Landebestätigung: DJI hält kurz über dem Boden an und wartet auf ein Ja. Das gibt die App selbst.
        watch(FlightControllerKey.KeyHeightLimit) { s, v -> s.copy(heightLimitM = v) }
        // Felix 9.11. 17:06: „Höhenlimit noch nicht gelesen“ – der Wert kommt nicht von selbst, also aktiv bei der Drohne abfragen.
        polls += {
            if (state.heightLimitM == null && state.connected) try {
                KeyManager.getInstance().getValue(KeyTools.createKey(FlightControllerKey.KeyHeightLimit),
                    object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<Int> {
                        override fun onSuccess(v: Int?) { if (v != null) { log("DJI-Höhenlimit gelesen: $v m"); update { it.copy(heightLimitM = v) } } }
                        override fun onFailure(error: IDJIError) { if (pollErrors.add("HeightLimitAsync")) log("Höhenlimit abfragen fehlgeschlagen: ${error.description()}") }
                    })
            } catch (t: Throwable) { if (pollErrors.add("HeightLimitAsync")) log("Höhenlimit abfragen: ${t.message}") }
            if (state.sensors == "aus" && state.connected) try {
                dji.v5.manager.aircraft.perception.PerceptionManager.getInstance().getOverallObstacleAvoidanceEnabled(
                    object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<Boolean> {
                        override fun onSuccess(v: Boolean?) { if (v == true && obstacleTypeOn) update { it.copy(sensors = "aktiv") } }
                        override fun onFailure(error: IDJIError) {}
                    })
            } catch (_: Throwable) {}
        }
        watch(FlightControllerKey.KeyWindWarning) { s, v ->
            val lvl = when (v) { dji.sdk.keyvalue.value.flightcontroller.WindWarning.LEVEL_1 -> 1; dji.sdk.keyvalue.value.flightcontroller.WindWarning.LEVEL_2 -> 2; dji.sdk.keyvalue.value.flightcontroller.WindWarning.LEVEL_0 -> 0; else -> null }
            if (lvl != null && lvl != s.windWarning && (lvl > 0 || s.windWarning != null)) log(when (lvl) { 0 -> "Wind: keine Warnung mehr"; 1 -> "WIND: mäßige Windwarnung, nahe Gebäuden nicht fliegen"; else -> "WIND: STARKER WIND, sofort zurück und landen" })
            s.copy(windWarning = lvl ?: s.windWarning)
        }
        // Felix 22.11.2026: Windstärke und Richtung, die die Drohne selbst misst (DJI: Dezimeter pro Sekunde). Nur Anzeige und Protokoll.
        watch(FlightControllerKey.KeyWindSpeed) { s, v -> if (v == null || v < 0 || v > 500) s else s.copy(windMs = v / 10.0) }
        watch(FlightControllerKey.KeyWindDirection) { s, v ->
            if (v == null || v == dji.sdk.keyvalue.value.flightcontroller.WindDirection.UNKNOWN) s else s.copy(windDir = v.name)
        }
        watch(FlightControllerKey.KeyIsLandingConfirmationNeeded) { s, v -> s.copy(landingConfirmationNeeded = v == true) }
        watch(FlightControllerKey.KeyIsInLandingMode) { s, v -> s.copy(landing = v == true) }
        addStateListener { s -> if (s.landingConfirmationNeeded && !confirmSent) { confirmSent = true; confirmLanding("Drohne wartet auf Landebestätigung") } else if (!s.landingConfirmationNeeded) confirmSent = false }
        try {
            dji.v5.manager.aircraft.perception.PerceptionManager.getInstance().addObstacleDataListener { d -> obstacleData = d; obstacleDataMs = System.currentTimeMillis() }
        } catch (t: Throwable) { log("Hindernis-Abstände nicht lesbar: ${t.message}") }
        try {
            dji.v5.manager.aircraft.perception.PerceptionManager.getInstance().addPerceptionInformationListener { info ->
                val blind = buildList {
                    if (info.forwardObstacleAvoidanceWorking == false) add("vorn")
                    if (info.backwardObstacleAvoidanceWorking == false) add("hinten")
                    if (info.leftSideObstacleAvoidanceWorking == false) add("links")
                    if (info.rightSideObstacleAvoidanceWorking == false) add("rechts")
                    if (info.downwardObstacleAvoidanceWorking == false) add("unten")
                }
                bypass = info.obstacleAvoidanceType == dji.v5.manager.aircraft.perception.data.ObstacleAvoidanceType.BYPASS
                val text = when {
                    // Mini 4 Pro: der Hauptschalter ist über das SDK „Not supported“ und meldet dann immer aus → nur der Typ zählt (Felix 13.11., DJI Fly zeigte Brake).
                    (!overallUnsupported && !info.isOverallObstacleAvoidanceEnabled) || info.obstacleAvoidanceType == dji.v5.manager.aircraft.perception.data.ObstacleAvoidanceType.CLOSE -> "aus"
                    blind.isNotEmpty() -> "blind: " + blind.joinToString(", ")
                    else -> "aktiv"
                }
                if (text != state.sensors) { log("Hinderniserkennung: $text (${info.obstacleAvoidanceType}, Hauptschalter ${info.isOverallObstacleAvoidanceEnabled}${if (overallUnsupported) ", nicht unterstützt" else ""})"); update { it.copy(sensors = text) } }
            }
        } catch (t: Throwable) { log("Hinderniserkennung nicht abfragbar: ${t.message}") }
        startPolling()
        log("Telemetrie läuft")
    }

    /** Fernbedienung in den Kopplungsmodus schalten (danach Einschaltknopf der Drohne ~4 s halten). */
    fun requestPairing() = safe("Koppeln") {
        KeyManager.getInstance().performAction(
            KeyTools.createKey(RemoteControllerKey.KeyRequestPairing),
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) {
                    log("Fernbedienung ist im Kopplungsmodus: jetzt Einschaltknopf der Drohne ca. 4 s halten, bis sie piept")
                }
                override fun onFailure(error: IDJIError) { log("Koppeln fehlgeschlagen: ${error.description()}") }
            })
    }

    private var confirmSent = false

    /** Landung bestätigen (Drohne hängt ~0,5 m über dem Boden und wartet). */
    fun confirmLanding(reason: String) { if (Simulator.active) return; confirmLandingReal(reason) }
    private fun confirmLandingReal(reason: String) = safe("Landebestätigung") {
        log("$reason → bestätige Landung")
        KeyManager.getInstance().performAction(
            KeyTools.createKey(FlightControllerKey.KeyConfirmLanding),
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) { log("Landung bestätigt") }
                override fun onFailure(error: IDJIError) { log("Landebestätigung fehlgeschlagen: ${error.description()}") }
            })
    }

    /** Videoaufnahme beenden (nach Missionsende/Abbruch, falls ein Plan-Video noch läuft). Fehler = lief keine Aufnahme. */
    /** Videoaufnahme von der App aus starten (Probebild: falls die Drohne den Start am Wegpunkt nach einer Pause auslässt). Läuft sie schon, lehnt die Kamera ab; das ist in Ordnung. */
    fun startRecording(reason: String) { if (Simulator.active) return; safe("Video starten") {
        KeyManager.getInstance().performAction(
            KeyTools.createKey(dji.sdk.keyvalue.key.CameraKey.KeyStartRecord),
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) { log("$reason: Videoaufnahme von der App gestartet") }
                override fun onFailure(error: IDJIError) { log("$reason: Aufnahme-Start von der App abgelehnt (${error.description()}), läuft vermutlich schon") }
            })
    } }

    fun stopRecording(reason: String) { if (Simulator.active) return; safe("Video stoppen") {
        KeyManager.getInstance().performAction(
            KeyTools.createKey(dji.sdk.keyvalue.key.CameraKey.KeyStopRecord),
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) { log("$reason: Videoaufnahme beendet") }
                override fun onFailure(error: IDJIError) { }
            })
    } }

    /**
     * Abheben ohne Plan (Felix 22.11.2026: Knopf zum Langdrücken wie in DJI Fly, für den Schwebetest): die Drohne startet die Motoren,
     * steigt auf gut einen Meter und schwebt. Ob es erlaubt ist, entscheidet plan.Takeoff.problem; hier nur die Aktion.
     */
    fun takeOff() {
        if (Simulator.active) { log("Abheben per Knopf: in der Simulation nicht vorgesehen"); return }
        val s = state
        com.felixos.drohne.plan.Takeoff.problem(s.connected, s.flying, s.motorsOn, s.satellites, s.home?.latitude?.let { it != 0.0 } == true, s.batteryPercent, s.windWarning)
            ?.let { log("Abheben abgelehnt: $it"); return }
        // Nach einem Tiefflug steht noch dessen niedrige Rückkehrhöhe auf der Drohne: erst zurücksetzen, dann abheben.
        if (Heimhoehe.tief != null) {
            MissionController.say("Setting the return height, then taking off …")
            val b = MissionController.neuerBefehl()
            Heimhoehe.zuruecksetzen { ok ->
                val n = state
                val warum = if (!ok) "the drone did not confirm the normal return height" else if (MissionController.befehl != b) "another command came first"
                    else com.felixos.drohne.plan.Takeoff.problem(n.connected, n.flying, n.motorsOn, n.satellites, n.home?.latitude?.let { it != 0.0 } == true, n.batteryPercent, n.windWarning)
                if (warum == null) abhebenJetzt() else { log("Abheben abgelehnt: $warum"); MissionController.say("⚠ No takeoff: $warum.") }
            }
            return
        }
        abhebenJetzt()
    }
    private fun abhebenJetzt() {
        safe("Abheben") {
            log("Abheben per Knopf: Motoren an, steigt auf etwa 1,2 m und schwebt")
            KeyManager.getInstance().performAction(
                KeyTools.createKey(FlightControllerKey.KeyStartTakeoff),
                object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                    override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) { log("Abheben eingeleitet") }
                    override fun onFailure(error: IDJIError) { log("Abheben fehlgeschlagen: ${error.description()}") }
                })
        }
    }

    /** Landung auslösen (falls die Drohne nach der Mission nur schwebt). */
    fun startLanding() { if (Simulator.active) return; startLandingReal() }
    private fun startLandingReal() = safe("Landen") {
        KeyManager.getInstance().performAction(
            KeyTools.createKey(FlightControllerKey.KeyStartAutoLanding),
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) { log("Landung eingeleitet") }
                override fun onFailure(error: IDJIError) { log("Landen fehlgeschlagen: ${error.description()}") }
            })
    }

    /**
     * Landehelfer nach einer Mission: Schwebt die Drohne nach dem Heimflug tief und bewegt sich 8 s nicht,
     * bestätigt die App die Landung bzw. leitet sie ein. Endet, sobald die Drohne am Boden ist (max. 5 min).
     */
    /** Letzte Stickbewegung: wer steuert, wird vom Landehelfer nicht übersteuert (Felix 13.11.: „Automatik übernimmt immer wieder“). */
    @Volatile var lastStickMs = 0L; private set
    /** Gerade ausgelenkte Sticks. Die Drohne meldet womöglich nur Änderungen: ein ruhig gehaltener Stick zählt, bis er zurück in der Mitte ist. */
    private val stickAus = java.util.concurrent.ConcurrentHashMap.newKeySet<Any>()
    val pilotSteuert: Boolean get() = stickAus.isNotEmpty() || System.currentTimeMillis() - lastStickMs < 2000
    fun landingHelper() {
        if (Simulator.active) return
        val helperStart = System.currentTimeMillis()
        var stableSince = 0L
        var lastAlt = Double.NaN
        var tries = 0
        val tick = object : Runnable {
            override fun run() {
                val s = state
                if (!s.flying && !s.motorsOn) { log("Landehelfer: Drohne ist am Boden"); return }
                if (Heimhoehe.heimflugVerweigert) { log("Landehelfer: beendet, der Heimflug wurde nicht gestartet. Der Pilot fliegt zurück."); return }
                if (tries++ > 150) { log("Landehelfer: aufgegeben (5 min)"); return }
                if (lastStickMs > helperStart) { log("Landehelfer: beendet, der Pilot steuert (Sticks bewegt). Landung von Hand."); return }
                val alt = s.location?.altitude ?: Double.NaN
                val now = System.currentTimeMillis()
                if (s.landingConfirmationNeeded) {
                    confirmLanding("Landehelfer")
                } else if (!alt.isNaN() && alt < 8.0 && !lastAlt.isNaN() && kotlin.math.abs(alt - lastAlt) < 0.4) {
                    if (stableSince == 0L) stableSince = now
                    if (now - stableSince > 8_000) {
                        log(String.format(Locale.GERMANY, "Landehelfer: schwebt seit 8 s auf %.1f m", alt))
                        confirmLanding("Landehelfer"); startLanding(); stableSince = now
                    }
                } else stableSince = 0L
                lastAlt = alt
                main.postDelayed(this, 2000)
            }
        }
        main.postDelayed(tick, 2000)
    }

    /** Rückkehrhöhe (m) setzen, damit der Heimflug nicht unnötig hoch steigt. */
    fun setGoHomeHeight(h: Int, streng: Boolean, done: (Boolean) -> Unit) { if (Simulator.active) { log("Simulation: Rückkehrhöhe $h m"); done(true); return }; setGoHomeHeightReal(h, streng, done) }
    /** Rückkehrhöhe von der Drohne lesen; null = keine Antwort in 1,5 s. [done] genau einmal, auf dem UI-Thread. */
    fun readGoHomeHeight(done: (Int?) -> Unit) {
        var fertig = false
        fun ende(v: Int?) { main.post { if (!fertig) { fertig = true; done(v) } } }
        main.postDelayed({ ende(null) }, 1500)
        try {
            KeyManager.getInstance().getValue(KeyTools.createKey(FlightControllerKey.KeyGoHomeHeight), object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<Int> {
                override fun onSuccess(v: Int?) { ende(v) }
                override fun onFailure(error: IDJIError) { ende(null) }
            })
        } catch (_: Throwable) { ende(null) }
    }
    /** Rückkehrweg auf feste Höhe („Preset“ in DJI Fly) stellen und zurücklesen; [done] genau einmal, auf dem UI-Thread, nach höchstens 2 s. */
    fun festeRueckkehrhoehe(done: (Boolean) -> Unit) {
        if (Simulator.active) return done(true)
        val fix = dji.sdk.keyvalue.value.flightcontroller.GoHomePathMode.HEIGHT_FIXED
        var fertig = false
        fun ende(ok: Boolean, text: String) { main.post { if (!fertig) { fertig = true; log(text); done(ok) } } }
        main.postDelayed({ ende(false, "Rückkehrweg: keine Antwort der Drohne") }, 2000)
        try {
            val key = KeyTools.createKey(FlightControllerKey.KeyGoHomePathMode)
            KeyManager.getInstance().setValue(key, fix, object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
                override fun onSuccess() { try {
                    KeyManager.getInstance().getValue(key, object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.flightcontroller.GoHomePathMode> {
                        override fun onSuccess(v: dji.sdk.keyvalue.value.flightcontroller.GoHomePathMode?) { ende(v == fix, "Rückkehrweg: feste Höhe gesetzt, die Drohne meldet $v") }
                        override fun onFailure(error: IDJIError) { ende(false, "Rückkehrweg gesetzt, Zurücklesen fehlgeschlagen: ${error.description()}") }
                    })
                } catch (t: Throwable) { ende(false, "Rückkehrweg: ${t.message}") } }
                override fun onFailure(error: IDJIError) { ende(false, "Rückkehrweg: feste Höhe nicht gesetzt: ${error.description()}") }
            })
        } catch (t: Throwable) { ende(false, "Rückkehrweg: ${t.javaClass.simpleName} ${t.message}") }
    }
    /**
     * Schreiben und zurücklesen; [done] genau einmal, auf dem UI-Thread, nach höchstens 4 s. Nicht [streng] (normale Flüge) reicht,
     * dass die Drohne das Schreiben bestätigt; das hat sie in allen Flügen bis 12/2026 getan, das Zurücklesen ist neu.
     */
    private fun setGoHomeHeightReal(h: Int, streng: Boolean, done: (Boolean) -> Unit) {
        var fertig = false
        var geschrieben = false
        fun ende(ok: Boolean, text: String) { main.post { if (!fertig) { fertig = true; log(text); done(ok) } } }
        main.postDelayed({ ende(geschrieben && !streng, if (geschrieben) "Rückkehrhöhe: $h m, nicht zurückgelesen" else "Rückkehrhöhe $h m: keine Bestätigung der Drohne") }, 4000)
        try {
            val key = KeyTools.createKey(FlightControllerKey.KeyGoHomeHeight)
            KeyManager.getInstance().setValue(key, h,
                object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
                    override fun onSuccess() {
                        geschrieben = true
                        // Meldet die Drohne kurz noch den alten Wert, bis zu zweimal nachfragen.
                        fun nachlesen(n: Int) { KeyManager.getInstance().getValue(key, object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<Int> {
                            override fun onSuccess(v: Int?) { if (v == h) ende(true, "Rückkehrhöhe: $h m, zurückgelesen") else if (n < 2) main.postDelayed({ if (!fertig) try { nachlesen(n + 1) } catch (t: Throwable) { ende(false, "Rückkehrhöhe $h m: ${t.message}") } }, 300) else ende(false, "Rückkehrhöhe: $h m geschrieben, die Drohne meldet aber $v m") }
                            override fun onFailure(error: IDJIError) { ende(!streng, "Rückkehrhöhe $h m geschrieben, Zurücklesen fehlgeschlagen: ${error.description()}") }
                        }) }
                        nachlesen(0)
                    }
                    override fun onFailure(error: IDJIError) { ende(false, "Rückkehrhöhe $h m fehlgeschlagen: ${error.description()}") }
                })
        } catch (t: Throwable) { ende(false, "Rückkehrhöhe $h m: ${t.javaClass.simpleName} ${t.message}") }
    }

    /** DJI-Höhenlimit (Max Altitude) von Hand setzen (Felix 9.11.: Mehr … → Höhenlimit; stand in DJI Fly auf 15 m). */
    fun setHeightLimit(h: Int) { if (Simulator.active) { log("Simulation: Höhenlimit $h m"); return }; safe("Höhenlimit") {
        KeyManager.getInstance().setValue(KeyTools.createKey(FlightControllerKey.KeyHeightLimit), h,
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
                override fun onSuccess() { log("DJI-Höhenlimit auf $h m gesetzt") }
                override fun onFailure(error: IDJIError) { log("Höhenlimit $h m setzen fehlgeschlagen: ${error.description()} – bitte in DJI Fly unter Safety → Max Altitude") }
            })
    } }

    @Volatile private var obstacleTypeOn = false
    /** Hinderniserkennung steht auf Umfliegen (BYPASS): die Drohne weicht seitlich aus statt zu bremsen. */
    @Volatile var bypass = false; private set
    /** Letzte Abstandsmessung der Hinderniserkennung (Rohwerte der Drohne) und wann sie kam. */
    @Volatile private var obstacleData: dji.v5.manager.aircraft.perception.data.ObstacleData? = null
    @Volatile private var obstacleDataMs = 0L
    /**
     * Kurzfassung fürs Protokoll: nächstes Hindernis waagerecht (Rohwert und Winkel ab Flugrichtung), oben, unten.
     * „-“ = die Drohne liefert (gerade) keine Messung. Die Einheit ist ungeprüft (vermutlich mm), deshalb Rohwerte.
     */
    fun obstacleSummary(): String {
        val d = obstacleData ?: return "-"
        if (System.currentTimeMillis() - obstacleDataMs > 3000) return "-"
        return try {
            val h = d.horizontalObstacleDistance ?: emptyList()
            val step = d.horizontalAngleInterval
            var best = -1
            for (i in h.indices) { val v = h[i] ?: continue; if (v > 0 && (best < 0 || v < h[best])) best = i }
            (if (best >= 0) "${h[best]}@${best * step}°" else "frei") + "/n${h.size}/o${d.upwardObstacleDistance}/u${d.downwardObstacleDistance}"
        } catch (_: Throwable) { "?" }
    }

    @Volatile private var overallUnsupported = false
    /** Meldet die Drohne den Hauptschalter nicht und hat sie den Typ BRAKE bestätigt, gilt die Erkennung als an (der Listener meldet sich nicht von selbst neu). */
    private fun sensorsFromType() { if (overallUnsupported && obstacleTypeOn && state.sensors == "aus") { log("Hinderniserkennung: aktiv (Typ von der Drohne bestätigt, Hauptschalter nicht abfragbar)"); update { it.copy(sensors = "aktiv") } } }
    /** DJI-Hinderniserkennung: an = Bremsen (BRAKE), aus = CLOSE. Für den Handstart vom Balkon/aus dem Auto (Felix 9.11.). */
    fun setObstacleAvoidance(on: Boolean, reason: String = "") { if (Simulator.active) { log("Simulation: Hinderniserkennung ${if (on) "an" else "aus"}"); return }; safe("Hinderniserkennung") {
        val t = if (on) dji.v5.manager.aircraft.perception.data.ObstacleAvoidanceType.BRAKE else dji.v5.manager.aircraft.perception.data.ObstacleAvoidanceType.CLOSE
        val pm = dji.v5.manager.aircraft.perception.PerceptionManager.getInstance()
        // Felix 9.11. 17:06: nur der Typ reichte nicht – DJI Fly hatte die Erkennung insgesamt ausgeschaltet.
        if (on) pm.setOverallObstacleAvoidanceEnabled(true, object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
            override fun onSuccess() { log("Hinderniserkennung insgesamt eingeschaltet") }
            override fun onFailure(error: IDJIError) { if ((error.description() ?: "").contains("not supported", true)) { overallUnsupported = true; sensorsFromType() }; log("Hinderniserkennung insgesamt einschalten fehlgeschlagen: ${error.description()}") }
        })
        pm.setObstacleAvoidanceType(t,
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
                override fun onSuccess() { obstacleTypeOn = on; sensorsFromType(); log(if (on) "Hinderniserkennung wieder AN (Bremsen)${if (reason.isNotBlank()) " – $reason" else ""}" else if (reason.isNotBlank()) "HINDERNISERKENNUNG AUS – $reason" else "HINDERNISERKENNUNG AUS – nur für den Handstart, vorsichtig fliegen. Geht bei „Plan holen“/„Start“ automatisch wieder an.") }
                override fun onFailure(error: IDJIError) { log("Hinderniserkennung ${if (on) "einschalten" else "ausschalten"} fehlgeschlagen: ${error.description()} – in DJI Fly unter Safety → Obstacle Avoidance") }
            })
    } }

    /** Hinderniserkennung „Umfliegen“ (BYPASS) wie in DJI Fly. */
    fun setObstacleAvoidanceBypass() { if (Simulator.active) { log("Simulation: Hinderniserkennung Umfliegen"); return }; safe("Hinderniserkennung") {
        val pm = dji.v5.manager.aircraft.perception.PerceptionManager.getInstance()
        pm.setOverallObstacleAvoidanceEnabled(true, object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
            override fun onSuccess() {}
            override fun onFailure(error: IDJIError) { log("Hinderniserkennung insgesamt einschalten fehlgeschlagen: ${error.description()}") }
        })
        pm.setObstacleAvoidanceType(dji.v5.manager.aircraft.perception.data.ObstacleAvoidanceType.BYPASS, object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
            override fun onSuccess() { obstacleTypeOn = true; log("Hinderniserkennung: Umfliegen") }
            override fun onFailure(error: IDJIError) { log("Hinderniserkennung Umfliegen fehlgeschlagen: ${error.description()}") }
        })
    } }

    /** Schaltet die Hinderniserkennung wieder ein, falls sie aus ist (vor Plan holen/Start). */
    fun ensureObstacleAvoidance(reason: String) { if (state.sensors == "aus") setObstacleAvoidance(true, reason) }

    /** Landelampe unten: "an", "aus" oder "auto" (Standard: nur beim Landen). */
    fun setBottomLight(mode: String) { if (Simulator.active) { log("Simulation: Landelampe $mode"); return }; setBottomLightReal(mode) }
    private fun setBottomLightReal(mode: String) = safe("Licht") {
        val m = when (mode) { "an" -> AuxiliaryLightMode.ON; "aus" -> AuxiliaryLightMode.OFF; else -> AuxiliaryLightMode.AUTO }
        KeyManager.getInstance().setValue(
            KeyTools.createKey(FlightAssistantKey.KeyBottomAuxiliaryLightMode), m,
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallback {
                override fun onSuccess() { log("Landelampe: $mode") }
                override fun onFailure(error: IDJIError) { log("Landelampe $mode fehlgeschlagen: ${error.description()}") }
            })
    }

    /** Rückkehr zum Startpunkt auslösen (Notfallknopf). */
    fun goHome() { if (Simulator.active) { Simulator.goHome(); return }; goHomeReal() }
    private fun goHomeReal() = safe("Rückkehr") {
        KeyManager.getInstance().performAction(
            KeyTools.createKey(FlightControllerKey.KeyStartGoHome),
            object : dji.v5.common.callback.CommonCallbacks.CompletionCallbackWithParam<dji.sdk.keyvalue.value.common.EmptyMsg> {
                override fun onSuccess(t: dji.sdk.keyvalue.value.common.EmptyMsg?) { log("Rückkehr zum Startpunkt ausgelöst"); landingHelper() }
                override fun onFailure(error: IDJIError) { log("Rückkehr fehlgeschlagen: ${error.description()}") }
            })
    }
}
