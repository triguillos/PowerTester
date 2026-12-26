package com.powertester.app

import android.os.BatteryManager
import kotlin.math.max
import kotlin.math.sqrt

/** Una lectura instantánea. currentA > 0 significa corriente entrando en la batería. */
data class Reading(
    val t: Long,
    val plugged: Int,
    val status: Int,
    val level: Int,
    val voltageV: Double,
    val currentA: Double,
    val tempC: Double,
    val maxChgCurrentA: Double,
    val maxChgVoltageV: Double,
) {
    val powerW: Double get() = voltageV * currentA
    val isPlugged: Boolean get() = plugged != 0
}

enum class Verdict { GOOD, WARN, BAD, PENDING }

data class Analysis(
    val chargerVerdict: Verdict,
    val chargerTitle: String,
    val chargerDetail: String,
    val cableVerdict: Verdict,
    val cableTitle: String,
    val cableDetail: String,
    val notes: List<String>,
    val summary: String,
)

/** Rendimiento típico cargador → batería (pérdidas en conversión, cable y consumo del teléfono). */
const val EFFICIENCY = 0.85

fun plugName(p: Int): String = when (p) {
    BatteryManager.BATTERY_PLUGGED_AC -> "Cargador de pared (AC)"
    BatteryManager.BATTERY_PLUGGED_USB -> "Puerto USB (ordenador)"
    BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Inalámbrico"
    8 /* BATTERY_PLUGGED_DOCK */ -> "Base / dock"
    0 -> "Sin cargador"
    else -> "Fuente desconocida"
}

/**
 * Acumula las lecturas de una prueba (desde que se pulsa "Nueva prueba" o se conecta el cargador)
 * y genera el diagnóstico de cargador y cable.
 */
class TestSession {
    val startedAt = System.currentTimeMillis()
    private val samples = ArrayList<Reading>()
    var microCuts = 0          // desconexión + reconexión en menos de 5 s
    var disconnects = 0        // desconexiones en total
    var interruptions = 0      // la corriente se paró sin desconectar
    private var lastUnplugAt = 0L

    fun add(r: Reading) {
        if (r.isPlugged) {
            samples.add(r)
            if (samples.size > 30000) samples.removeAt(0)
        }
    }

    fun onUnplug(now: Long) { disconnects++; lastUnplugAt = now }
    fun onPlug(now: Long) { if (lastUnplugAt > 0 && now - lastUnplugAt < 5000) microCuts++ }
    fun onInterruption() { interruptions++ }

    val pluggedSeconds: Double
        get() = if (samples.size < 2) 0.0 else samples.size * 0.5

    data class Stats(
        val n: Int, val avgW: Double, val maxW: Double, val minW: Double,
        val avgA: Double, val maxA: Double, val avgV: Double, val cv: Double,
        val plug: Int, val levelStart: Int, val levelEnd: Int, val maxTemp: Double,
        val nominalW: Double, val nominalV: Double, val nominalA: Double,
    )

    fun stats(): Stats? {
        if (samples.size < 4) return null
        // Ignora los primeros ~4 s (negociación / rampa de subida del cargador).
        val s = if (samples.size > 20) samples.subList(8, samples.size) else samples
        val w = s.map { it.powerW }
        val a = s.map { it.currentA }
        // Máximo con media móvil de 3 muestras para evitar picos falsos.
        var maxW = 0.0
        for (i in 2 until w.size) maxW = max(maxW, (w[i] + w[i - 1] + w[i - 2]) / 3)
        if (w.size < 3) maxW = w.max()
        var maxA = 0.0
        for (i in 2 until a.size) maxA = max(maxA, (a[i] + a[i - 1] + a[i - 2]) / 3)
        if (a.size < 3) maxA = a.max()
        val avgA = a.average()
        val sd = sqrt(a.map { (it - avgA) * (it - avgA) }.average())
        val cv = if (avgA > 0.05) sd / avgA else 0.0
        val plug = s.groupingBy { it.plugged }.eachCount().maxByOrNull { it.value }!!.key
        val nomA = s.maxOf { it.maxChgCurrentA }
        val nomV = s.maxOf { it.maxChgVoltageV }
        return Stats(
            n = s.size, avgW = w.average(), maxW = maxW, minW = w.min(),
            avgA = avgA, maxA = maxA, avgV = s.map { it.voltageV }.average(), cv = cv,
            plug = plug, levelStart = samples.first().level, levelEnd = samples.last().level,
            maxTemp = s.maxOf { it.tempC },
            nominalW = if (nomA > 0 && nomV > 0) nomA * nomV else 0.0, nominalV = nomV, nominalA = nomA,
        )
    }

    fun analyze(): Analysis {
        val st = stats()
        if (st == null || pluggedSeconds < 10) {
            return Analysis(
                Verdict.PENDING, "Esperando datos…",
                "Conecta el cargador y deja el teléfono quieto. El diagnóstico aparece a los 10 s y es fiable a partir de 30 s.",
                Verdict.PENDING, "Esperando datos…", "",
                listOf(), "",
            )
        }
        val notes = ArrayList<String>()
        val estOut = st.maxW / EFFICIENCY

        // ---------- Cargador ----------
        val (cv, ct) = when {
            st.plug == BatteryManager.BATTERY_PLUGGED_USB -> Verdict.WARN to "Puerto USB de ordenador"
            estOut < 3 -> Verdict.BAD to "Muy débil (< 3 W)"
            estOut < 6.5 -> Verdict.WARN to "Lento (≈ 5 W)"
            estOut < 13 -> Verdict.GOOD to "Normal (≈ 10 W)"
            estOut < 22 -> Verdict.GOOD to "Carga rápida (≈ 18 W)"
            estOut < 40 -> Verdict.GOOD to "Carga rápida alta (≈ 30 W)"
            else -> Verdict.GOOD to "Carga ultrarrápida (> 40 W)"
        }
        val cd = buildString {
            append("Potencia máxima medida en batería: ${f1(st.maxW)} W (media ${f1(st.avgW)} W). ")
            append("Salida estimada del cargador ≈ ${f1(estOut)} W. ")
            append("Corriente máx. ${f2(st.maxA)} A. Fuente: ${plugName(st.plug)}.")
            if (st.nominalW > 0.5) append(" El sistema indica que el cargador ofrece hasta ${f1(st.nominalV)} V / ${f2(st.nominalA)} A (≈ ${f1(st.nominalW)} W).")
        }

        // ---------- Cable ----------
        val enough = pluggedSeconds >= 30
        var cableV: Verdict
        var cableT: String
        var cableD: String
        when {
            st.plug == BatteryManager.BATTERY_PLUGGED_WIRELESS -> {
                cableV = Verdict.PENDING; cableT = "No aplica (carga inalámbrica)"; cableD = ""
            }
            microCuts > 0 || interruptions > 0 -> {
                cableV = Verdict.BAD; cableT = "Conexión intermitente"
                cableD = "Se han detectado ${microCuts} microcortes y ${interruptions} interrupciones de corriente sin desconectar. " +
                    "Si no has movido tú el cable, apunta a un cable dañado o a un conector (del cable o del teléfono) flojo o sucio. " +
                    "Prueba otro cable con el mismo cargador: si los cortes desaparecen, el culpable es el cable."
            }
            st.nominalW >= 15 && estOut < st.nominalW * 0.5 && st.levelStart < 80 -> {
                cableV = Verdict.WARN; cableT = "El cable limita la potencia"
                cableD = "El cargador ofrece ≈ ${f1(st.nominalW)} W pero solo llegan ≈ ${f1(estOut)} W. " +
                    "Suele ser un cable fino, largo o sin soporte de carga rápida."
            }
            enough && st.cv > 0.30 -> {
                cableV = Verdict.WARN; cableT = "Corriente inestable"
                cableD = "La corriente varía un ${(st.cv * 100).toInt()} %. Puede indicar mal contacto en el cable o el conector. " +
                    "Repite la prueba sin usar el teléfono (el uso de la pantalla o apps también hace variar la corriente)."
            }
            st.plug == BatteryManager.BATTERY_PLUGGED_AC && st.maxA < 0.5 && st.levelStart < 80 -> {
                cableV = Verdict.WARN; cableT = "Corriente muy baja"
                cableD = "Con un cargador de pared solo llegan ${f2(st.maxA)} A. Puede ser un cable de baja calidad (o de solo carga lenta) o un cargador muy débil. " +
                    "Cambia solo el cable para saber cuál de los dos es."
            }
            estOut >= 15 -> {
                cableV = Verdict.GOOD; cableT = "Apto para carga rápida"
                cableD = "Corriente estable (variación ${(st.cv * 100).toInt()} %) y sin cortes a ${f1(estOut)} W."
            }
            else -> {
                cableV = Verdict.GOOD; cableT = "Sin problemas detectados"
                cableD = "Corriente estable (variación ${(st.cv * 100).toInt()} %) y sin cortes. " +
                    "Para saber si el cable limita la velocidad, compáralo con otro cable en el mismo cargador (mira el historial)."
            }
        }
        if (!enough && cableV != Verdict.BAD) {
            cableV = Verdict.PENDING
            cableT = "Analizando… (${pluggedSeconds.toInt()} / 30 s)"
        }

        // ---------- Avisos ----------
        if (st.levelStart >= 80) notes += "La batería está al ${st.levelStart} %: por encima del 80 % el teléfono reduce la corriente a propósito. Para medir el máximo del cargador, prueba con menos batería."
        if (st.maxTemp >= 40) notes += "Batería a ${f1(st.maxTemp)} °C: con calor el teléfono limita la carga."
        if (st.plug == BatteryManager.BATTERY_PLUGGED_USB) notes += "Un puerto USB de ordenador suele dar 0,5 A–0,9 A (2,5–4,5 W). Para evaluar un cargador, conéctalo a un enchufe."
        if (disconnects > microCuts) notes += "Desconexiones totales en esta prueba: $disconnects."
        notes += "Los vatios son los que entran en la batería (V batería × A). Android no permite leer la tensión del USB sin root, así que la salida del cargador se estima con un rendimiento del ${(EFFICIENCY * 100).toInt()} %."

        val summary = "${plugName(st.plug)} · máx ${f1(st.maxW)} W · media ${f1(st.avgW)} W · ${f2(st.maxA)} A · cable: $cableT"
        return Analysis(cv, ct, cd, cableV, cableT, cableD, notes, summary)
    }
}

fun f1(d: Double) = String.format(java.util.Locale("es", "ES"), "%.1f", d)
fun f2(d: Double) = String.format(java.util.Locale("es", "ES"), "%.2f", d)
