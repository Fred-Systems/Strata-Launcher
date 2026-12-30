package com.supernova.launcher.features.media

import java.util.Locale
import kotlin.math.pow

// Arithmetic and unit expressions, evaluated on the device: no network, no
// model, instant. The utility card's "math" half and the "currency_math"
// tool's non-currency half both land here; currency itself goes through
// Frankfurter (live rates) in MediaFetchers.
//
// The parser is a small recursive-descent over + - * / ^ % and parentheses
// with unary minus — exactly the expressions people type into a chat ("12*8
// + 40/5", "(3+4)^2", "-5 + 10"). Anything it cannot read comes back null
// and the caller falls through to the model.
@Suppress("MagicNumber", "ReturnCount", "ComplexCondition")
object MediaMath {

    data class Result(val expression: String, val value: Double, val display: String)

    // "5 km to miles", "30 c in f", "2 kg in pounds": a unit conversion the
    // table below covers. Null when the text is not one of those.
    private val UNIT_PAIRS = listOf(
        Triple("km", "miles", 0.621371),
        Triple("kilometer", "miles", 0.621371),
        Triple("kilometers", "miles", 0.621371),
        Triple("mile", "km", 1.609344),
        Triple("miles", "km", 1.609344),
        Triple("kg", "pounds", 2.204623),
        Triple("kilogram", "pounds", 2.204623),
        Triple("kilograms", "pounds", 2.204623),
        Triple("lb", "kg", 0.453592),
        Triple("lbs", "kg", 0.453592),
        Triple("pound", "kg", 0.453592),
        Triple("pounds", "kg", 0.453592),
        Triple("c", "f", null as Double?),
        Triple("celsius", "fahrenheit", null as Double?),
        Triple("f", "c", null as Double?),
        Triple("fahrenheit", "celsius", null as Double?)
    )

    private val UNIT_PATTERN = Regex(
        "(-?\\d+(?:\\.\\d+)?)\\s*([a-z]+)\\s*(?:to|in|into)\\s*([a-z]+)",
        RegexOption.IGNORE_CASE
    )

    // The whole ask as a conversion or an arithmetic expression, or null.
    @Suppress("ReturnCount")
    fun solve(text: String): Result? {
        val trimmed = text.trim().trimEnd('.', '!', '?')
        if (trimmed.isEmpty()) return null
        unitConversion(trimmed)?.let { return it }
        val value = evalArithmetic(trimmed) ?: return null
        return Result(trimmed, value, format(value))
    }

    private fun unitConversion(text: String): Result? {
        val match = UNIT_PATTERN.find(text) ?: return null
        val amount = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val from = match.groupValues[2].lowercase(Locale.US)
        val to = match.groupValues[3].lowercase(Locale.US)
        val pair = UNIT_PAIRS.firstOrNull { it.first == from && it.second == to } ?: return null
        val factor = pair.third
        val converted = if (factor == null) {
            // Temperature: affine, not a factor.
            if (from.startsWith("c")) amount * 9 / 5 + 32 else (amount - 32) * 5 / 9
        } else {
            amount * factor
        }
        val display = "${format(amount)} $from = ${format(converted)} $to"
        return Result(text, converted, display)
    }

    // Pure arithmetic: null on anything the grammar does not cover.
    fun evalArithmetic(expression: String): Double? {
        val cleaned = expression
            .replace(",", "")
            .replace("×", "*").replace("÷", "/")
            .replace("^", "^")
            .trim()
        if (cleaned.isEmpty()) return null
        // Only expression-shaped text: a bare number or a real expression.
        if (!Regex("[0-9]").containsMatchIn(cleaned)) return null
        if (Regex("[a-zA-Z]{2,}").containsMatchIn(cleaned)) return null
        val parser = Parser(cleaned)
        val value = parser.parseExpression() ?: return null
        if (!parser.done()) return null
        return if (value.isFinite()) value else null
    }

    fun format(value: Double): String {
        val rounded = if (value == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            String.format(Locale.US, "%.6f", value).trimEnd('0').trimEnd('.')
        }
        return rounded.ifBlank { "0" }
    }

    // Recursive descent: expression = term {(+|-) term}, term = factor
    // {(*|/|%) factor}, factor = unary [^ factor], unary = [-+] unary | atom.
    private class Parser(private val text: String) {
        private var pos = 0

        fun done(): Boolean {
            skipSpaces()
            return pos >= text.length
        }

        fun parseExpression(): Double? {
            var left = parseTerm() ?: return null
            skipSpaces()
            while (pos < text.length && (text[pos] == '+' || text[pos] == '-')) {
                val op = text[pos]
                pos++
                val right = parseTerm() ?: return null
                left = if (op == '+') left + right else left - right
                skipSpaces()
            }
            return left
        }

        private fun parseTerm(): Double? {
            var left = parseFactor() ?: return null
            skipSpaces()
            while (pos < text.length && (text[pos] == '*' || text[pos] == '/' || text[pos] == '%')) {
                val op = text[pos]
                pos++
                val right = parseFactor() ?: return null
                left = when (op) {
                    '*' -> left * right
                    '/' -> if (right == 0.0) return null else left / right
                    else -> if (right == 0.0) return null else left % right
                }
                skipSpaces()
            }
            return left
        }

        private fun parseFactor(): Double? {
            val base = parseUnary() ?: return null
            skipSpaces()
            if (pos < text.length && text[pos] == '^') {
                pos++
                // Right-associative: 2^3^2 is 2^(3^2).
                val exponent = parseFactor() ?: return null
                return base.pow(exponent)
            }
            return base
        }

        private fun parseUnary(): Double? {
            skipSpaces()
            if (pos >= text.length) return null
            return when (text[pos]) {
                '-' -> {
                    pos++
                    val inner = parseUnary() ?: return null
                    -inner
                }
                '+' -> {
                    pos++
                    parseUnary()
                }
                '(' -> {
                    pos++
                    val inner = parseExpression() ?: return null
                    skipSpaces()
                    if (pos < text.length && text[pos] == ')') pos++ else return null
                    inner
                }
                else -> parseNumber()
            }
        }

        private fun parseNumber(): Double? {
            skipSpaces()
            val start = pos
            while (pos < text.length && (text[pos].isDigit() || text[pos] == '.')) pos++
            if (start == pos) return null
            return text.substring(start, pos).toDoubleOrNull()
        }

        private fun skipSpaces() {
            while (pos < text.length && text[pos] == ' ') pos++
        }
    }
}
