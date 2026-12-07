package app.drivepal

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * DRIVE PAL — come funziona, in breve
 * 1. Il GPS del telefono ci dà posizione e velocità circa una volta al secondo.
 * 2. Scarichiamo da OpenStreetMap le strade nei dintorni (con nome e limite)
 *    e scegliamo quella su cui ti trovi.
 * 3. Un altro servizio ci dice la città, un altro la temperatura.
 * 4. Lo schermo resta acceso finché l'app è in primo piano.
 * Ora e data si aggiornano da sole: sono due "TextClock" nel file di layout.
 */

/** Una strada scaricata dalla mappa: nome, tipo, limite e i punti che ne disegnano il percorso. */
class Strada(
    val id: Long,
    val nome: String?,
    val sigla: String?,        // es. "SS9" o "A14"
    val tipo: String,          // es. "motorway" (autostrada), "residential" (residenziale)
    val limiteScritto: String?,
    val tipoLimite: String,
    val lat: DoubleArray,
    val lon: DoubleArray
)

class MainActivity : Activity(), LocationListener {

    // ---------- Elementi della schermata ----------
    private lateinit var txtVelocita: TextView
    private lateinit var txtLimite: TextView
    private lateinit var txtLimiteNota: TextView
    private lateinit var txtStrada: TextView
    private lateinit var txtCitta: TextView
    private lateinit var txtTemp: TextView
    private lateinit var txtStato: TextView

    // ---------- Strumenti ----------
    private lateinit var gps: LocationManager
    private val rete = Executors.newFixedThreadPool(3)        // per parlare con internet senza bloccare lo schermo
    private val schermo = Handler(Looper.getMainLooper())     // per riportare i risultati sullo schermo
    private var gpsAttivo = false

    // ---------- Memoria dell'app ----------
    private var ultima: Location? = null
    private var direzione: Double? = null       // direzione di marcia in gradi (0 = nord)
    private var kmh = 0
    private var limite: Int? = null             // limite in km/h, oppure null se non si conosce
    private var limiteStimato = false

    private var strade: List<Strada> = emptyList()
    private var stradaAttuale: Strada? = null
    private var centroLat = 0.0
    private var centroLon = 0.0
    private var raggioStrade = 0
    private var scaricando = false
    private var ultimoScarico = 0L

    private var geoLat = 0.0
    private var geoLon = 0.0
    private var geoQuando = 0L
    private var geoFatto = false
    private var stradaDaGeo = ""

    private var meteoLat = 0.0
    private var meteoLon = 0.0
    private var meteoQuando = 0L
    private var meteoFatto = false

    // Testi mostrati (li teniamo da parte per ridisegnarli quando ruoti il telefono)
    private var testoStrada = "In attesa del GPS…"
    private var testoCitta = ""
    private var testoTemp = "--°"
    private var testoStato = ""

    // =====================================================================
    //  Avvio, pausa, rotazione
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Lo schermo non si spegne mai finché l'app è visibile
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gps = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        preparaSchermata()

        if (haPermesso()) {
            avviaGps()
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1
            )
        }
    }

    private fun haPermesso(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(codice: Int, permessi: Array<out String>, risposte: IntArray) {
        super.onRequestPermissionsResult(codice, permessi, risposte)
        if (haPermesso()) {
            avviaGps()
        } else {
            testoStrada = "Serve il permesso di posizione"
            testoStato = "Impostazioni › App › Drive Pal › Autorizzazioni › Posizione › Precisa"
            mostraTutto()
        }
    }

    override fun onResume() {
        super.onResume()
        if (haPermesso()) avviaGps()
    }

    override fun onPause() {
        super.onPause()
        // App non visibile: spegniamo il GPS per non consumare batteria
        if (gpsAttivo) {
            gps.removeUpdates(this)
            gpsAttivo = false
        }
    }

    // Telefono ruotato: ricarichiamo la schermata (verticale od orizzontale) e ridisegniamo i dati
    override fun onConfigurationChanged(nuova: Configuration) {
        super.onConfigurationChanged(nuova)
        preparaSchermata()
    }

    private fun preparaSchermata() {
        setContentView(R.layout.main)
        txtVelocita = findViewById(R.id.velocita)
        txtLimite = findViewById(R.id.limite)
        txtLimiteNota = findViewById(R.id.limiteNota)
        txtStrada = findViewById(R.id.strada)
        txtCitta = findViewById(R.id.citta)
        txtTemp = findViewById(R.id.temp)
        txtStato = findViewById(R.id.stato)
        mostraTutto()
    }

    @SuppressLint("MissingPermission")
    private fun avviaGps() {
        if (gpsAttivo) return
        if (!gps.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            testoStato = "Il GPS è spento: accendi la posizione del telefono"
            mostraTutto()
        }
        try {
            // Una posizione al secondo, anche se non ti sei mosso
            gps.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this)
            gpsAttivo = true
        } catch (e: Exception) {
            testoStato = "GPS non disponibile su questo telefono"
            mostraTutto()
        }
    }

    // =====================================================================
    //  Arriva una nuova posizione dal GPS
    // =====================================================================

    override fun onLocationChanged(loc: Location) {
        val lat = loc.latitude
        val lon = loc.longitude
        val prima = ultima

        // Velocità: il GPS la dà in metri al secondo; ×3,6 = km/h
        var ms = if (loc.hasSpeed()) loc.speed.toDouble() else -1.0
        if (ms < 0 && prima != null) {
            // Se manca, la calcoliamo noi: spazio diviso tempo
            val secondi = (loc.time - prima.time) / 1000.0
            if (secondi > 0.5) ms = distanza(prima.latitude, prima.longitude, lat, lon) / secondi
        }
        var v = (max(ms, 0.0) * 3.6).roundToInt()
        if (v < 3) v = 0          // da fermi il GPS "balla": mostriamo 0
        kmh = v

        // Direzione di marcia
        if (loc.hasBearing() && v > 5) {
            direzione = loc.bearing.toDouble()
        } else if (prima != null && distanza(prima.latitude, prima.longitude, lat, lon) > 8) {
            direzione = rotta(prima.latitude, prima.longitude, lat, lon)
        }

        ultima = loc
        val precisione = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 20.0
        testoStato = "GPS ±" + precisione.roundToInt() + " m"

        trovaStrada(lat, lon, precisione)
        mostraTutto()

        scaricaStradeSeServe(lat, lon)
        cercaCittaSeServe(lat, lon)
        cercaMeteoSeServe(lat, lon)
    }

    // Avvisi del sistema che non ci servono, ma che i telefoni meno recenti pretendono
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {
        testoStato = "Il GPS è spento: accendi la posizione del telefono"
        mostraTutto()
    }
    @Deprecated("Richiesto solo dalle vecchie versioni di Android")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    // =====================================================================
    //  Disegno della schermata
    // =====================================================================

    private fun mostraTutto() {
        // Velocità: bianca entro il limite, rossa oltre
        txtVelocita.text = kmh.toString()
        val l = limite
        val oltre = l != null && kmh > l
        txtVelocita.setTextColor(getColor(if (oltre) R.color.rosso else R.color.testo))

        // Cartello del limite
        if (l == null) {
            txtLimite.text = "–"
            txtLimite.setBackgroundResource(R.drawable.cartello_ignoto)
            txtLimite.setTextColor(getColor(R.color.debole))
            txtLimiteNota.text = "limite non noto"
        } else {
            txtLimite.text = l.toString()
            txtLimite.setBackgroundResource(R.drawable.cartello)
            txtLimite.setTextColor(getColor(R.color.scuro))
            txtLimiteNota.text = if (limiteStimato) "stimato" else ""
        }

        txtStrada.text = testoStrada
        txtCitta.text = testoCitta
        txtTemp.text = testoTemp
        txtStato.text = testoStato
    }

    // =====================================================================
    //  Geometria: distanze e direzioni
    // =====================================================================

    private val rad = Math.PI / 180.0

    /** Distanza in metri fra due punti (precisa a sufficienza su brevi distanze). */
    private fun distanza(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val x = (lon2 - lon1) * rad * cos((lat1 + lat2) / 2 * rad)
        val y = (lat2 - lat1) * rad
        return sqrt(x * x + y * y) * 6371000.0
    }

    /** Direzione in gradi andando dal primo punto verso il secondo. */
    private fun rotta(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val x = (lon2 - lon1) * cos((lat1 + lat2) / 2 * rad)
        val y = lat2 - lat1
        return (atan2(x, y) / rad + 360.0) % 360.0
    }

    // =====================================================================
    //  Scelta della strada su cui ti trovi
    // =====================================================================

    private fun trovaStrada(lat: Double, lon: Double, precisione: Double) {
        if (strade.isEmpty()) return
        val mPerLon = cos(lat * rad) * 111320.0     // metri per ogni grado di longitudine
        val mPerLat = 110540.0                      // metri per ogni grado di latitudine
        val dir = direzione
        val attuale = stradaAttuale

        var migliore: Strada? = null
        var punteggioMigliore = Double.MAX_VALUE

        for (s in strade) {
            for (i in 0 until s.lat.size - 1) {
                // Estremi del tratto, in metri rispetto a dove sei tu
                val ax = (s.lon[i] - lon) * mPerLon
                val ay = (s.lat[i] - lat) * mPerLat
                val bx = (s.lon[i + 1] - lon) * mPerLon
                val by = (s.lat[i + 1] - lat) * mPerLat
                val dx = bx - ax
                val dy = by - ay
                val lung2 = dx * dx + dy * dy
                var t = if (lung2 > 0) -(ax * dx + ay * dy) / lung2 else 0.0
                t = max(0.0, min(1.0, t))
                val cx = ax + t * dx
                val cy = ay + t * dy
                var punteggio = sqrt(cx * cx + cy * cy)      // distanza dal tratto

                // Se sappiamo dove stai andando, penalizziamo le strade che vanno in un'altra
                // direzione (utile agli incroci e con le strade parallele)
                if (dir != null && kmh > 10) {
                    val rottaTratto = (atan2(dx, dy) / rad + 360.0) % 360.0
                    var diff = abs(rottaTratto - dir) % 180.0
                    if (diff > 90) diff = 180 - diff
                    punteggio += diff / 90.0 * 20.0
                }
                // Piccolo vantaggio alla strada attuale: evita che il nome "saltelli"
                if (attuale != null && s.id == attuale.id) punteggio -= 8.0

                if (punteggio < punteggioMigliore) {
                    punteggioMigliore = punteggio
                    migliore = s
                }
            }
        }

        val tolleranza = max(35.0, min(precisione, 60.0) + 20.0)
        if (migliore != null && punteggioMigliore <= tolleranza) {
            stradaAttuale = migliore
            testoStrada = migliore.nome ?: migliore.sigla ?: stradaDaGeo.ifEmpty { "Strada senza nome" }
            calcolaLimite(migliore)
        }
    }

    /** Ricava il limite dalle informazioni della strada. */
    private fun calcolaLimite(s: Strada) {
        var l: Int? = null
        var stimato = false
        val scritto = s.limiteScritto

        val numero = scritto?.takeWhile { it.isDigit() }?.toIntOrNull()
        if (numero != null) {
            l = if (scritto?.contains("mph") == true) (numero * 1.609).roundToInt() else numero
        } else {
            // Limite non scritto sulla mappa: proviamo con le regole generali italiane
            val tipo = (scritto ?: s.tipoLimite).lowercase()
            when {
                tipo.contains("urban") -> l = 50
                tipo.contains("rural") -> l = 90
                tipo.contains("motorway") -> l = 130
                tipo.contains("trunk") -> l = 110
                s.tipo == "motorway" -> { l = 130; stimato = true }
                s.tipo == "residential" || s.tipo == "living_street" -> { l = 50; stimato = true }
            }
        }
        limite = l
        limiteStimato = stimato
    }

    // =====================================================================
    //  Internet
    // =====================================================================

    /** Scarica un indirizzo e restituisce il testo della risposta, oppure null se qualcosa va storto. */
    private fun scarica(indirizzo: String, corpo: String? = null): String? {
        return try {
            val c = URL(indirizzo).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", "DrivePal/1.0 (app Android personale)")
            if (corpo != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use { it.write(corpo.toByteArray()) }
            }
            if (c.responseCode == 200) {
                c.inputStream.bufferedReader().use { it.readText() }
            } else {
                c.disconnect()
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun testoOppureNull(o: JSONObject, chiave: String): String? =
        if (o.has(chiave)) o.optString(chiave) else null

    // ---------- Strade e limiti da OpenStreetMap (servizio "Overpass") ----------

    private val serverStrade = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter"
    )
    private val tipiStrada = "motorway|trunk|primary|secondary|tertiary|unclassified|residential|" +
        "living_street|service|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link"

    private fun scaricaStradeSeServe(lat: Double, lon: Double) {
        if (scaricando) return
        val adesso = System.currentTimeMillis()
        if (adesso - ultimoScarico < 5000) return        // mai più di una richiesta ogni 5 secondi
        // Riscarichiamo solo quando ci avviciniamo al bordo della zona già scaricata
        if (raggioStrade > 0 && distanza(centroLat, centroLon, lat, lon) < raggioStrade * 0.6) return

        // Più vai veloce, più grande è la zona che scarichiamo
        val raggio = if (kmh > 80) 1500 else 500
        val domanda = "[out:json][timeout:10];way(around:$raggio,$lat,$lon)" +
            "[highway~\"^($tipiStrada)$\"];out tags geom;"
        val corpo = "data=" + URLEncoder.encode(domanda, "UTF-8")

        scaricando = true
        ultimoScarico = adesso
        rete.execute {
            var nuove: List<Strada>? = null
            for (server in serverStrade) {
                val risposta = scarica(server, corpo) ?: continue
                nuove = try { leggiStrade(risposta) } catch (e: Exception) { null }
                if (nuove != null) break
            }
            val risultato = nuove
            schermo.post {
                scaricando = false
                if (risultato != null) {
                    strade = risultato
                    centroLat = lat
                    centroLon = lon
                    raggioStrade = raggio
                    val u = ultima
                    if (u != null) {
                        trovaStrada(u.latitude, u.longitude, 20.0)
                        mostraTutto()
                    }
                }
            }
        }
    }

    /** Trasforma la risposta del server in un elenco di strade. */
    private fun leggiStrade(testo: String): List<Strada> {
        val elenco = ArrayList<Strada>()
        val elementi = JSONObject(testo).getJSONArray("elements")
        for (i in 0 until elementi.length()) {
            val e = elementi.getJSONObject(i)
            val tag = e.optJSONObject("tags") ?: continue
            val geo = e.optJSONArray("geometry") ?: continue
            val n = geo.length()
            if (n < 2) continue
            val lat = DoubleArray(n)
            val lon = DoubleArray(n)
            for (j in 0 until n) {
                val p = geo.getJSONObject(j)
                lat[j] = p.getDouble("lat")
                lon[j] = p.getDouble("lon")
            }
            elenco.add(
                Strada(
                    id = e.getLong("id"),
                    nome = testoOppureNull(tag, "name"),
                    sigla = testoOppureNull(tag, "ref"),
                    tipo = tag.optString("highway"),
                    limiteScritto = testoOppureNull(tag, "maxspeed"),
                    tipoLimite = tag.optString("maxspeed:type") + " " + tag.optString("source:maxspeed"),
                    lat = lat,
                    lon = lon
                )
            )
        }
        return elenco
    }

    // ---------- Città (servizio "Nominatim" di OpenStreetMap) ----------

    private fun cercaCittaSeServe(lat: Double, lon: Double) {
        val adesso = System.currentTimeMillis()
        if (adesso - geoQuando < 15000) return                                   // al massimo ogni 15 secondi
        if (geoFatto && distanza(geoLat, geoLon, lat, lon) < 300) return         // e solo dopo 300 metri
        geoQuando = adesso
        rete.execute {
            val risposta = scarica(
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=17&addressdetails=1" +
                    "&accept-language=it&lat=$lat&lon=$lon"
            ) ?: return@execute
            try {
                val a = JSONObject(risposta).optJSONObject("address") ?: return@execute
                var citta = ""
                for (chiave in listOf("city", "town", "village", "hamlet", "municipality", "county")) {
                    citta = a.optString(chiave)
                    if (citta.isNotEmpty()) break
                }
                val via = a.optString("road")
                schermo.post {
                    geoFatto = true
                    geoLat = lat
                    geoLon = lon
                    testoCitta = citta
                    stradaDaGeo = via
                    if (stradaAttuale == null && via.isNotEmpty()) testoStrada = via
                    mostraTutto()
                }
            } catch (e: Exception) {
                // risposta illeggibile: riproveremo
            }
        }
    }

    // ---------- Temperatura esterna (servizio "Open-Meteo") ----------

    private fun cercaMeteoSeServe(lat: Double, lon: Double) {
        val adesso = System.currentTimeMillis()
        val vecchio = adesso - meteoQuando > 10 * 60 * 1000                            // ogni 10 minuti
        val lontano = meteoFatto && distanza(meteoLat, meteoLon, lat, lon) > 5000      // o ogni 5 km
        if (meteoFatto && !vecchio && !lontano) return
        if (adesso - meteoQuando < 30000) return
        meteoQuando = adesso
        rete.execute {
            val risposta = scarica(
                "https://api.open-meteo.com/v1/forecast?current=temperature_2m&latitude=$lat&longitude=$lon"
            ) ?: return@execute
            try {
                val gradi = JSONObject(risposta).getJSONObject("current").getDouble("temperature_2m")
                schermo.post {
                    meteoFatto = true
                    meteoLat = lat
                    meteoLon = lon
                    testoTemp = gradi.roundToInt().toString() + "°"
                    mostraTutto()
                }
            } catch (e: Exception) {
                // risposta illeggibile: riproveremo
            }
        }
    }
}
