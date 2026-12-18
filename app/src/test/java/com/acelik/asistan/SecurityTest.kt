package com.acelik.asistan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/** Şifre saklama, yanlış deneme beklemesi, paket adı denetimi, yedek dışı anahtarlar ve hesap makinesi. */
class SecurityTest {

    // ---------------- şifre özeti ----------------

    @Test fun pbkdf2_roundTrip() {
        val rec = PinHash.create("4821", iterations = 1000)
        assertTrue(rec.startsWith("pbkdf2$1000$"))
        assertTrue(PinHash.verify(rec, "4821"))
        assertFalse(PinHash.verify(rec, "4822"))
        assertFalse(PinHash.verify(rec, ""))
    }

    @Test fun pbkdf2_defaultIterations() {
        val rec = PinHash.create("123456")
        assertTrue(rec.startsWith("pbkdf2$${PinHash.ITERATIONS}$"))
        assertTrue(PinHash.verify(rec, "123456"))
    }

    @Test fun pbkdf2_saltMakesRecordsDifferent() {
        assertNotEquals(PinHash.create("1111", iterations = 1000), PinHash.create("1111", iterations = 1000))
    }

    @Test fun recordDoesNotContainPin() {
        val rec = PinHash.create("975310", iterations = 1000)
        assertFalse(rec.contains("975310"))
    }

    @Test fun legacyRecordMigratesWithoutKnowingPin() {
        // v1.0.58 ve öncesi: SHA-256(tuz + şifre)
        val oldSalt = "a1b2c3d4"
        val oldHash = PinHash.legacy(oldSalt, "2468")
        val wrapped = PinHash.wrapLegacy(oldHash, oldSalt, iterations = 1000)
        assertTrue(PinHash.isWrapped(wrapped))
        assertTrue(PinHash.verify(wrapped, "2468"))
        assertFalse(PinHash.verify(wrapped, "2469"))
        assertFalse(wrapped.contains(oldHash))
    }

    @Test fun brokenRecordsNeverVerify() {
        assertFalse(PinHash.verify("", "1234"))
        assertFalse(PinHash.verify("pbkdf2\$abc\$zz\$zz", "1234"))
        assertFalse(PinHash.verify("sha256\$1\$00\$00", "1234"))
    }

    // ---------------- yanlış deneme ----------------

    @Test fun noWaitForFirstFourMistakes() {
        for (f in 0..4) assertEquals(0L, PinHash.delayFor(f))
        assertEquals(30_000L, PinHash.delayFor(5))
        assertTrue(PinHash.delayFor(6) > PinHash.delayFor(5))
        assertTrue(PinHash.delayFor(9) > PinHash.delayFor(8))
        assertEquals(PinHash.delayFor(10), PinHash.delayFor(50))
    }

    @Test fun waitCountsDown() {
        val t = 1_000_000L
        assertEquals(30_000L, PinHash.waitMs(5, t, t))
        assertEquals(20_000L, PinHash.waitMs(5, t, t + 10_000))
        assertEquals(0L, PinHash.waitMs(5, t, t + 31_000))
        assertEquals(0L, PinHash.waitMs(3, t, t))
    }

    @Test fun clockRollbackDoesNotSkipWait() {
        val t = 5_000_000L
        // Saat geri alınırsa bekleme baştan sayılır
        assertEquals(PinHash.delayFor(6), PinHash.waitMs(6, t, t - 3_600_000L))
    }

    // ---------------- paket adı / yedek ----------------

    @Test fun packageNameValidation() {
        assertTrue(Protect.validPackage("com.android.vending"))
        assertTrue(Protect.validPackage("com.mojang.minecraftpe"))
        assertFalse(Protect.validPackage(null))
        assertFalse(Protect.validPackage(""))
        assertFalse(Protect.validPackage("vending"))
        assertFalse(Protect.validPackage("com..x"))
        assertFalse(Protect.validPackage("com.x/../y"))
        assertFalse(Protect.validPackage("1com.x"))
    }

    @Test fun storesHaveNoGracePeriod() {
        assertTrue(Protect.noGrace("com.android.vending"))
        assertTrue(Protect.noGrace("com.sec.android.app.samsungapps"))
        assertFalse(Protect.noGrace("com.google.android.youtube"))
    }

    @Test fun backupSkipsSecretsAndPasses() {
        for (k in listOf("pin_ozet", "pin_tuz", "yukleme_izin", "kaldir_izin", "izin_pkg", "izin_zaman", "bilinen_paketler")) {
            assertTrue(k, Backup.skip(k))
        }
        assertFalse(Backup.skip("kilitli"))
        assertFalse(Backup.skip("oturum_dk"))
    }

    // ---------------- hesap makinesi ----------------

    @Test fun calcBasics() {
        assertEquals(0, BigDecimal("875").compareTo(Calc.eval("125×(3+4)")))
        assertEquals(0, BigDecimal("220").compareTo(Calc.eval("200+10%")))
        assertEquals(0, BigDecimal("3.5").compareTo(Calc.eval("7÷2")))
        assertEquals("1.234.567,5", Calc.format(BigDecimal("1234567.5")))
    }

    @Test fun calcSpeech() {
        assertEquals("🧮 125 × 4 = 500", Calc.speech("125 çarpı 4 kaç eder"))
        assertEquals("🧮 250 × 20 % = 50", Calc.speech("250'nin yüzde 20'si"))
        assertNull(Calc.speech("feneri aç"))
        assertNull(Calc.speech("annemi ara"))
        assertNull(Calc.speech("medya sesi 50"))
    }
}
