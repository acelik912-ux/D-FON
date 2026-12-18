package com.acelik.asistan

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo

/**
 * D-FON'un korunması:
 *  - Silme koruması: cihaz yöneticisi olunca ana ekranda basılı tutup "Kaldır" çalışmaz;
 *    kilit servisi de "D-FON'u kaldır" penceresini şifresiz açılırsa kapatır.
 *  - Ayarlar kilidi: telefonun Ayarlar uygulaması kilitli uygulamalar listesine girer,
 *    sadece D-FON'dan parmak izi/şifre ile açılır.
 */
object Protect {

    const val SETTINGS_PKG = "com.android.settings"

    /** Reklamdan ya da bağlantıdan açılıp kaçamak yolu olan mağaza ve tarayıcılar. */
    val ESCAPE_PKGS = listOf(
        "com.android.vending",               // Play Store
        "com.sec.android.app.samsungapps",   // Galaxy Store
        "com.android.chrome",                // Chrome
        "com.sec.android.app.sbrowser",      // Samsung İnternet
        "com.google.android.googlequicksearchbox", // Google
    )

    private fun prefs(c: Context) = c.getSharedPreferences("kilit", Context.MODE_PRIVATE)

    // ---------------- silme koruması ----------------

    fun admin(c: Context) = ComponentName(c, AdminReceiver::class.java)
    private fun dpm(c: Context) = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun adminActive(c: Context): Boolean = try { dpm(c).isAdminActive(admin(c)) } catch (e: Exception) { false }

    fun adminIntent(c: Context): Intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin(c))
        .putExtra(
            DevicePolicyManager.EXTRA_ADD_EXPLANATION,
            "D-FON'un ana ekranda basılı tutularak silinmemesi için. D-FON hiçbir şeyi silmez, kilitlemez; " +
                "sadece kendisini korur. Kaldırmak istediğinde D-FON → 🛡 Silme koruması → \"D-FON'u kaldır\" (şifreyle)."
        )

    fun removeAdmin(c: Context) {
        try { dpm(c).removeActiveAdmin(admin(c)) } catch (ignored: Exception) {}
    }

    fun guardOn(c: Context) = prefs(c).getBoolean("silme_korumasi", false)
    fun setGuard(c: Context, on: Boolean) = prefs(c).edit().putBoolean("silme_korumasi", on).apply()

    /** Şifre girildikten sonra 2 dakika boyunca D-FON kaldırılabilir. */
    fun allowUninstall(c: Context) = prefs(c).edit().putLong("kaldir_izin", System.currentTimeMillis()).apply()
    fun uninstallAllowed(c: Context) = System.currentTimeMillis() - prefs(c).getLong("kaldir_izin", 0) < 120_000

    // ---------------- reklamdan indirme engeli ----------------

    /** Uygulama indirilen mağazalar: reklamdan/bağlantıdan açılamaz, D-FON'dan şifreyle açılır. */
    val STORE_PKGS = listOf("com.android.vending", "com.sec.android.app.samsungapps")

    fun adBlockOn(c: Context) = prefs(c).getBoolean("reklam_engel", true)
    fun setAdBlock(c: Context, on: Boolean) = prefs(c).edit().putBoolean("reklam_engel", on).apply()

    /**
     * Şifreyle, sadece 🚫 menüsünden bilerek verilen kısa yükleme izni. Bu süre boyunca indirilen
     * APK'nın "Yükle" penceresi kapatılmaz. Yeni yüklenen uygulamalar yine de kilitlenir.
     * Mağazayı açmak bu izni vermez.
     */
    fun allowInstall(c: Context, min: Int = 15) =
        prefs(c).edit().putLong("yukleme_izin", System.currentTimeMillis() + min * 60_000L).apply()
    fun installAllowed(c: Context) = System.currentTimeMillis() < prefs(c).getLong("yukleme_izin", 0)
    fun installLeftMin(c: Context) = ((prefs(c).getLong("yukleme_izin", 0) - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)
    fun stopInstallPass(c: Context) = prefs(c).edit().remove("yukleme_izin").apply()

    /** İzinsiz yüklenip kendiliğinden kilitlenen uygulamalar (D-FON açılınca gösterilir). */
    fun newLocked(c: Context): Set<String> = prefs(c).getStringSet("yeni_kilitli", emptySet()) ?: emptySet()
    fun addNewLocked(c: Context, pkg: String) =
        prefs(c).edit().putStringSet("yeni_kilitli", HashSet(newLocked(c)) + pkg).apply()
    fun clearNewLocked(c: Context) = prefs(c).edit().remove("yeni_kilitli").apply()

    private val PKG_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    /** Paket adı biçim olarak geçerli mi (yayından gelen veriye körü körüne güvenmemek için). */
    fun validPackage(pkg: String?) = pkg != null && pkg.length <= 255 && PKG_RE.matches(pkg)

    /**
     * Yeni kurulan uygulamayı kilitler (engel açıkken). Güncellemeler buraya hiç gelmez.
     * D-FON'un kendisi ve sistem uygulamaları kilitlenmez. Yükleme izni bunu ATLATMAZ.
     * @return kilitlendiyse true
     */
    fun lockNewApp(c: Context, pkg: String?): Boolean {
        if (!adBlockOn(c) || !validPackage(pkg) || pkg == c.packageName) return false
        val ai = try { c.packageManager.getApplicationInfo(pkg!!, 0) } catch (e: Exception) { return false }
        if (ai.flags and ApplicationInfo.FLAG_SYSTEM != 0) return false
        if (AppLock.isLocked(c, pkg!!) && pkg !in newLocked(c)) {
            // Zaten kilitliyse (ör. silinip yeniden yüklendi) sadece listeye ekle
            return false
        }
        AppLock.setLocked(c, pkg, true)
        Guard.setAlwaysAsk(c, pkg, true)
        addNewLocked(c, pkg)
        Diag.log(c, "kilit", "Yeni yüklenen uygulama kilitlendi: $pkg")
        return true
    }

    private fun launcherPackages(c: Context): Set<String> = try {
        c.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).map { it.activityInfo.packageName }.toHashSet()
    } catch (e: Exception) {
        emptySet()
    }

    /**
     * Kilit servisi kapalıyken (ör. telefon açılırken) kaçan kurulumları yakalar: ana ekrandaki
     * uygulamaları son bilinen listeyle karşılaştırır. İlk çalıştırmada sadece listeyi kaydeder.
     */
    fun scanNewApps(c: Context) {
        synchronized(this) {
            val now = launcherPackages(c)
            if (now.isEmpty()) return
            val p = prefs(c)
            val known = p.getStringSet("bilinen_paketler", null)
            val since = p.getLong("bilinen_zaman", 0L)
            p.edit().putStringSet("bilinen_paketler", HashSet(now)).putLong("bilinen_zaman", System.currentTimeMillis()).apply()
            if (known == null || !adBlockOn(c)) return
            for (pkg in now - known) {
                // Simgesi sonradan görünür olan eski uygulamaları yeni sayma
                val first = try { c.packageManager.getPackageInfo(pkg, 0).firstInstallTime } catch (e: Exception) { 0L }
                if (first >= since - 60_000L) lockNewApp(c, pkg)
            }
        }
    }

    /** Yayından gelen yeni paketi bilinen listeye ekler (tarama iki kez kilitlemesin). */
    fun rememberPackage(c: Context, pkg: String) {
        synchronized(this) {
            val p = prefs(c)
            val known = p.getStringSet("bilinen_paketler", null) ?: return
            p.edit().putStringSet("bilinen_paketler", HashSet(known) + pkg).apply()
        }
    }

    /** Mağazalarda "çıkınca 10 sn geri dönme" payı yok: her açılış D-FON'dan şifreyle olmalı. */
    fun noGrace(pkg: String) = pkg in STORE_PKGS

    // ---------------- ayarlar kilidi ----------------

    fun settingsLocked(c: Context) = AppLock.isLocked(c, SETTINGS_PKG)

    // ---------------- uygulama ne işe yarar ----------------

    private val KNOWN = mapOf(
        "com.google.android.youtube" to "▶️ YouTube: video izleme",
        "com.google.android.apps.youtube.kids" to "🧒 YouTube Kids: çocuklar için video",
        "com.google.android.apps.youtube.music" to "🎵 YouTube Music: müzik dinleme",
        "com.whatsapp" to "💬 WhatsApp: mesaj, sesli ve görüntülü arama",
        "com.whatsapp.w4b" to "💼 WhatsApp Business: işletme mesajlaşması",
        "org.telegram.messenger" to "💬 Telegram: mesajlaşma",
        "com.instagram.android" to "📸 Instagram: fotoğraf/video paylaşma",
        "com.facebook.katana" to "👥 Facebook: sosyal ağ",
        "com.facebook.orca" to "💬 Messenger: Facebook mesajları",
        "com.twitter.android" to "🐦 X (Twitter): kısa paylaşımlar, haberler",
        "com.zhiliaoapp.musically" to "🎵 TikTok: kısa videolar",
        "com.ss.android.ugc.trill" to "🎵 TikTok: kısa videolar",
        "com.snapchat.android" to "👻 Snapchat: fotoğraflı mesajlaşma",
        "com.android.vending" to "🛒 Play Store: uygulama ve oyun indirme mağazası (reklamlar buraya götürür)",
        "com.sec.android.app.samsungapps" to "🛒 Galaxy Store: Samsung uygulama mağazası",
        "com.android.chrome" to "🌐 Chrome: internet tarayıcısı (bağlantılar burada açılır)",
        "com.sec.android.app.sbrowser" to "🌐 Samsung İnternet: tarayıcı",
        "com.google.android.googlequicksearchbox" to "🔎 Google: arama ve Asistan",
        "com.android.settings" to "⚙️ Ayarlar: telefonun bütün ayarları (Wi-Fi, uygulamalar, kaldırma…)",
        "com.google.android.gm" to "✉️ Gmail: e-posta",
        "com.google.android.apps.maps" to "🗺 Haritalar: yol tarifi ve konum",
        "com.google.android.apps.photos" to "🖼 Google Fotoğraflar: fotoğraf yedeği",
        "com.google.android.apps.docs" to "📁 Drive: dosya saklama",
        "com.google.android.calendar" to "📅 Google Takvim",
        "com.sec.android.app.camera" to "📷 Kamera: fotoğraf ve video çekme",
        "com.sec.android.gallery3d" to "🖼 Galeri: fotoğraf ve videolar",
        "com.samsung.android.dialer" to "📞 Telefon: arama yapma",
        "com.samsung.android.messaging" to "✉️ Mesajlar: SMS",
        "com.samsung.android.app.contacts" to "👤 Rehber: kişiler",
        "com.sec.android.app.clockpackage" to "⏰ Saat: alarm, sayaç, kronometre",
        "com.samsung.android.calendar" to "📅 Takvim",
        "com.sec.android.app.popupcalculator" to "🧮 Hesap makinesi",
        "com.samsung.android.app.notes" to "📝 Samsung Notes: not alma",
        "com.sec.android.app.myfiles" to "📂 Dosyalarım: telefondaki dosyalar",
        "com.samsung.android.voc" to "🛠 Samsung Members: destek",
        "com.samsung.android.lool" to "🧹 Cihaz bakımı: pil ve depolama",
        "com.mojang.minecraftpe" to "🎮 Minecraft: blok inşa oyunu",
        "com.roblox.client" to "🎮 Roblox: oyun platformu",
        "com.spotify.music" to "🎵 Spotify: müzik",
        "com.netflix.mediaclient" to "🎬 Netflix: dizi ve film",
        "com.acelik.asistan" to "🤖 D-FON: senin asistanın",
    )

    /** Uygulamanın kısa tanımı: bilinen uygulamalar elle, diğerleri Android'in verdiği türe göre. */
    fun describe(c: Context, pkg: String): String {
        KNOWN[pkg]?.let { return it }
        val cat = try { c.packageManager.getApplicationInfo(pkg, 0).category } catch (e: Exception) { -1 }
        return when (cat) {
            ApplicationInfo.CATEGORY_GAME -> "🎮 Oyun"
            ApplicationInfo.CATEGORY_AUDIO -> "🎵 Müzik / ses"
            ApplicationInfo.CATEGORY_VIDEO -> "🎬 Video izleme"
            ApplicationInfo.CATEGORY_IMAGE -> "🖼 Fotoğraf / resim"
            ApplicationInfo.CATEGORY_SOCIAL -> "💬 Sosyal ağ / mesajlaşma"
            ApplicationInfo.CATEGORY_NEWS -> "📰 Haber / okuma"
            ApplicationInfo.CATEGORY_MAPS -> "🗺 Harita / konum"
            ApplicationInfo.CATEGORY_PRODUCTIVITY -> "📋 İş / verimlilik"
            8 -> "♿ Erişilebilirlik"
            else -> "📱 Telefona yüklü bir uygulama"
        }
    }

    /** Kilit durumu ve bugünkü kullanım (basılı tutunca gösterilir). */
    fun status(c: Context, pkg: String): String = buildString {
        if (!AppLock.isLocked(c, pkg)) {
            append("🔓 Her yerden açılabilir")
            return@buildString
        }
        append("🔒 Sadece D-FON'dan açılır")
        val used = Guard.usedMs(c, pkg) / 60_000
        val lim = Guard.limit(c, pkg)
        append("\n⏳ Bugün: $used dk")
        if (lim > 0) append(" / $lim dk")
        val once = Guard.sessionMin(c, pkg)
        when {
            Guard.needPin(c, pkg) -> append("\n🔑 $once dk doldu: şimdi şifreyle açılır")
            Guard.alwaysAsk(c, pkg) -> append("\n🔑 Her açılışta şifre sorar")
            once > 0 -> append("\n⏱ Tek seferde $once dk (kalan ${(Guard.sessionRemainingMs(c, pkg) / 60_000).coerceAtLeast(0)} dk), sonra şifre")
        }
    }
}

/** Cihaz yöneticisi: açıkken D-FON ana ekrandan basılı tutularak silinemez. */
class AdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence =
        "Bunu kapatırsan D-FON silinebilir. D-FON'u kaldırmak için: D-FON → 🛡 Silme koruması → \"D-FON'u kaldır\" (şifreyle)."
}
