package com.acelik.asistan

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Hesap makinesi: dört işlem, parantez, yüzde ("200 + 10%" = 220).
 * Sesle de çalışır: "125 çarpı 4 kaç eder", "yüz bölü sekiz", "250'nin yüzde 20'si".
 */
object Calc {

    class CalcError(msg: String) : Exception(msg)

    private val MC = MathContext.DECIMAL64

    /** "12,5 × (3 + 4)" gibi ifadeyi hesaplar. Hata varsa CalcError atar. */
    fun eval(expr: String): BigDecimal {
        val p = Parser(expr.replace('×', '*').replace('÷', '/').replace('−', '-').replace(" ", ""))
        val v = p.sum().first
        if (p.i < p.s.length) throw CalcError("Anlaşılmadı")
        return v
    }

    private class Parser(val s: String) {
        var i = 0
        private fun peek() = if (i < s.length) s[i] else '\u0000'

        /** (değer, yüzde mi) */
        fun sum(): Pair<BigDecimal, Boolean> {
            var (v, pct) = product()
            while (peek() == '+' || peek() == '-') {
                val op = s[i++]
                val (r, rp) = product()
                // "200 + 10%" telefon hesap makinelerindeki gibi 200'ün %10'u kadar ekler
                val add = if (rp) v.multiply(r, MC) else r
                v = if (op == '+') v.add(add, MC) else v.subtract(add, MC)
                pct = false
            }
            return v to pct
        }

        fun product(): Pair<BigDecimal, Boolean> {
            var (v, pct) = unary()
            while (peek() == '*' || peek() == '/' || peek() == '(') {
                val op = if (peek() == '(') '*' else s[i++]
                val (r, _) = unary()
                v = if (op == '*') v.multiply(r, MC) else {
                    if (r.signum() == 0) throw CalcError("Sıfıra bölünmez")
                    v.divide(r, MC)
                }
                pct = false
            }
            return v to pct
        }

        fun unary(): Pair<BigDecimal, Boolean> {
            if (peek() == '-') { i++; val (v, p) = unary(); return v.negate() to p }
            if (peek() == '+') { i++; return unary() }
            var v = atom()
            var pct = false
            while (peek() == '%') { i++; v = v.divide(BigDecimal(100), MC); pct = true }
            return v to pct
        }

        fun atom(): BigDecimal {
            if (peek() == '(') {
                i++
                val v = sum().first
                if (peek() == ')') i++   // kapanmamış parantezi kullanıcı unutmuş olabilir
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == ',' || s[i] == '.')) i++
            if (start == i) throw CalcError("Eksik sayı")
            val num = s.substring(start, i).replace(".", "").replace(',', '.')
            return num.toBigDecimalOrNull() ?: throw CalcError("Sayı hatalı")
        }
    }

    private val SYM = DecimalFormatSymbols(Locale("tr")).apply { decimalSeparator = ','; groupingSeparator = '.' }

    /** 1234567.5 → "1.234.567,5" */
    fun format(v: BigDecimal): String {
        val r = v.round(MathContext(12, RoundingMode.HALF_UP)).stripTrailingZeros()
        if (r.abs() >= BigDecimal("1e15") || (r.signum() != 0 && r.abs() < BigDecimal("1e-9"))) {
            return DecimalFormat("0.######E0", SYM).format(r)
        }
        return DecimalFormat("#,##0.##########", SYM).format(r)
    }

    // ---------------- sesle hesap ----------------

    private val UNITS = mapOf(
        "sifir" to 0, "bir" to 1, "iki" to 2, "uc" to 3, "dort" to 4, "bes" to 5, "alti" to 6, "yedi" to 7,
        "sekiz" to 8, "dokuz" to 9, "on" to 10, "yirmi" to 20, "otuz" to 30, "kirk" to 40, "elli" to 50,
        "altmis" to 60, "yetmis" to 70, "seksen" to 80, "doksan" to 90,
    )
    private val OPS = mapOf(
        "arti" to "+", "topla" to "+", "eksi" to "-", "cikar" to "-", "carpi" to "*", "kere" to "*",
        "x" to "*", "bolu" to "/", "bol" to "/",
    )
    private val FILLER = setOf(
        "kac", "kactir", "eder", "yapar", "nedir", "ne", "hesapla", "hesaplar", "misin", "sonuc", "sonucu",
        "esittir", "esit", "toplam", "lutfen", "ile", "ve", "da", "de", "bana", "soyle", "si", "i", "u",
    )

    private fun ascii(s: String) = s.lowercase(Locale("tr"))
        .replace('ı', 'i').replace('ş', 's').replace('ç', 'c')
        .replace('ğ', 'g').replace('ö', 'o').replace('ü', 'u')

    /**
     * Söylenen/yazılan cümle bir hesapsa sonucunu döner ("125 × 4 = 500"), değilse null.
     * Sadece sayı, işlem ve "kaç eder" gibi dolgu sözleri varsa hesap sayılır.
     */
    fun speech(raw: String): String? {
        var t = ascii(raw).replace('’', '\'')
            .replace(Regex("(\\d)\\s*'\\s*[a-z]+"), "$1")      // 250'nin → 250
            .replace(Regex("%\\s*(\\d)"), " yuzde $1")              // %20 → yüzde 20
            .replace("×", " * ").replace("÷", " / ").replace("−", " - ")
            .replace(Regex("([+*/()%=?-])"), " $1 ")
        t = t.replace(Regex("[^a-z0-9,.+*/()%= -]"), " ")
        val words = t.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return null

        val out = StringBuilder()
        var numbers = 0
        var ops = 0
        var spoken = -1L      // sözle söylenen sayı birikimi ("yüz yirmi beş")
        var spokenTotal = 0L
        var percentNext = false
        var pendingPercentOf: String? = null   // "250 nin yüzde 20 si"

        fun flushSpoken() {
            if (spoken >= 0 || spokenTotal > 0) {
                out.append(spokenTotal + maxOf(spoken, 0)).append(' ')
                numbers++
                spoken = -1; spokenTotal = 0
                if (percentNext) { out.append("% "); percentNext = false }
            }
        }

        for (w0 in words) {
            val w = w0.trimEnd('?')
            when {
                w.isEmpty() || w == "=" || w == "?" -> {}
                w.matches(Regex("\\d[\\d.,]*")) -> {
                    flushSpoken()
                    // "3.5" ondalık, "1.000" binlik sayılır
                    val n = if (!w.contains(',') && w.contains('.') && !w.split('.').drop(1).all { it.length == 3 }) w.replace('.', ',') else w
                    out.append(n.trimEnd('.', ',')).append(' ')
                    numbers++
                    if (percentNext) { out.append("% "); percentNext = false }
                }
                UNITS.containsKey(w) -> {
                    val u = UNITS[w]!!.toLong()
                    spoken = maxOf(spoken, 0) + u
                }
                w == "yuz" -> spoken = (if (spoken <= 0) 1 else spoken) * 100
                w == "bin" -> { spokenTotal += (if (spoken <= 0) 1 else spoken) * 1000; spoken = 0 }
                w == "milyon" -> { spokenTotal += (if (spoken <= 0) 1 else spoken) * 1_000_000; spoken = 0 }
                w == "yuzde" -> {
                    flushSpoken()
                    // "250'nin yüzde 20'si" → 250 * 20%
                    if (numbers > 0 && ops < numbers) { pendingPercentOf = "*"; out.append("* "); ops++ }
                    percentNext = true
                }
                w == "virgul" || w == "nokta" -> {
                    flushSpoken(); if (out.endsWith(" ")) out.setLength(out.length - 1); out.append(','); numbers--
                }
                OPS.containsKey(w) -> { flushSpoken(); out.append(OPS[w]).append(' '); ops++ }
                w in setOf("+", "-", "*", "/", "(", ")", "%") -> {
                    flushSpoken(); out.append(w).append(' '); if (w in setOf("+", "-", "*", "/")) ops++
                }
                w in FILLER || w.startsWith("nin") || w.startsWith("nun") -> {}
                else -> return null
            }
        }
        flushSpoken()
        if (ops == 0 || numbers < 2 && pendingPercentOf == null) return null
        val expr = out.toString().trim().replace(Regex("\\s*,\\s*"), ",")
        return try {
            val v = eval(expr)
            "🧮 ${pretty(expr)} = ${format(v)}"
        } catch (e: CalcError) {
            "🧮 ${pretty(expr)}: ${e.message}"
        } catch (e: Exception) {
            null
        }
    }

    fun pretty(expr: String) = expr.replace("*", "×").replace("/", "÷").replace(Regex("\\s+"), " ").trim()

    // ---------------- geçmiş ----------------

    fun history(c: Context): List<String> =
        c.getSharedPreferences("hesap", Context.MODE_PRIVATE).getString("gecmis", "")!!
            .split('\n').filter { it.isNotBlank() }

    fun addHistory(c: Context, line: String) {
        val h = (listOf(line) + history(c)).take(30)
        c.getSharedPreferences("hesap", Context.MODE_PRIVATE).edit().putString("gecmis", h.joinToString("\n")).apply()
    }
}

/** D-FON içindeki hesap makinesi ekranı. */
class CalcActivity : Activity() {

    private var expr = StringBuilder()
    private lateinit var exprView: TextView
    private lateinit var resultView: TextView
    private lateinit var historyView: TextView
    private var justEvaluated = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int, r: Int = 18) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(14), dp(36), dp(14), dp(14))
        }
        root.addView(TextView(this).apply {
            text = "🧮 Hesap makinesi"
            setTextColor(Color.WHITE); textSize = 20f; typeface = Typeface.DEFAULT_BOLD
        })
        historyView = TextView(this).apply {
            setTextColor(0xFF8FA3BF.toInt()); textSize = 14f; gravity = Gravity.END
            maxLines = 4; setPadding(0, dp(8), 0, 0)
            setOnClickListener { showHistory() }
        }
        root.addView(historyView, LinearLayout.LayoutParams(-1, 0, 1f))
        exprView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 38f; gravity = Gravity.END
            maxLines = 2; ellipsize = TextUtils.TruncateAt.START
        }
        root.addView(exprView)
        resultView = TextView(this).apply {
            setTextColor(ACCENT); textSize = 26f; gravity = Gravity.END
            setPadding(0, dp(2), 0, dp(10)); maxLines = 1
            setOnLongClickListener { copyResult(); true }
        }
        root.addView(resultView)

        val rows = listOf(
            listOf("C", "(", ")", "÷"),
            listOf("7", "8", "9", "×"),
            listOf("4", "5", "6", "−"),
            listOf("1", "2", "3", "+"),
            listOf("%", "0", ",", "⌫"),
        )
        rows.forEach { row ->
            val r = LinearLayout(this)
            row.forEach { k -> r.addView(key(k), LinearLayout.LayoutParams(0, dp(66), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }) }
            root.addView(r)
        }
        root.addView(key("="), LinearLayout.LayoutParams(-1, dp(62)).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        setContentView(root)
        refresh()
    }

    private fun key(k: String) = TextView(this).apply {
        text = k
        gravity = Gravity.CENTER
        textSize = if (k == "=") 30f else 26f
        typeface = Typeface.DEFAULT_BOLD
        val bg = when {
            k == "=" -> ACCENT
            k == "C" -> 0xFF7A2E3A.toInt()
            k in setOf("÷", "×", "−", "+", "%", "(", ")", "⌫") -> 0xFF2D4A70.toInt()
            else -> 0xFF22324A.toInt()
        }
        setTextColor(if (k == "=") BG else Color.WHITE)
        background = round(bg)
        setOnClickListener { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); press(k) }
        if (k == "⌫") setOnLongClickListener { expr.clear(); refresh(); true }
    }

    private fun press(k: String) {
        val ops = "+−×÷"
        when (k) {
            "C" -> { expr.clear(); justEvaluated = false }
            "⌫" -> if (expr.isNotEmpty()) expr.setLength(expr.length - 1)
            "=" -> { evaluate(); return }
            else -> {
                if (justEvaluated && (k[0].isDigit() || k == "," || k == "(")) expr.clear()
                justEvaluated = false
                val last = expr.lastOrNull()
                when {
                    k in ops.map { it.toString() } -> {
                        if (expr.isEmpty() && k != "−") return
                        if (last != null && last in ops) expr.setLength(expr.length - 1)
                        expr.append(k)
                    }
                    k == "," -> {
                        // aynı sayıda ikinci virgül olmasın
                        val tail = expr.takeLastWhile { it.isDigit() || it == ',' }
                        if (tail.contains(',')) return
                        if (tail.isEmpty()) expr.append('0')
                        expr.append(',')
                    }
                    else -> expr.append(k)
                }
            }
        }
        refresh()
    }

    private fun evaluate() {
        if (expr.isEmpty()) return
        val e = expr.toString()
        try {
            val v = Calc.eval(e.replace('−', '-'))
            val r = Calc.format(v)
            Calc.addHistory(this, "$e = $r")
            expr.clear()
            expr.append(r.replace(".", ""))
            justEvaluated = true
            resultView.text = ""
            exprView.text = r
            showRecent()
        } catch (ex: Calc.CalcError) {
            resultView.text = ex.message
        } catch (ex: Exception) {
            resultView.text = "Anlaşılmadı"
        }
    }

    private fun refresh() {
        exprView.text = if (expr.isEmpty()) "0" else expr.toString()
        resultView.text = try {
            val e = expr.toString().replace('−', '-')
            if (e.any { it in "+-×÷%" } && e.last().let { it.isDigit() || it == ')' || it == '%' }) "= " + Calc.format(Calc.eval(e)) else ""
        } catch (ex: Exception) { "" }
        showRecent()
    }

    private fun showRecent() {
        historyView.text = Calc.history(this).take(4).reversed().joinToString("\n")
    }

    private fun copyResult() {
        val text = (resultView.text.toString().removePrefix("= ").ifBlank { exprView.text.toString() })
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Sonuç", text))
        Toast.makeText(this, "📋 $text kopyalandı", Toast.LENGTH_SHORT).show()
    }

    private fun showHistory() {
        val h = Calc.history(this)
        if (h.isEmpty()) return
        android.app.AlertDialog.Builder(this)
            .setTitle("🕘 Son hesaplar (dokun: sonucu kullan)")
            .setItems(h.toTypedArray()) { _, w ->
                expr.clear()
                expr.append(h[w].substringAfterLast("= ").replace(".", ""))
                justEvaluated = true
                refresh()
            }
            .setNegativeButton("Kapat", null)
            .setNeutralButton("Temizle") { _, _ ->
                getSharedPreferences("hesap", MODE_PRIVATE).edit().remove("gecmis").apply()
                showRecent()
            }
            .show()
    }

    companion object {
        private val BG = 0xFF0F1A2A.toInt()
        private val ACCENT = 0xFFFFD166.toInt()
    }
}
