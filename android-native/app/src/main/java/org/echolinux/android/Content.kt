package org.echolinux.android

import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** Validation and formatting shared with EchoLinux (linux-native/src/domain/content.cpp). */
internal object Content {
    private val ibanPattern = Regex("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$")
    private val ibanSeparators = Regex("[\\s.-]")
    private val decimalPattern = Regex("^([0-9]{1,9})(?:[.,]([0-9]{1,2}))?$")

    fun validIban(iban: String): Boolean {
        if (!ibanPattern.matches(iban)) return false
        var remainder = 0
        for (c in iban.substring(4) + iban.substring(0, 4)) {
            val value = if (c.isDigit()) c - '0' else c - 'A' + 10
            remainder = (remainder * (if (value > 9) 100 else 10) + value) % 97
        }
        return remainder == 1
    }

    fun position(input: Obj): Obj? {
        val lat = input.optDouble("lat", 1000.0)
        val lon = input.optDouble("lon", 1000.0)
        if (!lat.isFinite() || !lon.isFinite() || abs(lat) > 90.0 || abs(lon) > 180.0) return null
        fun round6(v: Double) = floor(v * 1e6 + 0.5) / 1e6
        val point = obj("lat" to round6(lat), "lon" to round6(lon))
        val rawAcc = input.opt("acc")
        if (rawAcc is Number) {
            val acc = rawAcc.toDouble()
            if (acc.isFinite()) point.put("acc", acc.coerceIn(0.0, 100000.0).roundToInt())
        }
        return point
    }

    fun payment(input: Obj): Obj? {
        val rawIban = input.s("iban")
        if (rawIban.length > 80) return null
        val iban = rawIban.replace(ibanSeparators, "").uppercase(Locale.ROOT)
        val name = input.s("name").clean(70)
        val why = input.s("why").clean(140)
        val rawAmt = input.opt("amt")
        val amount = if (rawAmt is Number) rawAmt.toLong() else 0L
        if (
            input.s("cur") != "EUR" ||
                amount !in 1L..99999999999L ||
                name.isEmpty() ||
                !validIban(iban)
        )
            return null
        return obj("amt" to amount, "cur" to "EUR", "iban" to iban, "name" to name, "why" to why)
    }

    // No floating point conversion in the path from the amount field to the QR code.
    fun cents(amount: String): Long {
        val match = decimalPattern.matchEntire(amount.trim()) ?: return 0L
        val whole = match.groupValues[1].toLong()
        val frac = match.groupValues[2].padEnd(2, '0').toLong()
        return 100L * whole + frac
    }

    fun epcText(input: Obj): String {
        val p = payment(input) ?: return ""
        val amount = p.getLong("amt")
        val whole = amount / 100L
        val fraction = (amount % 100L).toString().padStart(2, '0')
        val lines =
            mutableListOf(
                "BCD",
                "002",
                "1",
                "SCT",
                "",
                p.s("name"),
                p.s("iban"),
                "EUR$whole.$fraction",
            )
        val purpose = p.s("why")
        if (purpose.isNotEmpty()) {
            lines.add("")
            lines.add("")
            lines.add(purpose)
        }
        val result = lines.joinToString("\n")
        return if (result.toByteArray(Charsets.UTF_8).size <= 331) result else ""
    }

    fun formatEur(cents: Long): String {
        val fmt = NumberFormat.getCurrencyInstance(Locale.getDefault())
        fmt.currency = Currency.getInstance("EUR")
        fmt.minimumFractionDigits = 2
        fmt.maximumFractionDigits = 2
        return fmt.format(cents / 100.0)
    }

    fun cleanButtons(input: Arr?): Arr {
        val result = arr()
        if (input == null) return result
        for (i in 0 until minOf(input.length(), 12)) {
            val pair = input.optJSONArray(i) ?: continue
            if (pair.length() != 2) continue
            val label = pair.optString(0).clean(40)
            val value = pair.optString(1).take(64)
            if (label.isNotEmpty() && value.isNotEmpty()) result.put(arr(label, value))
        }
        return result
    }
}
