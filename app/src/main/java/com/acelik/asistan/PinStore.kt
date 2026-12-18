package com.acelik.asistan

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Kilit şifresinin özeti ve yanlış deneme sayacı için Android'e bağlı olmayan hesaplar
 * (birim testleri telefonsuz çalışabilsin diye ayrı).
 *
 * Kayıt biçimi: "pbkdf2$<tur>$<tuz hex>$<özet hex>" ya da eski SHA-256 kaydından dönüştürülmüşse
 * "pbkdf2w$<tur>$<tuz hex>$<özet hex>$<eski tuz>" (bu durumda PBKDF2'ye giren değer eski SHA-256 özetidir).
 */
object PinHash {

    const val ITERATIONS = 120_000
    private const val KEY_BITS = 256

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun randomSalt(): ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it) }

    /** Eski (v1.0.58 ve öncesi) kayıt: SHA-256(tuz + şifre), hex. */
    fun legacy(salt: String, pin: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest((salt + pin).toByteArray(Charsets.UTF_8)))

    fun pbkdf2(secret: String, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        val spec = PBEKeySpec(secret.toCharArray(), salt, iterations, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** Yeni şifre için kayıt üretir. */
    fun create(pin: String, iterations: Int = ITERATIONS, salt: ByteArray = randomSalt()): String =
        "pbkdf2\$$iterations\$${hex(salt)}\$${hex(pbkdf2(pin, salt, iterations))}"

    /** Eski SHA-256 kaydını şifreyi bilmeden PBKDF2 ile sarar (şifre değişmez). */
    fun wrapLegacy(legacyHash: String, legacySalt: String, iterations: Int = ITERATIONS, salt: ByteArray = randomSalt()): String =
        "pbkdf2w\$$iterations\$${hex(salt)}\$${hex(pbkdf2(legacyHash, salt, iterations))}\$$legacySalt"

    /** Şifre kayıtla uyuşuyor mu? (sabit süreli karşılaştırma) */
    fun verify(record: String, pin: String): Boolean {
        val parts = record.split('$')
        return try {
            when {
                parts.size == 4 && parts[0] == "pbkdf2" -> {
                    val calc = pbkdf2(pin, unhex(parts[2]), parts[1].toInt())
                    MessageDigest.isEqual(calc, unhex(parts[3]))
                }
                parts.size == 5 && parts[0] == "pbkdf2w" -> {
                    val calc = pbkdf2(legacy(parts[4], pin), unhex(parts[2]), parts[1].toInt())
                    MessageDigest.isEqual(calc, unhex(parts[3]))
                }
                else -> false
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Sarılmış (eski) kayıt mı? Doğru şifre girilince düz PBKDF2'ye çevrilir. */
    fun isWrapped(record: String) = record.startsWith("pbkdf2w\$")

    // ---------------- yanlış deneme ----------------

    /** Art arda yanlış deneme sayısına göre bekleme süresi (ms). İlk 4 yanlışta bekleme yok. */
    fun delayFor(fails: Int): Long = when {
        fails < 5 -> 0L
        fails == 5 -> 30_000L
        fails == 6 -> 60_000L
        fails == 7 -> 2 * 60_000L
        fails == 8 -> 5 * 60_000L
        fails == 9 -> 10 * 60_000L
        else -> 30 * 60_000L
    }

    /**
     * Şu an kaç ms beklenmeli? Saat geri alınmışsa (now < lastFail) bekleme baştan sayılır,
     * böylece saati değiştirerek bekleme atlanamaz.
     */
    fun waitMs(fails: Int, lastFail: Long, now: Long): Long {
        val d = delayFor(fails)
        if (d == 0L) return 0L
        if (now < lastFail) return d
        return (lastFail + d - now).coerceAtLeast(0L)
    }
}

/**
 * Kilit şifresinin telefonda saklanması. Ayrı bir dosyada durur ("kilit_sifre"); bu dosya
 * Android yedeğine ve D-FON'un kendi yedek dosyasına girmez. Şifre hiçbir yerde düz yazılmaz.
 */
object PinStore {

    private const val FILE = "kilit_sifre"
    private const val K_RECORD = "kayit"
    private const val K_FAILS = "hata"
    private const val K_LAST = "son_hata"

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private fun legacyPrefs(c: Context) = c.getSharedPreferences("kilit", Context.MODE_PRIVATE)
    private val lock = Any()

    fun hasPin(c: Context) = prefs(c).contains(K_RECORD) || legacyPrefs(c).contains("pin_ozet")

    /** Eski SHA-256 kaydı varsa şifreyi bilmeden PBKDF2'ye sarar ve eski kaydı siler. Arka planda çağır. */
    fun migrate(c: Context) {
        synchronized(lock) { migrateLocked(c) }
    }

    private fun migrateLocked(c: Context) {
        val old = legacyPrefs(c)
        val hash = old.getString("pin_ozet", null)
        val salt = old.getString("pin_tuz", null)
        if (hash != null && salt != null && !prefs(c).contains(K_RECORD)) {
            // commit: kayıt diske yazılmadan eskisi silinmesin
            if (prefs(c).edit().putString(K_RECORD, PinHash.wrapLegacy(hash, salt)).commit()) {
                old.edit().remove("pin_ozet").remove("pin_tuz").commit()
            }
        } else if (hash != null && prefs(c).contains(K_RECORD)) {
            // Yeni kayıt zaten var (ör. eski bir yedekten gelen artık): eskisini temizle
            old.edit().remove("pin_ozet").remove("pin_tuz").commit()
        }
    }

    /** pin == null: şifreyi kaldırır. Yavaş (PBKDF2): arka planda çağır. */
    fun set(c: Context, pin: String?) {
        synchronized(lock) {
            val e = prefs(c).edit()
            if (pin == null) e.remove(K_RECORD) else e.putString(K_RECORD, PinHash.create(pin))
            e.remove(K_FAILS).remove(K_LAST).commit()
            legacyPrefs(c).edit().remove("pin_ozet").remove("pin_tuz").commit()
        }
    }

    /** Yanlış denemeler yüzünden şu an beklenmesi gereken süre (ms). */
    fun waitMs(c: Context): Long {
        val p = prefs(c)
        return PinHash.waitMs(p.getInt(K_FAILS, 0), p.getLong(K_LAST, 0L), System.currentTimeMillis())
    }

    sealed class Result {
        object Ok : Result()
        data class Wrong(val waitMs: Long) : Result()
        data class Locked(val waitMs: Long) : Result()
    }

    /** Şifreyi dener. Bekleme süresi dolmadan denenirse hiç bakmaz. Yavaş (PBKDF2): arka planda çağır. */
    fun check(c: Context, pin: String): Result {
        synchronized(lock) { return checkLocked(c, pin) }
    }

    private fun checkLocked(c: Context, pin: String): Result {
        migrateLocked(c)
        val wait = waitMs(c)
        if (wait > 0) return Result.Locked(wait)
        val p = prefs(c)
        val record = p.getString(K_RECORD, null) ?: return Result.Wrong(0)
        if (PinHash.verify(record, pin)) {
            val e = p.edit().remove(K_FAILS).remove(K_LAST)
            // Eski kayıttan sarılmışsa doğru şifreyle düz PBKDF2'ye çevir
            if (PinHash.isWrapped(record)) e.putString(K_RECORD, PinHash.create(pin))
            e.commit()
            return Result.Ok
        }
        val fails = p.getInt(K_FAILS, 0) + 1
        val now = System.currentTimeMillis()
        p.edit().putInt(K_FAILS, fails).putLong(K_LAST, now).commit()
        return Result.Wrong(PinHash.waitMs(fails, now, now))
    }

    /** Parmak izi doğrulanınca yanlış deneme sayacı sıfırlanır. */
    fun resetFails(c: Context) {
        prefs(c).edit().remove(K_FAILS).remove(K_LAST).apply()
    }
}
