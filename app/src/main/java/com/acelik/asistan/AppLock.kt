package com.acelik.asistan

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast

/**
 * "Sadece D-FON'dan açılsın": Kilitli bir uygulama D-FON dışında bir yerden
 * (ana ekran, son uygulamalar, bildirim, mağaza…) açılırsa hemen ana ekrana döner.
 * D-FON'dan açılınca, o uygulamadan çıkana kadar serbesttir.
 * Telefonda çalışır; hiçbir şey kaydedilmez ya da gönderilmez.
 */
object AppLock {

    private fun prefs(c: Context) = c.getSharedPreferences("kilit", Context.MODE_PRIVATE)

    fun locked(c: Context): Set<String> = prefs(c).getStringSet("kilitli", emptySet()) ?: emptySet()
    fun isLocked(c: Context, pkg: String) = pkg in locked(c)
    fun setLocked(c: Context, pkg: String, on: Boolean) {
        val s = HashSet(locked(c))
        if (on) s.add(pkg) else s.remove(pkg)
        prefs(c).edit().putStringSet("kilitli", s).apply()
    }

    /** D-FON bu uygulamayı açmak üzere: kısa süreliğine geçiş izni ver. */
    fun allow(c: Context, pkg: String) {
        prefs(c).edit().putString("izin_pkg", pkg).putLong("izin_zaman", System.currentTimeMillis()).apply()
    }

    /** D-FON az önce bu uygulamaya geçiş izni verdi mi (izni harcamadan bakar). */
    fun hasPass(c: Context, pkg: String): Boolean {
        val p = prefs(c)
        return p.getString("izin_pkg", null) == pkg && System.currentTimeMillis() - p.getLong("izin_zaman", 0) < 15_000
    }

    /** Bekleyen geçiş izni hangi uygulama için (yoksa null). */
    internal fun passTarget(c: Context): String? {
        val p = prefs(c)
        if (System.currentTimeMillis() - p.getLong("izin_zaman", 0) >= 15_000) return null
        return p.getString("izin_pkg", null)
    }

    internal fun clearPass(c: Context) {
        prefs(c).edit().remove("izin_pkg").remove("izin_zaman").apply()
    }

    internal fun takePass(c: Context, pkg: String): Boolean {
        val p = prefs(c)
        val ok = p.getString("izin_pkg", null) == pkg &&
            System.currentTimeMillis() - p.getLong("izin_zaman", 0) < 15_000
        if (ok) p.edit().remove("izin_pkg").remove("izin_zaman").apply()
        return ok
    }

    /** Erişilebilirlik ayarlarında kilit servisi açık mı? */
    fun serviceEnabled(c: Context): Boolean {
        val want = ComponentName(c, AppLockService::class.java).flattenToString()
        val list = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return list.split(':').any { it.equals(want, ignoreCase = true) }
    }
}

class AppLockService : AccessibilityService() {

    enum class Dir { UP, DOWN, LEFT, RIGHT }

    private val handler = Handler(Looper.getMainLooper())
    private val limitHit = Runnable { onLimit() }

    /** Ekran kapanınca süre sayımı durur, açılınca devam eder. */
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> { pauseCount(); opened.clear() }
                Intent.ACTION_USER_PRESENT -> resumeCount()
                // Kilit ekranı yoksa (ya da hemen açıldıysa) USER_PRESENT hiç gelmez: sayaç durmuş kalıyordu
                Intent.ACTION_SCREEN_ON -> if (!keyguardLocked()) resumeCount()
            }
        }
    }

    /**
     * Reklamdan indirme engelinin son kalesi: yeni bir uygulama yüklenirse (engel açıkken) hemen
     * kilitlenir; sadece D-FON'dan şifreyle açılır. Yükleme izni bunu atlatmaz. Güncellemeler
     * (EXTRA_REPLACING) yeni kurulum sayılmaz; D-FON ve sistem uygulamaları kilitlenmez.
     */
    private val installs = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != Intent.ACTION_PACKAGE_ADDED || i.data?.scheme != "package") return
            if (i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            val p = i.data?.schemeSpecificPart
            if (!Protect.validPackage(p)) return
            Protect.lockNewApp(c, p)
            Protect.rememberPackage(c, p!!)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            val pf = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(installs, pf, Context.RECEIVER_EXPORTED)
            else registerReceiver(installs, pf)
        } catch (ignored: Exception) {
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(screen, f)
        } catch (ignored: Exception) {
        }
        Diag.log(this, "kilit", "Erişilebilirlik servisi bağlandı")
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCH_MS)
        // Telefon açılırken ya da servis kapalıyken kaçan kurulumlar; eski şifre kaydının dönüşümü
        val app = applicationContext
        Thread {
            try { PinStore.migrate(app) } catch (ignored: Exception) {}
            try { Protect.scanNewApps(app) } catch (ignored: Exception) {}
        }.start()
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(enforceCheck)
        pauseCount()
        try { unregisterReceiver(screen) } catch (ignored: Exception) {}
        try { unregisterReceiver(installs) } catch (ignored: Exception) {}
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------------- günlük süre sınırı ----------------

    private var sessionStart = 0L
    /** Bu ekran açıklığında D-FON'dan açılmış kilitli uygulamalar → son görülme zamanı */
    private val opened = HashMap<String, Long>()
    private val GRACE_MS = 10_000L
    private var lastReal: String? = null

    private fun resumeCount() {
        val p = session ?: return
        if (sessionStart > 0) return
        val daily = if (Guard.limit(this, p) > 0) Guard.remainingMs(this, p) else Long.MAX_VALUE
        val once = if (Guard.sessionMin(this, p) > 0) Guard.sessionRemainingMs(this, p) else Long.MAX_VALUE
        if (daily == Long.MAX_VALUE && once == Long.MAX_VALUE) return
        sessionStart = System.currentTimeMillis()
        handler.removeCallbacks(limitHit)
        handler.postDelayed(limitHit, minOf(daily, once).coerceAtLeast(0))
    }

    private fun pauseCount() {
        handler.removeCallbacks(limitHit)
        val p = session ?: return
        if (sessionStart > 0) {
            val ms = System.currentTimeMillis() - sessionStart
            Guard.addUsage(this, p, ms)
            Guard.addSessionUsage(this, p, ms)
            sessionStart = 0
        }
    }

    private fun endSession() {
        pauseCount()
        // Uygulamadan çıkıldığı an: 10 sn içinde geri dönülürse kilit sormaz
        session?.let { opened[it] = System.currentTimeMillis() }
        session = null
    }

    private fun onLimit() {
        val p = session ?: return
        endSession()
        opened.remove(p)
        performGlobalAction(GLOBAL_ACTION_HOME)
        // YouTube gibi uygulamalar ana ekrana dönünce küçük ekranda oynamaya devam eder; onu da kapat
        handler.postDelayed({ closePip(p) }, 900)
        // Arka planda da kalmasın: son uygulamalardan kaldır, sonra işlemini durdur
        handler.postDelayed({ removeFromRecents(p) }, 2600)
        handler.postDelayed({ killInBackground(p) }, 5200)
        if (Guard.sessionMin(this, p) > 0 && Guard.sessionRemainingMs(this, p) <= 1000) {
            Guard.setNeedPin(this, p, true)
            say("⏱ ${appName(p)}: ${Guard.sessionMin(this, p)} dakika doldu, kapattım. Tekrar açmak için şifre gerekiyor.")
            Diag.log(this, "kilit", "Oturum süresi doldu: $p")
        } else {
            say("⏳ ${appName(p)} için bugünkü süre doldu.")
            Diag.log(this, "kilit", "Süre doldu: $p")
        }
    }

    private fun appName(pkg: String) = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        "Bu uygulama"
    }

    // ---------------- sesle ekran kontrolü ----------------

    fun swipe(d: Dir): Boolean {
        val m = resources.displayMetrics
        val w = m.widthPixels.toFloat()
        val h = m.heightPixels.toFloat()
        val path = Path()
        when (d) {
            // Aşağı kaydır = içerik yukarı akar: parmak aşağıdan yukarı
            Dir.DOWN -> { path.moveTo(w / 2, h * 0.72f); path.lineTo(w / 2, h * 0.28f) }
            Dir.UP -> { path.moveTo(w / 2, h * 0.28f); path.lineTo(w / 2, h * 0.72f) }
            Dir.RIGHT -> { path.moveTo(w * 0.15f, h / 2); path.lineTo(w * 0.85f, h / 2) }
            Dir.LEFT -> { path.moveTo(w * 0.85f, h / 2); path.lineTo(w * 0.15f, h / 2) }
        }
        return dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 350)).build(),
            null, null
        )
    }

    // ---------------- küçük ekran (resim içinde resim) ----------------

    /** Bu paketin küçük ekran (PiP) penceresi varsa ekrandaki yerini döner. */
    private fun pipBounds(pkg: String?): android.graphics.Rect? {
        if (android.os.Build.VERSION.SDK_INT < 26) return null
        return try {
            windows.firstOrNull { w ->
                w.isInPictureInPictureMode && (pkg == null || w.root?.packageName?.toString() == pkg)
            }?.let { w -> android.graphics.Rect().also { w.getBoundsInScreen(it) } }
        } catch (e: Exception) { null }
    }

    /** Küçük ekranı kapatır: önce menüsündeki Kapat düğmesi, olmazsa aşağıdaki kapatma alanına sürükleme. */
    private fun closePip(pkg: String, tries: Int = 0) {
        val r = pipBounds(pkg) ?: return
        if (tries > 3) { Diag.log(this, "kilit", "Küçük ekran kapatılamadı: $pkg"); return }
        Diag.log(this, "kilit", "Küçük ekran kapatılıyor: $pkg")
        // 1) Pencereye dokun → kontroller çıkar → "Kapat / Close / Dismiss" düğmesine bas
        tap(r.exactCenterX(), r.exactCenterY())
        handler.postDelayed({
            var done = false
            try {
                for (w in windows) {
                    val root = w.root ?: continue
                    for (word in listOf("Kapat", "Close", "Dismiss", "Kapatın")) {
                        val n = root.findAccessibilityNodeInfosByText(word).firstOrNull { it.isClickable || it.parent?.isClickable == true }
                        if (n != null) { (if (n.isClickable) n else n.parent).performAction(AccessibilityNodeInfo.ACTION_CLICK); done = true; break }
                    }
                    if (done) break
                }
            } catch (ignored: Exception) {}
            if (!done) {
                // 2) Sürükleyip ekranın altındaki ✕ alanına bırak
                val b = pipBounds(pkg)
                if (b != null) {
                    val m = resources.displayMetrics
                    val path = Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()); lineTo(m.widthPixels / 2f, m.heightPixels - m.density * 60) }
                    dispatchGesture(GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0, 900)).build(), null, null)
                }
            }
            handler.postDelayed({ if (pipBounds(pkg) != null) closePip(pkg, tries + 1) }, 1500)
        }, 700)
    }

    private fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build(),
            null, null
        )
    }

    private fun label(n: AccessibilityNodeInfo): String? {
        val t = n.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) return t
        val d = n.contentDescription?.toString()?.trim()
        return if (d.isNullOrEmpty()) null else d
    }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int, f: (AccessibilityNodeInfo) -> Unit) {
        if (n == null || depth > 60) return
        if (!n.isVisibleToUser) return
        f(n)
        for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, f)
    }

    fun readScreen(): Boolean {
        val out = ArrayList<String>()
        walk(rootInActiveWindow, 0) { n ->
            if (!n.isPassword) label(n)?.let { if (out.lastOrNull() != it && out.size < 2000) out.add(it) }
        }
        if (out.isEmpty()) {
            say("Ekranda okunacak yazı bulamadım.")
            return true
        }
        Speaker.speak(this, out.joinToString("\n"))
        return true
    }

    fun readClickables(): Boolean {
        val out = LinkedHashSet<String>()
        walk(rootInActiveWindow, 0) { n ->
            if (n.isClickable || n.parent?.isClickable == true) label(n)?.let { if (it.length <= 40) out.add(it) }
        }
        if (out.isEmpty()) say("Ekranda adı olan bir düğme bulamadım.")
        else Speaker.speak(this, "Şunlara dokunabilirsin: " + out.take(25).joinToString(", "))
        return true
    }

    private fun best(query: String): AccessibilityNodeInfo? {
        val q = FileTools.norm(query)
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        walk(rootInActiveWindow, 0) { n ->
            val l = label(n) ?: return@walk
            val ln = FileTools.norm(l)
            if (ln.isEmpty()) return@walk
            val score = when {
                ln == q -> 100
                ln.startsWith(q) -> 80
                q.startsWith(ln) && ln.length >= 3 -> 70   // "ayarlara" ~ "ayarlar"
                ln.contains(" $q") || ln.contains(q) && q.length >= 4 -> 50
                else -> 0
            } - minOf(ln.length / 20, 10)
            if (score > bestScore) { bestScore = score; best = n }
        }
        return best
    }

    /** Söylenene en çok benzeyen ekran öğesinin yazısı (yoksa null). */
    fun findLabel(query: String): String? = best(query)?.let { label(it) }

    /** Görünen yazısı söylenene en çok benzeyen öğeye dokunur. */
    fun clickText(query: String, reportMissing: Boolean): Boolean {
        val n = best(query)
        if (n == null) {
            if (reportMissing) say("\"$query\" ekranda bulunamadı. \"Neler var\" diyerek seçenekleri dinleyebilirsin.")
            return false
        }
        var c: AccessibilityNodeInfo? = n
        var hops = 0
        while (c != null && !c.isClickable && hops < 6) { c = c.parent; hops++ }
        if (c != null && c.isClickable && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = Rect()
        n.getBoundsInScreen(r)
        return tap(r.exactCenterX(), r.exactCenterY())
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow
        var field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field == null || !field.isEditable) {
            field = null
            walk(root, 0) { n -> if (field == null && n.isEditable) field = n }
        }
        val f = field
        if (f == null) {
            say("Yazı yazılacak bir kutu bulamadım.")
            return true
        }
        f.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return true
    }

    fun say(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    companion object {
        @Volatile
        var instance: AppLockService? = null
            private set
    }

    // ---------------- uygulama kilidi ----------------

    /** Şu an D-FON'dan izinle açılmış ve hâlâ kullanılan kilitli uygulama. */
    private var session: String? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // Mağazanın reklamdan açılan "Yükle" penceresi bazen ayrı bir pencere olarak gelir
            handler.removeCallbacks(storeCheck)
            handler.postDelayed(storeCheck, 120)
            // Pencere değişti ama uygulama olayı gelmeyebilir (küçük ekran, üstte açılıp kapanan panel)
            handler.removeCallbacks(enforceCheck)
            handler.postDelayed(enforceCheck, 250)
            return
        }
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg.endsWith("packageinstaller")) {
            guardUninstall(event, pkg)
            guardInstall(event, pkg)
            return
        }
        if (ignored(pkg)) return

        // Başka bir uygulamaya (ana ekran dahil) geçildiyse oturum biter.
        // İzin penceresi gibi simgesi olmayan sistem ekranları oturumu bozmaz.
        val now = System.currentTimeMillis()
        val prev = lastReal
        if (isRealApp(pkg)) {
            // D-FON'un verdiği geçiş izni sadece hedef uygulama için: araya başka bir uygulama
            // girerse (ör. reklam) izin iptal olur, o uygulama izni "ödünç" alamaz
            val target = AppLock.passTarget(this)
            if (target != null && target != pkg && pkg != packageName) AppLock.clearPass(this)
            // Kilitli uygulama küçük ekranda oynuyorsa süresi saymaya devam eder
            if (pkg != session && !(session != null && pipBounds(session) != null)) endSession()
            lastReal = pkg
        }
        if (!AppLock.isLocked(this, pkg)) return
        if (session == pkg) {
            opened[pkg] = now
            resumeCount()   // sayaç bir yerde durmuş kaldıysa yeniden başlar (çalışıyorsa bir şey yapmaz)
            return
        }
        // D-FON'dan açılmış bir uygulamadan çıkıldıktan sonra 10 sn içinde AYNI uygulamaya geri dönmek serbest.
        // Başka bir uygulamadan gelen reklam/bağlantı (ör. oyun → Play Store, YouTube → Chrome) kilitli
        // uygulamayı asla açamaz: o uygulama da D-FON'dan açılmalı.
        val inSession = inGrace(pkg, now)
        if (AppLock.takePass(this, pkg) || inSession) {
            if (Guard.needPin(this, pkg)) {
                performGlobalAction(GLOBAL_ACTION_HOME)
                handler.postDelayed({ closePip(pkg) }, 900)
                say("⏱ ${appName(pkg)}: süre doldu. D-FON'dan şifreyle aç.")
                return
            }
            opened[pkg] = now
            if (Guard.limit(this, pkg) > 0 && Guard.remainingMs(this, pkg) <= 0) {
                performGlobalAction(GLOBAL_ACTION_HOME)
                say("⏳ ${appName(pkg)} için bugünkü süre doldu.")
                return
            }
            if (session != null && session != pkg) endSession()
            session = pkg
            resumeCount()
            return
        }
        block(pkg, prev)
    }

    private var blocking: String? = null
    private var blockedAt = 0L

    /**
     * Kilitli uygulamayı sessizce kapatır. Bir uygulamanın içinden (reklam, bağlantı) açıldıysa önce GERİ ile
     * o uygulamaya döner; hâlâ öndeyse ana ekrana gider.
     */
    private fun block(pkg: String, prev: String?) {
        val now = System.currentTimeMillis()
        val since = if (pkg == blocking) now - blockedAt else Long.MAX_VALUE
        if (since < 400) return   // aynı açılışın ikinci olayı: aşağıdaki kontroller yakalar
        blocking = pkg
        blockedAt = now
        // Reklam mağazayı art arda açmaya çalışıyorsa geri değil doğrudan ana ekran
        val fromApp = since > 3000 && prev != null && prev != pkg && !isHome(prev)
        performGlobalAction(if (fromApp) GLOBAL_ACTION_BACK else GLOBAL_ACTION_HOME)
        // Hâlâ öndeyse ya da hemen yeniden açıldıysa ana ekrana
        for (d in longArrayOf(700L, 1600L)) {
            handler.postDelayed({ if (stillBlocked(pkg)) performGlobalAction(GLOBAL_ACTION_HOME) }, d)
        }
        handler.postDelayed({ closePip(pkg) }, 900)
        // Sessiz engel: hiçbir yazı çıkmaz (kimse D-FON'a yönlendirilmez)
    }

    // ---------------- süre bekçisi ----------------

    private val WATCH_MS = 15_000L

    /**
     * Her 15 sn'de bir: sayaç durmuş kaldıysa yeniden başlatır, süre aşıldıysa kapatır, olayı kaçırılmış
     * (önde ya da küçük ekranda sayılmadan açık duran) kilitli uygulamayı yakalar. Ekran kapalıyken iş yapmaz.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            try { enforce() } catch (e: Exception) { Diag.log(this@AppLockService, "kilit", "Bekçi hatası: ${e.message}") }
            handler.postDelayed(this, WATCH_MS)
        }
    }

    private val enforceCheck = Runnable {
        try { enforce() } catch (ignored: Exception) {}
    }

    private fun interactive() = try {
        (getSystemService(POWER_SERVICE) as android.os.PowerManager).isInteractive
    } catch (e: Exception) { true }

    private fun keyguardLocked() = try {
        (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
    } catch (e: Exception) { false }

    private fun pipPackages(): List<String> = try {
        windows.filter { it.isInPictureInPictureMode }.mapNotNull { it.root?.packageName?.toString() }
    } catch (e: Exception) { emptyList() }

    /** Kararsız an (geçiş animasyonu) yüzünden yanlış iş yapmamak için aynı durum 0,6 sn sürmeli. */
    private var suspect: String? = null
    private var suspectAt = 0L

    private fun enforce() {
        if (!interactive() || keyguardLocked()) return
        val now = System.currentTimeMillis()
        // 1) Oturum var ama sayaç durmuşsa başlat; süre aşılmış ama kapanmamışsa kapat
        session?.let { s ->
            if (sessionStart == 0L) resumeCount()
            else {
                val used = now - sessionStart
                val daily = if (Guard.limit(this, s) > 0) Guard.remainingMs(this, s) - used else Long.MAX_VALUE
                val once = if (Guard.sessionMin(this, s) > 0) Guard.sessionRemainingMs(this, s) - used else Long.MAX_VALUE
                if (minOf(daily, once) <= 0) {
                    handler.removeCallbacks(limitHit)
                    onLimit()
                    return
                }
            }
        }
        // 2) Önde ya da küçük ekranda, sayılmadan açık duran kilitli uygulama
        val front = rootInActiveWindow?.packageName?.toString()
        val pips = pipPackages()
        val found = (listOfNotNull(front) + pips).firstOrNull { pkg ->
            pkg != session && pkg != packageName && !ignored(pkg) && AppLock.isLocked(this, pkg) && !AppLock.hasPass(this, pkg)
        }
        if (found == null) { suspect = null; return }
        if (suspect != found) {
            suspect = found
            suspectAt = now
            handler.removeCallbacks(enforceCheck)
            handler.postDelayed(enforceCheck, 700)
            return
        }
        if (now - suspectAt < 600) {
            handler.removeCallbacks(enforceCheck)
            handler.postDelayed(enforceCheck, 650 - (now - suspectAt))
            return
        }
        suspect = null
        val inPip = found in pips && found != front
        if (session == null && inGrace(found, suspectAt) && !Guard.needPin(this, found) &&
            !(Guard.limit(this, found) > 0 && Guard.remainingMs(this, found) <= 0)
        ) {
            // Az önce çıkılmış sayılmıştı ama aslında açık (ör. küçük ekrana geçti): saymaya devam
            session = found
            opened[found] = now
            resumeCount()
            Diag.log(this, "kilit", "Oturum sürdürüldü: $found")
        } else if (inPip) {
            closePip(found)
            Diag.log(this, "kilit", "Sayılmayan küçük ekran kapatıldı: $found")
        } else {
            block(found, lastReal)
            Diag.log(this, "kilit", "Sayılmadan açık kalan uygulama kapatıldı: $found")
        }
    }

    // ---------------- süre dolunca tamamen kapat ----------------

    /** Son uygulamalar ekranını açıp uygulamanın kartını kapatır; bulamazsa dokunmadan ana ekrana döner. */
    private fun removeFromRecents(pkg: String) {
        // Bu arada çocuk başka bir uygulamaya geçtiyse (ör. ana ekranda değilse) karışma
        val front = rootInActiveWindow?.packageName?.toString()
        if (front != null && !isHome(front) && front != "com.android.systemui") {
            killInBackground(pkg)
            return
        }
        if (!performGlobalAction(GLOBAL_ACTION_RECENTS)) return
        handler.postDelayed({ dismissCard(pkg, appName(pkg), 0) }, 1000)
    }

    private fun dismissCard(pkg: String, label: String, tries: Int) {
        val root = rootInActiveWindow
        val rp = root?.packageName?.toString()
        if (root == null || rp == null || !(isHome(rp) || rp == "com.android.systemui")) {
            if (tries < 2) handler.postDelayed({ dismissCard(pkg, label, tries + 1) }, 500)
            return
        }
        val lower = label.lowercase(java.util.Locale("tr"))
        val cands = ArrayList<AccessibilityNodeInfo>()
        walk(root, 0) { n ->
            val t = (n.contentDescription ?: n.text)?.toString()?.lowercase(java.util.Locale("tr")) ?: return@walk
            if (t == lower || t.startsWith("$lower,") || t.startsWith("$lower ") || t.startsWith("$lower.")) cands.add(n)
        }
        if (cands.isEmpty()) {
            Diag.log(this, "kilit", "Son uygulamalarda kart bulunamadı: $pkg")
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        // 1) Kartın kendi "Kapat" eylemi (Android'in son uygulamalar ekranında var)
        val closeWords = listOf("kapat", "close", "kaldır", "dismiss", "remove")
        var done = false
        for (n in cands) {
            var node: AccessibilityNodeInfo? = n
            var depth = 0
            while (node != null && depth < 4 && !done) {
                val act = node.actionList.firstOrNull { a ->
                    val l = a.label?.toString()?.lowercase(java.util.Locale("tr")) ?: ""
                    closeWords.any { l.contains(it) } ||
                        (depth <= 1 && a.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id)
                }
                if (act != null) done = node.performAction(act.id)
                node = node.parent
                depth++
            }
            if (done) break
        }
        // 2) Olmazsa kartı yukarı kaydır
        if (!done) {
            val r = Rect()
            val big = cands.maxByOrNull { val b = Rect(); it.getBoundsInScreen(b); b.height() }!!
            big.getBoundsInScreen(r)
            val h = resources.displayMetrics.heightPixels.toFloat()
            val x = r.exactCenterX()
            // Küçük bir başlıksa kart onun altındadır
            val y = if (r.height() > h * 0.25f) r.exactCenterY() else (r.bottom + h * 0.22f).coerceAtMost(h * 0.8f)
            val path = Path().apply { moveTo(x, y); lineTo(x, h * 0.05f) }
            dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 250)).build(), null, null)
        }
        Diag.log(this, "kilit", "Son uygulamalardan kaldırıldı: $pkg")
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 800)
    }

    /** Arka plandaki işlemini durdurur (müzik/video arkada çalmaya devam etmesin). */
    private fun killInBackground(pkg: String) {
        try {
            (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).killBackgroundProcesses(pkg)
        } catch (ignored: Exception) {}
    }

    /** Çıkıldıktan sonra 10 sn içinde aynı uygulamaya dönüş payı (mağazalarda yok). */
    private fun inGrace(pkg: String, now: Long) =
        !Protect.noGrace(pkg) && opened[pkg]?.let { now - it < GRACE_MS } == true

    /** Kilitli uygulama izinsiz olarak hâlâ önde mi? */
    private fun stillBlocked(pkg: String): Boolean {
        if (rootInActiveWindow?.packageName?.toString() != pkg) return false
        val now = System.currentTimeMillis()
        return session != pkg && !inGrace(pkg, now) && !AppLock.hasPass(this, pkg)
    }

    private val storeCheck = Runnable {
        val pkg = rootInActiveWindow?.packageName?.toString()
        if (pkg != null && pkg in Protect.STORE_PKGS && AppLock.isLocked(this, pkg) && stillBlocked(pkg)) {
            block(pkg, lastReal)
        }
    }

    // ---------------- reklamdan indirme: yükleme penceresi ----------------

    private val INSTALL_WORDS = listOf(
        "yüklemek istiyor", "güncellemek istiyor", "yüklensin mi", "bilinmeyen uygulama", "bu kaynaktan",
        "want to install", "want to update", "install this app", "update this app", "unknown apps",
    )

    /**
     * İzin yokken bir APK'nın "Yükle" penceresi açılırsa (reklamdan inen dosya) sessizce kapatır.
     * D-FON'un kendi güncellemesine dokunmaz.
     */
    private fun guardInstall(event: AccessibilityEvent, pkg: String) {
        if (!Protect.adBlockOn(this) || Protect.installAllowed(this)) return
        // Pencerenin yazıları (uygulamanın adı dahil) biraz geç yüklenir: D-FON'un kendi
        // güncellemesi olmadığından emin olmak için kısa bekleyip bakar
        handler.postDelayed({ recheckInstall(pkg) }, 350)
        handler.postDelayed({ recheckInstall(pkg) }, 900)
    }

    private fun recheckInstall(pkg: String) {
        if (!Protect.adBlockOn(this) || Protect.installAllowed(this)) return
        val t = windowText(pkg)
        if (mentionsUs(t) || !installPrompt(t)) return
        performGlobalAction(GLOBAL_ACTION_BACK)
        handler.postDelayed({
            if (rootInActiveWindow?.packageName?.toString()?.endsWith("packageinstaller") == true) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }, 600)
        Diag.log(this, "kilit", "İzinsiz yükleme penceresi kapatıldı")
    }

    private fun mentionsUs(text: String) =
        text.lowercase(java.util.Locale("tr")).contains(getString(R.string.app_name).lowercase(java.util.Locale("tr")))

    private fun installPrompt(text: String): Boolean {
        val t = text.lowercase(java.util.Locale("tr"))
        return INSTALL_WORDS.any { t.contains(it) }
    }

    // ---------------- silme koruması ----------------

    /** "D-FON'u kaldır" penceresi şifresiz açılırsa kapatır (güncelleme/yükleme pencerelerine dokunmaz). */
    private fun guardUninstall(event: AccessibilityEvent, pkg: String) {
        if (!Protect.guardOn(this) || Protect.uninstallAllowed(this)) return
        if (uninstallingUs(event.text.joinToString(" ")) || uninstallingUs(windowText(pkg))) { stopUninstall(); return }
        // Pencerenin yazıları bazen biraz geç gelir
        handler.postDelayed({
            if (!Protect.uninstallAllowed(this) && uninstallingUs(windowText(pkg))) stopUninstall()
        }, 350)
    }

    private fun windowText(pkg: String): String {
        val root = rootInActiveWindow ?: return ""
        if (root.packageName?.toString() != pkg) return ""
        val sb = StringBuilder()
        walk(root, 0) { n -> label(n)?.let { sb.append(it).append(' ') } }
        return sb.toString()
    }

    private fun uninstallingUs(text: String): Boolean {
        val t = text.lowercase(java.util.Locale("tr"))
        if (!t.contains(getString(R.string.app_name).lowercase(java.util.Locale("tr")))) return false
        return t.contains("kaldır") || t.contains("kaldir") || t.contains("uninstall") || t.contains("silin")
    }

    private fun stopUninstall() {
        val now = System.currentTimeMillis()
        if (now - lastUninstallBlock < 1500) return
        lastUninstallBlock = now
        performGlobalAction(GLOBAL_ACTION_BACK)
        handler.postDelayed({
            if (rootInActiveWindow?.packageName?.toString()?.endsWith("packageinstaller") == true) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }, 600)
        say("🛡 D-FON silinemez. Kaldırmak için D-FON → 🛡 Silme koruması → \"D-FON'u kaldır\" (şifreyle).")
    }

    private var lastUninstallBlock = 0L

    private val realCache = HashMap<String, Boolean>()
    private var imePkgs: Set<String> = emptySet()
    private var imeAt = 0L

    private fun isRealApp(pkg: String): Boolean = realCache.getOrPut(pkg) {
        packageManager.getLaunchIntentForPackage(pkg) != null || isHome(pkg)
    }

    private fun isHome(pkg: String): Boolean {
        val i = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME)
        return packageManager.queryIntentActivities(i, 0).any { it.activityInfo.packageName == pkg }
    }

    /** Klavye, bildirim perdesi, sistem pencereleri ve D-FON'un kendisi oturumu bozmasın. */
    private fun ignored(pkg: String): Boolean {
        if (pkg == "android" || pkg == "com.android.systemui") return true
        val now = System.currentTimeMillis()
        if (now - imeAt > 60_000) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imePkgs = imm.enabledInputMethodList.map { it.packageName }.toSet()
            imeAt = now
        }
        return pkg in imePkgs
    }

    override fun onInterrupt() {}
}
