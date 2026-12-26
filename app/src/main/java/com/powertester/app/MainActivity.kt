package com.powertester.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sign

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var bm: BatteryManager

    // Vistas
    private lateinit var statusText: TextView
    private lateinit var voltText: TextView
    private lateinit var ampText: TextView
    private lateinit var wattText: TextView
    private lateinit var infoText: TextView
    private lateinit var chart: PowerChart
    private lateinit var sessionText: TextView
    private lateinit var chargerTitle: TextView
    private lateinit var chargerDetail: TextView
    private lateinit var cableTitle: TextView
    private lateinit var cableDetail: TextView
    private lateinit var notesText: TextView
    private lateinit var historyText: TextView
    private lateinit var alarm: LinearLayout
    private lateinit var alarmTitle: TextView
    private lateinit var alarmCount: TextView

    // Estado
    private var session = TestSession()
    private var prevPlugged = -1
    private var chargeSign = 1          // +1 si el sistema da corriente positiva al cargar
    private var signLearnedFromUnplug = false
    private var unitIsMicro: Boolean? = null
    private var flowingCount = 0
    private var stoppedCount = 0
    private var flowing = false
    private var alarmUntil = 0L
    private var tickCount = 0
    private var tone: ToneGenerator? = null
    private var nowEverWorked = false
    private var startedAt = 0L
    private var chgPos = 0
    private var chgNeg = 0
    private var currentSource = ""
    private val counterHist = ArrayDeque<Pair<Long, Int>>()

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { poll() }
    }

    private val loop = object : Runnable {
        override fun run() { poll(); handler.postDelayed(this, 500) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bm = getSystemService(BATTERY_SERVICE) as BatteryManager
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        if (getSharedPreferences("dev", MODE_PRIVATE).getBoolean("micro", false)) unitIsMicro = true
        startedAt = System.currentTimeMillis()
        renderHistory()
        try { tone = ToneGenerator(AudioManager.STREAM_ALARM, 90) } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(powerReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
        })
        handler.post(loop)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(loop)
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() { tone?.release(); super.onDestroy() }

    // ------------------------------------------------------------------ lectura

    private fun read(): Reading? {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / maxOf(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
        val mv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val volts = if (mv > 1000) mv / 1000.0 else mv.toDouble() // algunos equipos dan V en vez de mV
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        val maxA = i.getIntExtra("max_charging_current", 0) / 1_000_000.0
        val maxV = i.getIntExtra("max_charging_voltage", 0) / 1_000_000.0

        val now = System.currentTimeMillis()
        val rawNow = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val rawAvg = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
        val counter = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        if (tickCount % 20 == 0) android.util.Log.d("PowerTester", "now=$rawNow avg=$rawAvg counter=$counter plugged=$plugged status=$status")
        fun ok(v: Int) = v != Int.MIN_VALUE && v != 0
        if (ok(rawNow)) nowEverWorked = true
        val raw = when {
            ok(rawNow) -> { currentSource = ""; rawNow }
            !nowEverWorked && ok(rawAvg) -> { currentSource = "media del sistema"; rawAvg }
            else -> 0
        }
        var amps = 0.0
        if (raw != 0) {
            if (abs(raw) > 25000 && unitIsMicro != true) {
                unitIsMicro = true
                getSharedPreferences("dev", MODE_PRIVATE).edit().putBoolean("micro", true).apply()
            }
            val micro = unitIsMicro ?: false // < 25000 sin haber visto valores grandes: mA
            val mag = if (micro) raw / 1_000_000.0 else raw / 1000.0
            // Aprende el signo: desenchufado la batería se descarga.
            if (plugged == 0 && abs(mag) > 0.05) {
                chargeSign = -sign(mag).toInt(); signLearnedFromUnplug = true
            } else if (!signLearnedFromUnplug && plugged != 0 &&
                status == BatteryManager.BATTERY_STATUS_CHARGING && abs(mag) > 0.05) {
                // Por defecto Android usa positivo = cargando; solo se invierte si casi siempre sale negativo.
                if (mag > 0) chgPos++ else chgNeg++
                chargeSign = if (chgNeg >= 6 && chgNeg > chgPos * 3) -1 else 1
            }
            amps = mag * chargeSign
        } else if (!nowEverWorked && ok(counter)) {
            // El equipo no da la corriente: se estima con la variación del contador de carga (µAh).
            counterHist.addLast(now to counter)
            while (counterHist.size > 2 && now - counterHist.first().first > 60_000) counterHist.removeFirst()
            val (t0, c0) = counterHist.first()
            if (now - t0 >= 15_000 && counter != c0) {
                amps = (counter - c0) / 1_000_000.0 / ((now - t0) / 3_600_000.0)
            }
            currentSource = "estimada por contador de carga"
        }
        if (prevPlugged >= 0 && (prevPlugged == 0) != (plugged == 0)) counterHist.clear()
        return Reading(now, plugged, status, level, volts, amps, temp, maxA, maxV)
    }

    private fun poll() {
        val r = read() ?: return
        val now = r.t

        // --- Detección de pérdida de carga ---
        if (prevPlugged > 0 && r.plugged == 0) {
            session.onUnplug(now)
            triggerAlarm("CARGADOR DESCONECTADO")
            archiveIfUseful()
            flowing = false; flowingCount = 0; stoppedCount = 0
        }
        if (prevPlugged == 0 && r.plugged > 0) {
            session.onPlug(now)
            startedAt = now
            if (now < alarmUntil) hideAlarm()
        }
        if (r.plugged > 0) {
            if (r.currentA > 0.02) {
                flowingCount++; stoppedCount = 0
                if (flowingCount >= 4 && now - startedAt > 5000) flowing = true
            } else {
                stoppedCount++; flowingCount = 0
                if (flowing && stoppedCount >= 4 && r.level < 98) {
                    flowing = false
                    session.onInterruption()
                    triggerAlarm("LA CARGA SE HA INTERRUMPIDO")
                }
            }
        }
        prevPlugged = r.plugged
        session.add(r)
        render(r)
        if (alarmUntil > 0) updateAlarm(now)
    }

    // ------------------------------------------------------------------ pintado

    private fun render(r: Reading) {
        val charging = r.isPlugged && r.currentA > 0.02
        voltText.text = f2(r.voltageV)
        ampText.text = f2(abs(r.currentA))
        wattText.text = f1(abs(r.powerW))
        val col = if (charging) Color.parseColor("#38D39F") else if (r.isPlugged) Color.parseColor("#FFB020") else Color.parseColor("#FF5A52")
        wattText.setTextColor(col); ampText.setTextColor(col)

        statusText.text = when {
            !r.isPlugged -> "●  Sin cargador · descargando"
            charging -> "●  Cargando · ${plugName(r.plugged)}"
            r.status == BatteryManager.BATTERY_STATUS_FULL || r.level >= 100 -> "●  Conectado · batería llena"
            else -> "●  Conectado pero NO entra corriente"
        }
        statusText.setTextColor(col)

        val nominal = if (r.maxChgCurrentA > 0 && r.maxChgVoltageV > 0)
            "\nCargador anunciado: ${f1(r.maxChgVoltageV)} V / ${f2(r.maxChgCurrentA)} A" else ""
        val est = if (charging) " · Salida cargador ≈ ${f1(r.powerW / EFFICIENCY)} W" else ""
        val src = if (currentSource.isNotEmpty()) "\nCorriente $currentSource (este equipo no da la lectura directa)" else ""
        infoText.text = "Batería ${r.level} % · ${f1(r.tempC)} °C$est$nominal$src"

        chart.push(if (r.isPlugged) r.powerW else -0.1)

        tickCount++
        if (tickCount % 2 == 0) renderAnalysis()
    }

    private fun renderAnalysis() {
        val st = session.stats()
        val secs = session.pluggedSeconds.toInt()
        sessionText.text = if (st == null) "Prueba: esperando cargador…"
        else "Prueba: ${secs / 60} min ${secs % 60} s conectado\n" +
            "Media ${f1(st.avgW)} W · Máx ${f1(st.maxW)} W · Mín ${f1(st.minW)} W\n" +
            "Desconexiones ${session.disconnects} · Microcortes ${session.microCuts} · Interrupciones ${session.interruptions}"
        val a = session.analyze()
        chargerTitle.text = "Cargador: ${a.chargerTitle}"
        chargerTitle.setTextColor(verdictColor(a.chargerVerdict))
        chargerDetail.text = a.chargerDetail
        cableTitle.text = "Cable: ${a.cableTitle}"
        cableTitle.setTextColor(verdictColor(a.cableVerdict))
        cableDetail.text = a.cableDetail
        cableDetail.visibility = if (a.cableDetail.isEmpty()) View.GONE else View.VISIBLE
        notesText.text = a.notes.joinToString("\n\n") { "• $it" }
        notesText.visibility = if (a.notes.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun verdictColor(v: Verdict) = Color.parseColor(
        when (v) { Verdict.GOOD -> "#38D39F"; Verdict.WARN -> "#FFB020"; Verdict.BAD -> "#FF5A52"; Verdict.PENDING -> "#8A94A6" }
    )

    // ------------------------------------------------------------------ alarma roja

    private fun triggerAlarm(msg: String) {
        alarmUntil = System.currentTimeMillis() + 10_000
        alarmTitle.text = msg
        alarm.visibility = View.VISIBLE
        alarm.alpha = 1f
        try {
            val v = getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400, 200, 400), -1))
        } catch (_: Exception) {}
        try { tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200) } catch (_: Exception) {}
        updateAlarm(System.currentTimeMillis())
    }

    private fun updateAlarm(now: Long) {
        val left = alarmUntil - now
        if (left <= 0) { hideAlarm(); return }
        alarmCount.text = "${(left + 999) / 1000}"
        alarm.alpha = if ((left / 500) % 2 == 0L) 1f else 0.82f
    }

    private fun hideAlarm() { alarmUntil = 0; alarm.visibility = View.GONE }

    // ------------------------------------------------------------------ historial

    private fun archiveIfUseful() {
        if (session.pluggedSeconds < 15) return
        val a = session.analyze()
        if (a.summary.isEmpty()) return
        val p = getSharedPreferences("hist", MODE_PRIVATE)
        val list = (p.getString("items", "") ?: "").split("\n").filter { it.isNotBlank() }.toMutableList()
        val ts = SimpleDateFormat("dd/MM HH:mm", Locale("es", "ES")).format(Date(session.startedAt))
        list.add(0, "$ts · ${a.summary}")
        p.edit().putString("items", list.take(10).joinToString("\n")).apply()
        renderHistory()
    }

    private fun renderHistory() {
        val items = getSharedPreferences("hist", MODE_PRIVATE).getString("items", "") ?: ""
        historyText.text = if (items.isBlank()) "Aún no hay pruebas guardadas. Se guardan solas al desconectar el cargador (o al pulsar Nueva prueba) si duraron más de 15 s. Úsalo para comparar cables y cargadores."
        else items.split("\n").joinToString("\n\n")
    }

    private fun newTest() {
        archiveIfUseful()
        session = TestSession()
        startedAt = System.currentTimeMillis()
        chart.clear()
        flowing = false; flowingCount = 0; stoppedCount = 0
        renderAnalysis()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply { setColor(Color.parseColor("#181D25")); cornerRadius = dp(16).toFloat() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
    }

    private fun text(size: Float, color: String = "#E6EAF0", bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(Color.parseColor(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.15f)
    }

    private fun metric(label: String, unit: String): Pair<LinearLayout, TextView> {
        val c = card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(14), dp(6), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }
        }
        val l = text(12f, "#8A94A6").apply { this.text = label }
        val v = text(32f, bold = true).apply { this.text = "—"; typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD) }
        val u = text(13f, "#8A94A6").apply { this.text = unit }
        c.addView(l); c.addView(v); c.addView(u)
        return c to v
    }

    private fun buildUi(): View {
        val root = FrameLayout(this)
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(28))
        }
        scroll.addView(col)
        root.addView(scroll)

        col.addView(text(26f, bold = true).apply { text = "⚡ PowerTester" })
        statusText = text(15f, bold = true).apply { setPadding(0, dp(6), 0, 0) }
        col.addView(statusText)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
            setPadding(0, 0, 0, 0)
        }
        val (vc, vt) = metric("VOLTIOS", "V batería"); voltText = vt
        val (ac, at) = metric("AMPERIOS", "A"); ampText = at
        val (wc, wt) = metric("VATIOS", "W"); wattText = wt
        row.addView(vc); row.addView(ac); row.addView(wc)
        col.addView(row)

        infoText = text(13f, "#AAB3C2").apply { setPadding(dp(4), dp(10), dp(4), 0) }
        col.addView(infoText)

        val chartCard = card()
        chartCard.addView(text(13f, "#8A94A6").apply { text = "Potencia (últimos 2 min) — en rojo: sin carga" })
        chart = PowerChart(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(140)).apply { topMargin = dp(8) } }
        chartCard.addView(chart)
        col.addView(chartCard)

        val sCard = card()
        sCard.addView(text(17f, bold = true).apply { text = "Análisis" })
        sessionText = text(13f, "#AAB3C2").apply { setPadding(0, dp(6), 0, dp(8)) }
        sCard.addView(sessionText)
        chargerTitle = text(16f, bold = true).apply { setPadding(0, dp(6), 0, 0) }
        chargerDetail = text(13.5f, "#C9D1DC")
        cableTitle = text(16f, bold = true).apply { setPadding(0, dp(14), 0, 0) }
        cableDetail = text(13.5f, "#C9D1DC")
        notesText = text(12.5f, "#8A94A6").apply { setPadding(0, dp(14), 0, 0) }
        sCard.addView(chargerTitle); sCard.addView(chargerDetail)
        sCard.addView(cableTitle); sCard.addView(cableDetail); sCard.addView(notesText)
        val btn = Button(this).apply {
            text = "Nueva prueba"
            setTextColor(Color.parseColor("#0E1116"))
            background = GradientDrawable().apply { setColor(Color.parseColor("#38D39F")); cornerRadius = dp(12).toFloat() }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { topMargin = dp(16) }
            setOnClickListener { newTest() }
        }
        sCard.addView(btn)
        col.addView(sCard)

        val hCard = card()
        hCard.addView(text(17f, bold = true).apply { text = "Historial de pruebas" })
        historyText = text(12.5f, "#AAB3C2").apply { setPadding(0, dp(8), 0, 0) }
        hCard.addView(historyText)
        hCard.addView(Button(this).apply {
            text = "Borrar historial"; setTextColor(Color.parseColor("#8A94A6")); setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                getSharedPreferences("hist", MODE_PRIVATE).edit().clear().apply(); renderHistory()
            }
        })
        col.addView(hCard)

        col.addView(text(11.5f, "#6B7484").apply {
            setPadding(dp(4), dp(14), dp(4), 0)
            text = "Cómo usarlo: conecta el cargador y el cable a probar, deja el teléfono quieto 30–60 s con la pantalla en esta app y lee el análisis. " +
                "Para comparar cables, prueba cada uno con el mismo cargador y mira el historial. " +
                "Si la carga se corta, aparece una alerta roja durante 10 s."
        })

        // Alarma roja a pantalla completa
        alarm = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#E0161E"))
            visibility = View.GONE
            isClickable = true
            setOnClickListener { hideAlarm() }
        }
        alarm.addView(text(90f, "#FFFFFF", true).apply { text = "⚠"; gravity = Gravity.CENTER })
        alarmTitle = text(30f, "#FFFFFF", true).apply { gravity = Gravity.CENTER; setPadding(dp(24), dp(8), dp(24), dp(8)) }
        alarm.addView(alarmTitle)
        alarm.addView(text(16f, "#FFDADA").apply { text = "Se ha perdido la carga"; gravity = Gravity.CENTER })
        alarmCount = text(64f, "#FFFFFF", true).apply { gravity = Gravity.CENTER; setPadding(0, dp(24), 0, 0) }
        alarm.addView(alarmCount)
        alarm.addView(text(13f, "#FFDADA").apply { text = "Toca para cerrar"; gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0) })
        root.addView(alarm, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return root
    }
}
