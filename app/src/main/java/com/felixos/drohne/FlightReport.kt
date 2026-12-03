package com.felixos.drohne

import android.content.Context
import android.util.Base64
import dji.sdk.keyvalue.value.camera.CameraStorageLocation
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.datacenter.MediaDataCenter
import dji.v5.manager.datacenter.media.MediaFile
import dji.v5.manager.datacenter.media.MediaFileDownloadListener
import dji.v5.manager.datacenter.media.MediaFileFilter
import dji.v5.manager.datacenter.media.MediaFileListDataSource
import dji.v5.manager.datacenter.media.PullMediaFileListParam
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rückweg zu Claude: Flugprotokoll als Datei, Fotos von der Drohne holen,
 * beides ins Repo hochladen (Ordner fluege/<flug>/). Braucht einen GitHub-Token (Einstellungen).
 */
object FlightReport {
    private const val OWNER = "fiahless-beep"
    private const val REPO = "Drohne"
    private const val PREFS = "drohne"
    private const val KEY_TOKEN = "github_token"

    private lateinit var root: File
    private var flightDir: File? = null
    private var flightStartMs = 0L
    private var busy = false

    fun init(c: Context) {
        root = File(c.getExternalFilesDir(null), "fluege").apply { mkdirs() }
        DroneManager.addLogListener { line -> flightDir?.let { File(it, "protokoll.txt").appendText(line + "\n") } }
    }

    fun token(c: Context): String? = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)?.ifBlank { null }
    fun saveToken(c: Context, t: String) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TOKEN, t.trim()).apply()

    /** Neuen Flugordner anlegen; ab jetzt landet jede Protokollzeile auch in der Datei. */
    fun startFlight(name: String) {
        flightStartMs = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.GERMANY).format(Date(flightStartMs))
        flightDir = File(root, "${stamp}_$name").apply { mkdirs() }
        DroneManager.log("Flugprotokoll: ${flightDir!!.name}/protokoll.txt")
        startTelemetry()
        logStorage("vor dem Flug")
    }

    private var telemetryOn = false
    /** Alle 2 s Position, Höhe, Akku und Missionszustand in die Protokolldatei (nicht ins Bildschirm-Log), solange die Drohne fliegt (13.11.: ohne Flugdaten war kein Stopp erklärbar). */
    private fun startTelemetry() {
        if (telemetryOn) return
        telemetryOn = true
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        var groundTicks = 0
        h.postDelayed(object : Runnable { override fun run() {
            val s = DroneManager.state; val d = flightDir
            if (s.flying) groundTicks = 0 else groundTicks++
            if (!s.flying && groundTicks == 3) MissionController.landed()
            if (d != null && (s.flying || groundTicks < 3)) try {
                val l = s.location
                File(d, "protokoll.txt").appendText(String.format(Locale.US, "%s  T %.6f %.6f h=%.1f akku=%s fliegt=%s mission=%s wp=%d wind=%s hind=%s\n",
                    SimpleDateFormat("HH:mm:ss", Locale.GERMANY).format(Date()), l?.latitude ?: 0.0, l?.longitude ?: 0.0, l?.altitude ?: 0.0, s.batteryPercent, s.flying, MissionController.executeState, MissionController.currentWaypointIndex, s.windWarning, DroneManager.obstacleSummary()))
            } catch (_: Throwable) {}
            h.postDelayed(this, 2000)
        } }, 2000)
    }

    val currentFlightName: String? get() = flightDir?.name
    fun currentFlightDir(): File? = flightDir
    /** Die letzten Flugordner auf dem Handy, neueste zuerst (für das Nachladen nach einem Tag ohne Token/Netz). */
    fun recentFlightDirs(n: Int): List<File> = root.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() }?.take(n) ?: emptyList()
    /** Protokolldatei des laufenden bzw. letzten Flugs dieser Sitzung (für den Live-Draht). */
    fun currentFlightFile(): File? = flightDir?.let { File(it, "protokoll.txt") }?.takeIf { it.isFile }

    /**
     * Fotos seit Flugbeginn von der Drohne laden und, wenn ein Token da ist, alles hochladen.
     * Läuft im Hintergrund; Fortschritt im Protokoll.
     */
    fun collectAndUpload(c: Context, onDone: (Boolean) -> Unit = {}) {
        if (busy) { DroneManager.log("Fotos: läuft schon"); return }
        val dir = flightDir ?: run {
            // Kein Flug in dieser Sitzung: trotzdem Ordner anlegen, damit „Fotos holen“ immer geht.
            startFlight("manuell"); flightStartMs = 0L; flightDir!!
        }
        busy = true
        Thread {
            var ok = false
            try {
                val photos = downloadPhotos(dir)
                DroneManager.log("Fotos geladen: ${photos.size}")
                val token = uploadKey(c)
                if (token == null) {
                    DroneManager.log("Nicht angemeldet: Dateien bleiben auf dem Handy (${dir.absolutePath})")
                } else {
                    // Fotos verkleinert hochladen (rund 2000 Pixel, Ort und Zeit bleiben in der Datei): 80 Vermessungsfotos sind
                    // so in Minuten oben statt in einer Stunde. Die Originale bleiben auf der Drohne und auf dem Handy.
                    val klein = File(dir, "klein").apply { mkdirs() }
                    val files = (photos.map { verkleinern(it, File(klein, it.name)) ?: it } + File(dir, "protokoll.txt")).filter { it.exists() && it.length() > 0 }
                    var n = 0
                    files.forEachIndexed { i, f ->
                        if (uploadFile(token, "fluege/${dir.name}/${f.name}", f)) n++
                        if ((i + 1) % 10 == 0) DroneManager.log("Hochgeladen: ${i + 1} von ${files.size} …")
                    }
                    DroneManager.log("Hochgeladen: $n von ${files.size} Dateien → ${if (token == KONTO) "Skytac-Konto" else "github.com/$OWNER/$REPO/tree/main"}/fluege/${dir.name}")
                    ok = n == files.size
                }
            } catch (t: Throwable) {
                DroneManager.log("Fotos/Upload fehlgeschlagen: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                busy = false
                onDone(ok)
            }
        }.start()
    }

    /**
     * Flugaufzeichnungen des DJI-SDK (Ordner FlightRecord, Textdateien, verschlüsselt, mit DJIs Parser lesbar) ins Repo laden:
     * fluege/aufzeichnungen/<Datei>. Nur Dateien, die noch nicht hochgeladen wurden (Name+Größe gemerkt).
     * Felix 8.11.: Absturzanalyse ohne die 2-GB-Blackbox der Drohne.
     */
    fun uploadFlightRecords(c: Context, onDone: (Int) -> Unit = {}) {
        if (busy) { DroneManager.log("Aufzeichnungen: Upload läuft schon"); return }
        val token = uploadKey(c) ?: run { DroneManager.log("Nicht angemeldet: Skytac-Konto fehlt (Set → Data → Skytac account)"); onDone(-1); return }
        busy = true
        Thread {
            var n = 0
            try {
                val dirs = mutableListOf<File>()
                try {
                    val fm = dji.v5.manager.aircraft.flightrecord.FlightLogManager.getInstance()
                    fm.flightRecordPath?.let { dirs += File(it) }
                    fm.flyClogPath?.let { dirs += File(it) }
                } catch (t: Throwable) { DroneManager.log("Aufzeichnungspfad vom SDK nicht lesbar: ${t.message}") }
                // Rückfall: bekannte Orte unter dem App-Speicher
                c.getExternalFilesDir(null)?.let { base -> dirs += listOf(File(base, "FlightRecord"), File(base.parentFile, "FlightRecord"), File(base, "DJI/FlightRecord")) }
                val files = dirs.filter { it.isDirectory }.flatMap { d -> d.walkTopDown().maxDepth(2).filter { it.isFile && it.length() in 1..60_000_000 }.toList() }.distinctBy { it.absolutePath }
                DroneManager.log("Aufzeichnungen gefunden: ${files.size} in ${dirs.filter { it.isDirectory }.joinToString { it.absolutePath }}")
                val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val done = prefs.getStringSet("aufzeichnungen_hochgeladen", emptySet())!!.toMutableSet()
                val todo = files.filter { "${it.name}:${it.length()}" !in done }.sortedByDescending { it.lastModified() }.take(30)
                DroneManager.log("Davon neu: ${todo.size}")
                // Zuerst die eigenen, lesbaren Flugprotokolle (fluege/<flug>/protokoll.txt), die noch fehlen: klein und am wichtigsten (13.11.: kamen erst nach den großen DJI-Dateien).
                root.listFiles()?.filter { it.isDirectory }?.forEach { d ->
                    val pf = File(d, "protokoll.txt")
                    if (pf.isFile && pf.length() > 0 && "${d.name}/protokoll:${pf.length()}" !in done) {
                        if (uploadFile(token, "fluege/${d.name}/protokoll.txt", pf)) { n++; done += "${d.name}/protokoll:${pf.length()}" }
                    }
                }
                todo.forEach { f ->
                    val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.GERMANY).format(Date(f.lastModified()))
                    if (uploadFile(token, "fluege/aufzeichnungen/${stamp}_${f.name}", f)) { n++; done += "${f.name}:${f.length()}" }
                }
                prefs.edit().putStringSet("aufzeichnungen_hochgeladen", done).apply()
                DroneManager.log("Aufzeichnungen hochgeladen: $n von ${todo.size} → github.com/$OWNER/$REPO/tree/main/fluege/aufzeichnungen")
            } catch (t: Throwable) {
                DroneManager.log("Aufzeichnungen: ${t.javaClass.simpleName}: ${t.message}")
            } finally { busy = false; onDone(n) }
        }.start()
    }

    /** Einen Text (z. B. Selbsttest) als Datei ins Repo laden; onDone(true) bei Erfolg, null-Token → false. */
    fun uploadText(c: Context, path: String, text: String, onDone: (Boolean) -> Unit) {
        val token = uploadKey(c) ?: run { DroneManager.log("Nicht angemeldet: Skytac-Konto fehlt (Set → Data → Skytac account)"); onDone(false); return }
        Thread {
            val ok = try {
                val f = File(c.cacheDir, File(path).name).apply { writeText(text) }
                uploadFile(token, path, f).also { f.delete() }
            } catch (t: Throwable) { DroneManager.log("Upload $path: ${t.message}"); false }
            if (ok) DroneManager.log("Hochgeladen: github.com/$OWNER/$REPO/blob/main/$path")
            onDone(ok)
        }.start()
    }

    private val EXIF_FELDER = arrayOf("GPSLatitude", "GPSLatitudeRef", "GPSLongitude", "GPSLongitudeRef", "GPSAltitude", "GPSAltitudeRef",
        "DateTime", "DateTimeOriginal", "Make", "Model", "FocalLength", "FocalLengthIn35mmFilm", "Orientation")

    /** Ein Foto auf rund 2000 Pixel Kantenlänge verkleinern; Ort, Zeit und Brennweite wandern mit. null = ging nicht, dann zählt das Original. */
    private fun verkleinern(quelle: File, ziel: File): File? = try {
        if (ziel.exists() && ziel.length() > 0) ziel else {
            val mass = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(quelle.path, mass)
            var teiler = 1
            while (maxOf(mass.outWidth, mass.outHeight) / (teiler * 2) >= 2000) teiler *= 2
            if (teiler == 1) null else {
                val bild = android.graphics.BitmapFactory.decodeFile(quelle.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = teiler }) ?: throw IllegalStateException("nicht lesbar")
                FileOutputStream(ziel).use { bild.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }
                bild.recycle()
                val von = android.media.ExifInterface(quelle.path); val nach = android.media.ExifInterface(ziel.path)
                EXIF_FELDER.forEach { k -> von.getAttribute(k)?.let { nach.setAttribute(k, it) } }
                nach.saveAttributes()
                ziel
            }
        }
    } catch (t: Throwable) { DroneManager.log("Foto ${quelle.name} verkleinern: ${t.message}"); ziel.delete(); null }

    /** Holt die Fotoliste von der Drohne und lädt alle Fotos, die nach Flugbeginn entstanden sind. */
    private fun downloadPhotos(dir: File): List<File> {
        logStorage("nach dem Flug")
        val mm = MediaDataCenter.getInstance().mediaManager
        // Erst die SD-Karte, dann der interne Speicher (13.11.: nach einem Fotoflug meldete die SD-Karte 0 Dateien).
        for (loc in listOf(CameraStorageLocation.SDCARD, CameraStorageLocation.INTERNAL)) {
            val where = if (loc == CameraStorageLocation.SDCARD) "SD-Karte" else "interner Speicher"
            try {
                mm.setMediaFileDataSource(MediaFileListDataSource.Builder().setLocation(loc).setIndexType(ComponentIndexType.LEFT_OR_MAIN).build())
                await("Kameramodus Wiedergabe") { cb -> mm.enable(cb) }
                try {
                    DroneManager.log("Hole Fotoliste von der Drohne ($where) …")
                    var all = liste(mm, MediaFileFilter.PHOTO, 300)
                    // 3.12.: nach 80 Vermessungsfotos meldete die Liste 0. Zweiter Versuch ohne Filter und ohne Obergrenze.
                    if (all.isEmpty()) { DroneManager.log("Fotoliste ($where) leer, zweiter Versuch ohne Filter …"); all = liste(mm, MediaFileFilter.ALL, -1).filter { it.fileName.endsWith(".jpg", true) || it.fileName.endsWith(".jpeg", true) || it.fileName.endsWith(".dng", true) } }
                    // Ohne Flug in dieser Sitzung (App neu gestartet, Knopf von Hand): alles aus den drei Stunden vor dem
                    // neuesten Foto, gemessen an der Uhr der Drohne. Das ist der letzte Flugtag, nicht nur fünf Bilder.
                    val neuestes = all.filter { it.isValid }.maxOfOrNull { fileTimeMs(it) } ?: 0L
                    val wanted = all.filter { it.isValid && (if (flightStartMs == 0L) fileTimeMs(it) >= neuestes - 3 * 3600_000L else fileTimeMs(it) >= flightStartMs - 60_000) }
                        .sortedBy { fileTimeMs(it) }
                    DroneManager.log("Fotos auf der Drohne ($where): ${all.size}, zu diesem Flug: ${wanted.size}" +
                        (all.maxByOrNull { fileTimeMs(it) }?.let { " · neuestes ${it.fileName} von ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.GERMANY).format(Date(fileTimeMs(it)))} (Drohnenuhr)" } ?: ""))
                    if (wanted.isNotEmpty()) return wanted.mapNotNull { mf -> downloadOne(mf, File(dir, mf.fileName)) }
                } finally {
                    try { await("Kameramodus zurück") { cb -> mm.disable(cb) } } catch (_: Throwable) {}
                }
            } catch (t: Throwable) { DroneManager.log("Fotoliste ($where): ${t.message}") }
        }
        return emptyList()
    }

    /**
     * Dateiliste der Kamera holen. Die Rückmeldung des Abrufs kommt, sobald er angenommen ist; gefüllt ist die Liste erst,
     * wenn ihr Zustand UP_TO_DATE meldet (3.12.2026: sofort gelesen war sie leer). Darum bis zu 60 s darauf warten.
     */
    private fun liste(mm: dji.v5.manager.interfaces.IMediaManager, filter: MediaFileFilter, count: Int): List<MediaFile> {
        await("Fotoliste") { cb -> mm.pullMediaFileListFromCamera(PullMediaFileListParam.Builder().filter(filter).count(count).mediaFileIndex(-1).build(), cb) }
        val ende = System.currentTimeMillis() + 60_000
        var gesehen = false
        while (System.currentTimeMillis() < ende) {
            val st = mm.mediaFileListState
            if (st == dji.v5.manager.datacenter.media.MediaFileListState.UPDATING) gesehen = true
            val n = mm.mediaFileListData?.data?.size ?: 0
            if (st == dji.v5.manager.datacenter.media.MediaFileListState.UP_TO_DATE && (n > 0 || gesehen || System.currentTimeMillis() > ende - 52_000)) break
            Thread.sleep(250)
        }
        DroneManager.log("Fotoliste: Zustand ${mm.mediaFileListState}, Einträge ${mm.mediaFileListData?.data?.size ?: 0}")
        return mm.mediaFileListData?.data?.toList() ?: emptyList()
    }

    /** Speicherzustand der Kamera ins Protokoll: welcher Speicher aktiv ist, ob die Karte steckt, wie viele Fotos noch passen (Differenz vor/nach dem Flug = gemachte Fotos). */
    fun logStorage(label: String) {
        DjiSettings.read(dji.sdk.keyvalue.key.CameraKey.KeyCameraStorageInfos) { v ->
            if (v == null) return@read DroneManager.log("Kameraspeicher $label: nicht lesbar")
            val parts = try { v.cameraStorageInfoList?.joinToString("; ") { "${it.storageType} ${it.storageState}, frei ${it.storageLeftCapacity} MB, noch ${it.availablePhotoCount} Fotos" } } catch (_: Throwable) { null }
            DroneManager.log("Kameraspeicher $label: aktiv ${v.currentStorageType} · ${parts ?: "?"}")
        }
    }

    /** Freier Platz des aktiven Kameraspeichers in MB, zuletzt gelesen; null = noch nicht gelesen. Für die Startprüfung. */
    @Volatile var activeFreeMb: Int? = null; private set
    @Volatile private var storageReadMs = 0L

    /** Liest den freien Platz höchstens alle 10 s neu (die Startprüfung läuft bei jeder Anzeige). */
    fun refreshStorage() {
        val now = System.currentTimeMillis()
        if (now - storageReadMs < 10_000) return
        storageReadMs = now
        DjiSettings.read(dji.sdk.keyvalue.key.CameraKey.KeyCameraStorageInfos) { v ->
            activeFreeMb = try { v?.cameraStorageInfoList?.firstOrNull { it.storageType == v.currentStorageType }?.storageLeftCapacity?.toInt() } catch (_: Throwable) { null }
        }
    }

    private fun fileTimeMs(mf: MediaFile): Long = try {
        val d = mf.date
        java.util.GregorianCalendar(d.year, d.month - 1, d.day, d.hour, d.minute, d.second).timeInMillis
    } catch (_: Throwable) { 0L }

    private fun downloadOne(mf: MediaFile, out: File): File? {
        if (out.exists() && out.length() == mf.fileSize) return out
        val latch = CountDownLatch(1)
        var err: String? = null
        val fos = FileOutputStream(out)
        mf.pullOriginalMediaFileFromCamera(0L, object : MediaFileDownloadListener {
            override fun onStart() {}
            override fun onProgress(total: Long, current: Long) {}
            override fun onRealtimeDataUpdate(data: ByteArray, position: Long) { fos.write(data) }
            override fun onFinish() { latch.countDown() }
            override fun onFailure(error: IDJIError) { err = error.description(); latch.countDown() }
        })
        latch.await(120, TimeUnit.SECONDS)
        fos.close()
        return if (err == null && out.length() > 0) out.also { DroneManager.log("Foto ${it.name} (${it.length() / 1024} KB)") }
        else { DroneManager.log("Foto ${mf.fileName} fehlgeschlagen: ${err ?: "Zeitüberschreitung"}"); out.delete(); null }
    }

    private fun await(what: String, call: (CommonCallbacks.CompletionCallback) -> Unit) {
        val latch = CountDownLatch(1)
        var err: String? = null
        call(object : CommonCallbacks.CompletionCallback {
            override fun onSuccess() { latch.countDown() }
            override fun onFailure(error: IDJIError) { err = error.description(); latch.countDown() }
        })
        if (!latch.await(60, TimeUnit.SECONDS)) throw IllegalStateException("$what: Zeitüberschreitung")
        err?.let { throw IllegalStateException("$what: $it") }
    }

    /** Zuletzt bekannte Blob-Kennung je Pfad: spart beim wiederholten Hochladen derselben Datei die Abfrage davor. */
    private val shaCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val SHA = Regex("\"sha\"\\s*:\\s*\"([0-9a-f]+)\"")

    /** Eine Datei per GitHub-Contents-API anlegen oder ersetzen. [quiet]: Fehler nicht ins Protokoll (Live-Draht meldet selbst). */
    /** Marke statt eines GitHub-Tokens: hochladen über das Skytac-Konto (3.12.2026, Felix: ohne GitHub-Token). */
    const val KONTO = "skytac-konto"

    /** Womit hochgeladen wird: GitHub-Token, wenn eingetragen, sonst das Skytac-Konto, sonst null. Fragt kein Netz. */
    fun uploadKey(c: Context): String? = token(c) ?: if (Konto.angemeldet) KONTO else null

    /** Über den Skytac-Server in den privaten Speicher des Kontos. Namen ohne Sonderzeichen, höchstens 6 MB je Datei. */
    private fun uploadKonto(path: String, f: File, quiet: Boolean): Boolean {
        val access = Konto.token() ?: run { if (!quiet) DroneManager.log("Upload: Skytac sign-in expired, sign in again (Set → Data → Skytac account)"); return false }
        val sauber = path.split("/").joinToString("/") { it.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.', '_', '-').take(80).ifBlank { "x" } }
        return try {
            val conn = URL("${Konto.SERVER}/v1/files/$sauber").openConnection() as HttpURLConnection
            conn.requestMethod = "PUT"; conn.doOutput = true; conn.connectTimeout = 30_000; conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", "Bearer $access")
            conn.setFixedLengthStreamingMode(f.length())
            conn.outputStream.use { o -> f.inputStream().use { it.copyTo(o) } }
            val code = conn.responseCode
            if (code !in 200..299 && !quiet) DroneManager.log("Upload $sauber fehlgeschlagen: HTTP $code ${try { conn.errorStream?.bufferedReader()?.readText()?.take(160) } catch (_: Throwable) { "" }}")
            conn.disconnect()
            code in 200..299
        } catch (t: Throwable) { if (!quiet) DroneManager.log("Upload $sauber fehlgeschlagen: ${t.javaClass.simpleName}"); false }
    }

    internal fun uploadFile(token: String, path: String, f: File, quiet: Boolean = false): Boolean {
        if (token == KONTO) return uploadKonto(path, f, quiet)
        val url = URL("https://api.github.com/repos/$OWNER/$REPO/contents/${path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }}")
        fun fetchSha(): String? = try {
            (url.openConnection() as HttpURLConnection).run {
                connectTimeout = 15_000; readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
                if (responseCode == 200) SHA.find(inputStream.bufferedReader().readText())?.groupValues?.get(1) else null
            }
        } catch (_: Throwable) { null }
        fun put(sha: String?): Int {
            val body = StringBuilder()
            body.append("{\"message\":\"${if (path.startsWith("fluege/aufzeichnungen/")) "Flugaufzeichnung" else if (path.startsWith("fluege/live/")) "Sitzung" else "Flug ${f.parentFile?.name}"}: ${f.name}\",")
            if (sha != null) body.append("\"sha\":\"$sha\",")
            body.append("\"content\":\"").append(Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)).append("\"}")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = 30_000; conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code in 200..299) {
                // Antwort: {"content":{…"sha":"<Blob>"…},"commit":{"sha":…}} → das erste sha ist das der Datei.
                try { SHA.find(conn.inputStream.bufferedReader().readText())?.groupValues?.get(1)?.let { shaCache[path] = it } } catch (_: Throwable) { shaCache.remove(path) }
            } else if (!quiet) {
                val msg = try { conn.errorStream?.bufferedReader()?.readText()?.take(200) } catch (_: Throwable) { null }
                DroneManager.log("Upload ${f.name}: HTTP $code ${msg ?: ""}")
            }
            return code
        }
        var code = put(shaCache[path] ?: fetchSha())
        // 409/422: die gemerkte Kennung passt nicht mehr (Datei wurde anderswo geändert) → frisch holen, einmal wiederholen.
        if (code == 409 || code == 422) { shaCache.remove(path); code = put(fetchSha()) }
        return code in 200..299
    }
}
