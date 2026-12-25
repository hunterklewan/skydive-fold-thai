package com.skydive.fold.core.device

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Pure-Kotlin Rp 0 (<5ms) instant calculator & unit converter for Thai and English voice commands.
 * Supports:
 * - Arithmetic: "คำนวณ 150000 คูณ 15", "250 พัน หาร 4", "20 เปอร์เซ็นต์ของ 450000", "(120 + 80) * 3"
 * - Length, Mass, Temperature, Data Size, and Time unit conversions.
 */
object QuickUtilityEngine {

    private val thSymbols = DecimalFormatSymbols(Locale.forLanguageTag("th-TH")).apply {
        groupingSeparator = ','
        decimalSeparator = '.'
    }
    // DecimalFormat is NOT thread-safe -> use ThreadLocal instances
    private val intFormat = ThreadLocal.withInitial { DecimalFormat("#,##0", thSymbols) }
    private val decFormat = ThreadLocal.withInitial { DecimalFormat("#,##0.##", thSymbols) }

    private const val UNIT_PATTERN =
        "km|กิโลเมตร|kilometer|m|เมตร|meter|cm|เซนติเมตร|centimeter|sentimeter|mm|มิลลิเมตร|milimeter|" +
            "mil|ไมล์|mile|miles|inci|นิ้ว|inch|kaki|ฟุต|ft|feet|kg|กิโลกรัม|kilogram|kilo|g|กรัม|gr|gram|mg|มิลลิกรัม|" +
            "ons|oz|ออนซ์|ounce|ounces|lb|lbs|pon|ปอนด์|c|celcius|celsius|องศาเซลเซียส|เซลเซียส|derajat\\s+celcius|derajat\\s+celsius|" +
            "f|fahrenheit|ฟาเรนไฮต์|องศาฟาเรนไฮต์|derajat\\s+fahrenheit|k|kelvin|เคลวิน|" +
            "tb|terabyte|เทระไบต์|gb|gigabyte|กิกะไบต์|mb|megabyte|เมกะไบต์|kb|kilobyte|กิโลไบต์|" +
            "jam|hour|hours|ชั่วโมง|ชม\\.?|menit|minute|minutes|นาที|detik|second|seconds|วินาที|วิ"

    private val convRegex = Regex(
        "^(?:(?:konversi|ubah|berapa|convert|แปลง(?:หน่วย)?|เปลี่ยน(?:หน่วย)?)\\s*)?" +
            "(-?(?:\\d{1,3}(?:\\.\\d{3})+(?:,\\d+)?|\\d+(?:[.,]\\d+)?))\\s*($UNIT_PATTERN)" +
            "\\s*(?:ke|jadi|to|in|=|sama\\s+dengan\\s+berapa|เป็น|เท่ากับ)\\s*($UNIT_PATTERN)$"
    )

    fun tryEvaluate(rawLower: String): String? {
        val s = rawLower.trim()
        if (s.isEmpty() || s.length > 90) return null
        // Never intercept explicit "buka kalkulator ..." requests
        if (s.contains("kalkulator") || s.contains("calculator") || s.contains("เครื่องคิดเลข")) return null

        tryUnitConversion(s)?.let { return it }
        tryPercentageOf(s)?.let { return it }
        tryArithmetic(s)?.let { return it }
        return null
    }

    private fun tryPercentageOf(s: String): String? {
        val pctRegex = Regex(
            "^(?:(?:berapa|hitung|hasil|คำนวณ|คิด|หา)\\s*)?" +
                "(\\d+(?:[.,]\\d+)?)\\s*(?:%|persen|percent|เปอร์เซ็นต์|เปอร์เซ็น|เปอร์เซนต์|เปอร์เซน|ร้อยละ)\\s*" +
                "(?:dari|of|ของ)\\s*(\\d+(?:[.,]\\d+)?)(?:\\s*(ribu|rb|juta|jt|miliar|milyar|พัน|หมื่น|แสน|ล้าน))?$"
        )
        val m = pctRegex.find(s) ?: return null
        val pct = parseNumber(m.groupValues[1], "") ?: return null
        val base = parseNumber(m.groupValues[2], m.groupValues[3]) ?: return null
        val result = (pct / 100.0) * base
        return "${formatNumber(pct)}% ของ ${formatNumber(base)} = ${formatNumber(result)}"
    }

    private fun tryUnitConversion(s: String): String? {
        val m = convRegex.find(s) ?: return null
        val value = parseNumber(m.groupValues[1], "") ?: return null
        val from = canonicalUnit(m.groupValues[2])
        val to = canonicalUnit(m.groupValues[3])
        if (from == to) return "${formatNumber(value)} $from = ${formatNumber(value)} $to"

        // Temperature
        if (from in setOf("°C", "°F", "K") && to in setOf("°C", "°F", "K")) {
            val c = when (from) {
                "°C" -> value
                "°F" -> (value - 32.0) * 5.0 / 9.0
                else -> value - 273.15
            }
            val out = when (to) {
                "°C" -> c
                "°F" -> c * 9.0 / 5.0 + 32.0
                else -> c + 273.15
            }
            return "${formatNumber(value)} $from = ${formatNumber(out)} $to"
        }

        val lengthMeters = mapOf(
            "km" to 1000.0, "m" to 1.0, "cm" to 0.01, "mm" to 0.001,
            "ไมล์" to 1609.344, "นิ้ว" to 0.0254, "ฟุต" to 0.3048
        )
        val massGrams = mapOf(
            "kg" to 1000.0, "g" to 1.0, "mg" to 0.001,
            "ออนซ์" to 28.349523125, "ปอนด์" to 453.59237
        )
        val dataBytes = mapOf(
            "TB" to 1024.0.pow(4), "GB" to 1024.0.pow(3),
            "MB" to 1024.0.pow(2), "KB" to 1024.0
        )
        val timeSecs = mapOf(
            "ชั่วโมง" to 3600.0, "นาที" to 60.0, "วินาที" to 1.0
        )

        val tables = listOf(lengthMeters, massGrams, dataBytes, timeSecs)
        for (tbl in tables) {
            val fMul = tbl[from]
            val tMul = tbl[to]
            if (fMul != null && tMul != null) {
                val res = (value * fMul) / tMul
                return "${formatNumber(value)} $from = ${formatNumber(res)} $to"
            }
        }
        return null
    }

    private fun canonicalUnit(raw: String): String {
        return when (raw.trim().replace(Regex("\\s+"), " ")) {
            "km", "kilometer", "กิโลเมตร" -> "km"
            "m", "meter", "เมตร" -> "m"
            "cm", "centimeter", "sentimeter", "เซนติเมตร" -> "cm"
            "mm", "milimeter", "มิลลิเมตร" -> "mm"
            "mil", "mile", "miles", "ไมล์" -> "ไมล์"
            "inci", "inch", "นิ้ว" -> "นิ้ว"
            "kaki", "ft", "feet", "ฟุต" -> "ฟุต"
            "kg", "kilogram", "kilo", "กิโลกรัม" -> "kg"
            "g", "gr", "gram", "กรัม" -> "g"
            "mg", "มิลลิกรัม" -> "mg"
            "ons", "oz", "ounce", "ounces", "ออนซ์" -> "ออนซ์"
            "lb", "lbs", "pon", "ปอนด์" -> "ปอนด์"
            "c", "celcius", "celsius", "องศาเซลเซียส", "เซลเซียส", "derajat celcius", "derajat celsius" -> "°C"
            "f", "fahrenheit", "ฟาเรนไฮต์", "องศาฟาเรนไฮต์", "derajat fahrenheit" -> "°F"
            "k", "kelvin", "เคลวิน" -> "K"
            "tb", "terabyte", "เทระไบต์" -> "TB"
            "gb", "gigabyte", "กิกะไบต์" -> "GB"
            "mb", "megabyte", "เมกะไบต์" -> "MB"
            "kb", "kilobyte", "กิโลไบต์" -> "KB"
            "jam", "hour", "hours", "ชั่วโมง", "ชม", "ชม." -> "ชั่วโมง"
            "menit", "minute", "minutes", "นาที" -> "นาที"
            "detik", "second", "seconds", "วินาที", "วิ" -> "วินาที"
            else -> raw
        }
    }

    private fun tryArithmetic(s: String): String? {
        var expr = s
            .replace(
                Regex("^(?:(?:hitung(?:kan)?|berapa(?:\\s+hasil)?|hasil(?:\\s+dari)?|calculate|compute)\\s+|(?:คำนวณ(?:ให้หน่อย)?|คิดเลข|คิด|ผลลัพธ์)\\s*)"),
                ""
            )
            .trim()
        if (expr.isEmpty()) return null

        // Replace Indonesian/Thai magnitude words attached to numbers ("250 ribu" / "250 พัน" -> "250000")
        expr = Regex("(\\d+(?:[.,]\\d+)?)\\s*(miliar|milyar|juta|jt|ribu|rb|ล้าน|แสน|หมื่น|พัน)").replace(expr) { m ->
            val v = parseNumber(m.groupValues[1], m.groupValues[2]) ?: return@replace m.value
            if (abs(v - v.roundToLong()) < 1e-9) v.roundToLong().toString() else v.toString()
        }

        // Normalize Indonesian/Thai/English operator words to symbols
        expr = expr
            .replace(Regex("(?:\\b(?:ditambah|tambah|plus)\\b|บวก|รวมกับ|เพิ่ม)"), "+")
            .replace(Regex("(?:\\b(?:dikurangi|dikurang|kurang|minus)\\b|ลบด้วย|ลบออก|หักออก|หัก|ลบ)"), "-")
            .replace(Regex("(?:\\b(?:dikali|kali|times)\\b|คูณด้วย|คูณกับ|คูณ)"), "*")
            .replace(Regex("(?:\\b(?:dibagi|bagi|divided by)\\b|หารด้วย|หาร)"), "/")
            .replace(Regex("(?:\\b(?:pangkat)\\b|ยกกำลัง)"), "^")
            .replace('×', '*')
            .replace('÷', '/')
            .replace(Regex("(\\d)\\s*[xX]\\s*(\\d)"), "$1*$2")
            // Normalize numeric literals (supports both 1.500,5 and 1,500.5 formats)
            .replace(Regex("\\d[\\d.,]*\\d|\\d")) { normalizeNumberString(it.value) }
            .trim()

        // Must contain at least one binary arithmetic operator and ONLY valid math tokens
        if (!Regex("[+\\-*/^]").containsMatchIn(expr)) return null
        if (!Regex("^[0-9.+\\-*/^()\\s]+$").matches(expr)) return null
        // Exclude phone numbers / dates (e.g. "0812-3456-7890", "17-12-2026", "2026-12-17")
        if (Regex("^0\\d{2,}-\\d+").containsMatchIn(expr)) return null
        if (Regex("^\\d{1,4}-\\d{1,2}-\\d{2,4}$").matches(expr)) return null

        val result = evalExpression(expr) ?: return null
        if (result.isNaN() || result.isInfinite()) return null

        val prettyExpr = expr
            .replace("*", " × ")
            .replace("/", " ÷ ")
            .replace("+", " + ")
            .replace("-", " - ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return "$prettyExpr = ${formatNumber(result)}"
    }

    private fun normalizeNumberString(rawNum: String): String {
        val s = rawNum.trim()
        val lastDot = s.lastIndexOf('.')
        val lastComma = s.lastIndexOf(',')
        return when {
            lastDot >= 0 && lastComma >= 0 -> {
                if (lastComma > lastDot) s.replace(".", "").replace(',', '.')
                else s.replace(",", "")
            }
            lastDot >= 0 -> {
                val after = s.substringAfterLast('.')
                val before = s.substringBeforeLast('.')
                if (after.length == 3 && before.isNotEmpty() && before.all { it.isDigit() } && s.count { it == '.' } >= 1 && (s.count { it == '.' } > 1 || before.length in 1..3) && Regex("^\\d{1,3}(\\.\\d{3})+$").matches(s)) {
                    s.replace(".", "")
                } else s
            }
            lastComma >= 0 -> {
                if (Regex("^\\d{1,3}(,\\d{3})+$").matches(s)) s.replace(",", "")
                else s.replace(',', '.')
            }
            else -> s
        }
    }

    private fun parseNumber(rawNum: String, unit: String): Double? {
        val cleaned = normalizeNumberString(rawNum)
        val base = cleaned.toDoubleOrNull() ?: return null
        val mul = when (unit.lowercase(Locale.ROOT)) {
            "ribu", "rb", "พัน" -> 1_000.0
            "juta", "jt", "ล้าน" -> 1_000_000.0
            "miliar", "milyar" -> 1_000_000_000.0
            "หมื่น" -> 10_000.0
            "แสน" -> 100_000.0
            else -> 1.0
        }
        return base * mul
    }

    fun formatNumber(v: Double): String {
        return if (abs(v - v.roundToLong()) < 1e-6 && abs(v) < 1e15) {
            intFormat.get()!!.format(v.roundToLong())
        } else {
            decFormat.get()!!.format(v)
        }
    }

    private fun evalExpression(str: String): Double? {
        return ExprParser(str.replace(" ", "")).parse()
    }

    private class ExprParser(private val clean: String) {
        private var pos = 0

        fun parse(): Double? {
            val value = parseAddSub() ?: return null
            return if (pos == clean.length) value else null
        }

        private fun peek(): Char = if (pos < clean.length) clean[pos] else '\u0000'

        private fun eat(c: Char): Boolean {
            if (peek() == c) {
                pos++
                return true
            }
            return false
        }

        private fun parseAddSub(): Double? {
            var x = parseMulDiv() ?: return null
            while (true) {
                x = when {
                    eat('+') -> x + (parseMulDiv() ?: return null)
                    eat('-') -> x - (parseMulDiv() ?: return null)
                    else -> return x
                }
            }
        }

        private fun parseMulDiv(): Double? {
            var x = parseFactor() ?: return null
            while (true) {
                x = when {
                    eat('*') -> x * (parseFactor() ?: return null)
                    eat('/') -> {
                        val d = parseFactor() ?: return null
                        if (d == 0.0) return null
                        x / d
                    }
                    else -> return x
                }
            }
        }

        private fun parseFactor(): Double? {
            if (eat('+')) return parseFactor()
            if (eat('-')) return parseFactor()?.let { -it }
            val start = pos
            val x: Double = if (eat('(')) {
                val inner = parseAddSub() ?: return null
                if (!eat(')')) return null
                inner
            } else {
                while (peek() in '0'..'9' || peek() == '.') pos++
                if (pos == start) return null
                clean.substring(start, pos).toDoubleOrNull() ?: return null
            }
            return if (eat('^')) {
                val exp = parseFactor() ?: return null
                x.pow(exp)
            } else {
                x
            }
        }
    }
}
