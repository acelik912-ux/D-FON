package com.acelik.asistan

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt

/** Hava widget'ına dokununca açılan 30 günlük hava durumu ekranı. */
class WeatherMonthActivity : Activity() {

    private lateinit var list: LinearLayout
    private lateinit var status: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun card(color: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(16).toFloat(); setStroke(dp(1), stroke)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0F1626.toInt())
            setPadding(dp(16), dp(40), dp(16), dp(16))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(this).apply {
            text = "🌦️ 30 günlük hava"
            setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(Button(this).apply {
            text = "↻ Yenile"; isAllCaps = false
            setOnClickListener { load() }
        })
        root.addView(head)
        status = TextView(this).apply {
            setTextColor(0xFFCFD6E0.toInt()); textSize = 13f; setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        load()
    }

    private fun load() {
        status.text = "Yükleniyor…"
        list.removeAllViews()
        Thread {
            val days = try { WeatherWidget.fetchMonth(this) } catch (e: Exception) { null }
            // Ana ekrandaki widget'ı da tazele
            try { WeatherWidget.updateAll(this, true) } catch (ignored: Exception) {}
            runOnUiThread { if (!isFinishing) show(days) }
        }.start()
    }

    private fun show(days: List<WeatherWidget.Day>?) {
        if (days.isNullOrEmpty()) {
            status.text = if (!Prayer.hasLocation(this)) "Konum yok. D-FON'da 📍 Konumu bul'a bas."
            else "Hava bilgisi alınamadı. İnternet bağlantısını kontrol edip Yenile'ye bas."
            return
        }
        val place = Prayer.placeName(this)?.substringBefore(",")?.trim()
        status.text = listOfNotNull(place, "${days.size} gün").joinToString(" · ")
        val inFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val outFmt = SimpleDateFormat("d MMM EEE", Locale("tr"))
        var longShown = false
        days.forEachIndexed { i, d ->
            if (d.longRange && !longShown) {
                longShown = true
                list.addView(TextView(this).apply {
                    text = "Buradan sonrası uzun vadeli eğilim: sıcaklık ve yağış tahmini kesin değildir, yalnızca fikir verir."
                    setTextColor(0xFFFFD98A.toInt()); textSize = 13f
                    setPadding(dp(4), dp(14), dp(4), dp(8))
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = card(if (d.longRange) 0xFF182235.toInt() else 0xFF1E2A44.toInt(),
                    if (i == 0) 0xFFE2B653.toInt() else 0x55E2B653)
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            val name = when (i) { 0 -> "Bugün"; 1 -> "Yarın"; else -> try { outFmt.format(inFmt.parse(d.date)!!) } catch (e: Exception) { d.date } }
            row.addView(TextView(this).apply {
                text = name; setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, -2, 1.3f))
            val (icon, desc) = if (d.code != null) {
                val k = WeatherWidget.kind(d.code); k.icon to k.text
            } else {
                val mm = d.mm ?: 0.0
                when {
                    mm >= 5 && d.max <= 2 -> "❄️" to "Kar olası"
                    mm >= 5 -> "🌧️" to "Yağışlı olası"
                    mm >= 1 -> "🌦️" to "Hafif yağış olası"
                    else -> "🌤️" to "Kuru olası"
                }
            }
            row.addView(TextView(this).apply { text = icon; textSize = 26f; setPadding(0, 0, dp(10), 0) })
            row.addView(TextView(this).apply {
                text = desc + (d.rain?.let { if (it > 0) "\n💧 %$it" else "" } ?: "")
                setTextColor(0xFFCFD6E0.toInt()); textSize = 13f
            }, LinearLayout.LayoutParams(0, -2, 1.6f))
            row.addView(TextView(this).apply {
                text = "${d.max.roundToInt()}° / ${d.min.roundToInt()}°"
                setTextColor(0xFFFFD98A.toInt()); textSize = 17f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.END
            })
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(8)) })
        }
        list.addView(TextView(this).apply {
            text = "Kaynak: Open-Meteo (ilk 16 gün günlük tahmin, sonrası ECMWF uzun vadeli tahmin)"
            setTextColor(0xFF8A94A6.toInt()); textSize = 11f; setPadding(dp(4), dp(8), dp(4), dp(20))
        })
    }
}
