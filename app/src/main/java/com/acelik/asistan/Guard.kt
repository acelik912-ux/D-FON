package com.acelik.asistan

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Kilit şifresi (PIN / parmak izi) ve kilitli uygulamalar için günlük süre sınırı.
 * Şifre telefonda PBKDF2 (tuzlu, 120.000 tur) özeti olarak ayrı bir dosyada saklanır (PinStore);
 * düz hali tutulmaz, Android yedeğine ve D-FON yedek dosyasına girmez.
 */
object Guard {

    private fun prefs(c: Context) = c.getSharedPreferences("kilit", Context.MODE_PRIVATE)

    // ---------------- şifre ----------------

    fun hasPin(c: Context) = PinStore.hasPin(c)

    fun biometricOn(c: Context) = prefs(c).getBoolean("biyometrik", true)

    @Volatile
    private var authedUntil = 0L

    /** Şifre az önce (1 dakika içinde) doğrulandı mı? */
    fun authed() = System.currentTimeMillis() < authedUntil
    private fun markAuthed() {
        authedUntil = System.currentTimeMillis() + 60_000
    }

    private fun waitText(ms: Long): String {
        val sec = ms / 1000 + 1
        return if (sec < 60) "$sec sn" else "${(sec + 59) / 60} dk"
    }

    /**
     * Şifre belirlenmişse sorar (önce parmak izi, olmazsa PIN); doğruysa ok() çalışır.
     * Şifre yoksa doğrudan ok(). force: az önce doğrulanmış olsa bile yine sor.
     */
    fun ask(a: Activity, title: String, force: Boolean = false, ok: () -> Unit) {
        if (!hasPin(a) || (!force && authed())) { ok(); return }
        if (biometricOn(a)) biometric(a, title, ok) else pinDialog(a, title, ok)
    }

    private fun biometric(a: Activity, title: String, ok: () -> Unit) {
        try {
            val exec = a.mainExecutor
            val prompt = BiometricPrompt.Builder(a)
                .setTitle("D-FON kilidi")
                .setSubtitle(title)
                .setNegativeButton("Şifre gir", exec) { _, _ -> pinDialog(a, title, ok) }
                .build()
            prompt.authenticate(CancellationSignal(), exec, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    markAuthed()
                    PinStore.resetFails(a)
                    ok()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    // 5 = iptal edildi, 10 = kullanıcı vazgeçti; diğerlerinde (parmak izi yok, kilitlendi…) şifreye geç
                    if (errorCode != 5 && errorCode != 10) pinDialog(a, title, ok)
                }
            })
        } catch (e: Exception) {
            pinDialog(a, title, ok)
        }
    }

    private fun pinField(a: Activity, hint: String) = EditText(a).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    private fun pinDialog(a: Activity, title: String, ok: () -> Unit) {
        if (a.isFinishing) return
        val wait = PinStore.waitMs(a)
        if (wait > 0) {
            Toast.makeText(a, "Çok fazla yanlış deneme. ${waitText(wait)} bekle.", Toast.LENGTH_LONG).show()
            return
        }
        val field = pinField(a, "Şifre")
        val box = LinearLayout(a).apply {
            setPadding(60, 20, 60, 0)
            addView(field, LinearLayout.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(a)
            .setTitle("🔑 $title")
            .setView(box)
            .setPositiveButton("Tamam") { _, _ ->
                val pin = field.text.toString()
                val ctx = a.applicationContext
                // PBKDF2 yavaştır (bilerek): ekran donmasın diye arka planda
                Thread {
                    val r = PinStore.check(ctx, pin)
                    a.runOnUiThread {
                        when (r) {
                            is PinStore.Result.Ok -> { markAuthed(); ok() }
                            is PinStore.Result.Wrong -> Toast.makeText(
                                a,
                                if (r.waitMs > 0) "Yanlış şifre. Çok fazla yanlış deneme: ${waitText(r.waitMs)} bekle." else "Yanlış şifre",
                                Toast.LENGTH_LONG
                            ).show()
                            is PinStore.Result.Locked -> Toast.makeText(
                                a, "Çok fazla yanlış deneme. ${waitText(r.waitMs)} bekle.", Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }.start()
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    /** Şifre belirleme / değiştirme / kaldırma ekranı. */
    fun setup(a: Activity, done: (String) -> Unit) {
        if (!hasPin(a)) { newPin(a, done); return }
        ask(a, "Kilit ayarları", force = true) {
            val bio = biometricOn(a)
            AlertDialog.Builder(a)
                .setTitle("🔑 Kilit şifresi")
                .setItems(arrayOf("Şifreyi değiştir", "Şifreyi kaldır", if (bio) "Parmak izini kapat" else "Parmak izini aç")) { _, w ->
                    when (w) {
                        0 -> newPin(a, done)
                        1 -> { PinStore.set(a, null); done("🔓 Kilit şifresi kaldırıldı.") }
                        else -> {
                            prefs(a).edit().putBoolean("biyometrik", !bio).apply()
                            done(if (bio) "Parmak izi kapatıldı; sadece şifre sorulacak." else "Parmak izi açıldı.")
                        }
                    }
                }
                .setNegativeButton("Kapat", null)
                .show()
        }
    }

    private fun newPin(a: Activity, done: (String) -> Unit) {
        val p1 = pinField(a, "Yeni şifre (4-8 rakam)")
        val p2 = pinField(a, "Tekrar")
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 20, 60, 0)
            addView(TextView(a).apply {
                text = "Bu şifre; kilitli uygulamaları açarken, kilidi kaldırırken ve süre sınırını değiştirirken sorulur. " +
                    "Telefonda kayıtlı parmak izin de geçerlidir. Şifreyi unutursan sıfırlamanın tek yolu D-FON'un " +
                    "verilerini silmektir (önce yedek al)."
                textSize = 13f
            })
            addView(p1)
            addView(p2)
        }
        AlertDialog.Builder(a)
            .setTitle("🔑 Kilit şifresi belirle")
            .setView(box)
            .setPositiveButton("Kaydet") { _, _ ->
                val a1 = p1.text.toString()
                when {
                    a1.length !in 4..8 -> done("Şifre 4-8 rakam olmalı; kaydedilmedi.")
                    a1 != p2.text.toString() -> done("İki şifre aynı değil; kaydedilmedi.")
                    else -> {
                        val ctx = a.applicationContext
                        Thread {
                            PinStore.set(ctx, a1)
                            a.runOnUiThread { markAuthed(); done("🔑 Kilit şifresi kaydedildi.") }
                        }.start()
                    }
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    // ---------------- günlük süre sınırı ----------------

    private fun day() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    /** Günlük sınır (dakika); 0 = sınır yok. */
    fun limit(c: Context, pkg: String) = prefs(c).getInt("sure_$pkg", 0)

    fun setLimit(c: Context, pkg: String, minutes: Int) {
        val e = prefs(c).edit()
        if (minutes <= 0) e.remove("sure_$pkg") else e.putInt("sure_$pkg", minutes)
        e.apply()
    }

    fun usedMs(c: Context, pkg: String) = prefs(c).getLong("kul_${pkg}_${day()}", 0L)
    private fun bonusMs(c: Context, pkg: String) = prefs(c).getLong("ek_${pkg}_${day()}", 0L)

    fun addUsage(c: Context, pkg: String, ms: Long) {
        if (ms <= 0) return
        val p = prefs(c)
        val today = day()
        val e = p.edit().putLong("kul_${pkg}_$today", usedMs(c, pkg) + ms)
        // eski günlerin kayıtlarını temizle
        for (k in p.all.keys) if ((k.startsWith("kul_") || k.startsWith("ek_")) && !k.endsWith("_$today")) e.remove(k)
        e.apply()
    }

    fun addBonus(c: Context, pkg: String, minutes: Int) {
        prefs(c).edit().putLong("ek_${pkg}_${day()}", bonusMs(c, pkg) + minutes * 60_000L).apply()
    }

    /** Bugün kalan süre (ms). Sınır yoksa çok büyük bir sayı. */
    fun remainingMs(c: Context, pkg: String): Long {
        val l = limit(c, pkg)
        if (l <= 0) return Long.MAX_VALUE / 4
        return l * 60_000L + bonusMs(c, pkg) - usedMs(c, pkg)
    }

    fun remainingText(c: Context, pkg: String): String? {
        if (limit(c, pkg) <= 0) return null
        val m = Math.ceil(remainingMs(c, pkg).coerceAtLeast(0) / 60_000.0).toInt()
        return if (m <= 0) "süre doldu" else "$m dk kaldı"
    }

    // ---------------- tek seferde kullanım (oturum) süresi ----------------
    // Kilitli bir uygulama toplam X dakika açık kalınca kapanır; yeniden açmak şifre ister.
    // 60 dk hiç kullanılmazsa sayaç sıfırlanır (gerçek bir ara verilmiş sayılır).

    /** Tüm kilitli uygulamalar için tek seferde süre (dk); 0 = kapalı. Varsayılan 20. */
    fun sessionMin(c: Context) = prefs(c).getInt("oturum_dk", 20)
    fun setSessionMin(c: Context, m: Int) = prefs(c).edit().putInt("oturum_dk", m).apply()

    /** Bu uygulamaya özel tek seferde süre (dk); ayarlanmamışsa genel süre. 0 = kapalı. */
    fun sessionMin(c: Context, pkg: String): Int {
        val m = prefs(c).getInt("oturum_dk_$pkg", -1)
        return if (m >= 0) m else sessionMin(c)
    }
    fun hasOwnSessionMin(c: Context, pkg: String) = prefs(c).getInt("oturum_dk_$pkg", -1) >= 0

    /** m < 0: genel süreye dön. */
    fun setSessionMin(c: Context, pkg: String, m: Int) {
        val e = prefs(c).edit()
        if (m < 0) e.remove("oturum_dk_$pkg") else e.putInt("oturum_dk_$pkg", m)
        e.apply()
    }

    /**
     * Düğmeye her dokunuşta şifre sorulsun mu? Kapalıysa ilk açılış serbesttir; şifre ancak
     * tek seferde süre dolduktan sonra sorulur. Ayarlar, mağazalar ve tarayıcılarda varsayılan açık.
     */
    fun alwaysAsk(c: Context, pkg: String): Boolean {
        if (pkg in Protect.STORE_PKGS) return true   // mağazalar: değiştirilemez
        val p = prefs(c)
        val k = "her_sefer_$pkg"
        return if (p.contains(k)) p.getBoolean(k, false)
        else pkg == Protect.SETTINGS_PKG || pkg in Protect.ESCAPE_PKGS
    }
    fun setAlwaysAsk(c: Context, pkg: String, on: Boolean) = prefs(c).edit().putBoolean("her_sefer_$pkg", on).apply()

    private const val BREAK_MS = 60 * 60_000L

    fun sessionUsedMs(c: Context, pkg: String): Long {
        val p = prefs(c)
        if (System.currentTimeMillis() - p.getLong("oturum_son_$pkg", 0) > BREAK_MS) return 0L
        return p.getLong("oturum_kul_$pkg", 0L)
    }

    fun addSessionUsage(c: Context, pkg: String, ms: Long) {
        if (ms <= 0) return
        prefs(c).edit().putLong("oturum_kul_$pkg", sessionUsedMs(c, pkg) + ms)
            .putLong("oturum_son_$pkg", System.currentTimeMillis()).apply()
    }

    fun sessionRemainingMs(c: Context, pkg: String): Long {
        val m = sessionMin(c, pkg)
        if (m <= 0) return Long.MAX_VALUE / 4
        return m * 60_000L - sessionUsedMs(c, pkg)
    }

    /** Süre doldu, şifre bekleniyor mu? */
    fun needPin(c: Context, pkg: String) = prefs(c).getBoolean("oturum_sifre_$pkg", false)

    fun setNeedPin(c: Context, pkg: String, on: Boolean) {
        val e = prefs(c).edit()
        if (on) e.putBoolean("oturum_sifre_$pkg", true) else e.remove("oturum_sifre_$pkg")
        // her iki durumda da yeni süre sıfırdan başlar
        e.remove("oturum_kul_$pkg").remove("oturum_son_$pkg").apply()
    }

    /**
     * Kilitli uygulama düğmeye dokunmadan (sesle, yazıyla, dosya/mesaj göndererek) açılmak istenince:
     * şifre varsa her seferinde parmak izi/şifre sorar, doğruysa go() çalışır; şifre yoksa hiç açmaz.
     * Uygulama kilitli değilse null döner (çağıran normal yoldan devam eder).
     */
    fun lockedGate(a: Activity, pkg: String, name: String, go: () -> Unit): String? {
        if (!AppLock.isLocked(a, pkg)) return null
        if (!hasPin(a)) {
            return "🔒 $name kilitli: sesle ya da yazarak açılmaz, D-FON'daki düğmesine dokun.\n" +
                "(Sesle parmak iziyle açabilmek için 🛠 D-FON → 🔑 Kilit şifresi belirle.)"
        }
        a.runOnUiThread {
            ask(a, "$name kilitli — açmak için", force = true) {
                setNeedPin(a, pkg, false)
                val r = blockedReason(a, pkg, name)
                if (r != null) {
                    Toast.makeText(a, r, Toast.LENGTH_LONG).show()
                } else {
                    AppLock.allow(a, pkg)
                    try { go() } catch (e: Exception) { Toast.makeText(a, "$name açılamadı.", Toast.LENGTH_SHORT).show() }
                }
            }
        }
        return "🔒 $name kilitli: parmak izi ya da şifre istiyorum."
    }

    /** Sesle/yazıyla açma ve dosya gönderme için: uygulama şu an açılamıyorsa nedenini döner. */
    fun blockedReason(c: Context, pkg: String, name: String, checkPin: Boolean = true): String? {
        if (!AppLock.isLocked(c, pkg)) return null
        if (limit(c, pkg) > 0 && remainingMs(c, pkg) <= 0) {
            return "⏳ $name için bugünkü süre (${limit(c, pkg)} dk) doldu. Yarın yenilenir."
        }
        if (needPin(c, pkg)) {
            return "⏱ $name için ${sessionMin(c, pkg)} dakikalık süre doldu. Açmak için D-FON'daki düğmesine dokunup şifreni gir."
        }
        if (checkPin && hasPin(c) && !authed()) {
            return "🔒 $name şifreyle kilitli. Açmak için D-FON'daki düğmesine dokunup şifreni gir."
        }
        return null
    }
}
