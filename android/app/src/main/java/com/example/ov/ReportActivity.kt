package com.example.ov

import android.graphics.Typeface
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.io.RandomAccessFile

// 進度條的位置：0 ～ 1000（比 0 ～ 100 更順）
fun permille(done: Double, total: Double): Int =
    if (total > 0) (done * 1000 / total).toInt().coerceIn(0, 1000) else 0

// 進度文字，例如：
// 正在分析  45%
// 120 / 260 MB · 35.2 MB/秒 · 約剩 4 秒
fun progressText(title: String, done: Double, total: Double, startMs: Long): String {
    val mb = 1024.0 * 1024.0
    val sec = (System.currentTimeMillis() - startMs) / 1000.0
    val speed = if (sec > 0.3) done / mb / sec else 0.0
    val sb = StringBuilder()
    if (total > 0) {
        val pct = (done * 100 / total).toInt().coerceIn(0, 100)
        sb.append("$title  $pct%\n")
        sb.append(String.format("%.0f / %.0f MB", done / mb, total / mb))
    } else {
        sb.append("$title\n")
        sb.append(String.format("%.0f MB", done / mb))
    }
    if (speed > 0) sb.append(String.format(" · %.1f MB/秒", speed))
    if (total > 0 && speed > 0 && sec >= 1 && done < total) {
        val left = ((total - done) / mb / speed).toInt() + 1
        sb.append(" · 約剩 $left 秒")
    }
    return sb.toString()
}

// 原始資料：遮掉常見的個人資料（Email、MAC、IMEI、SIM 卡號、手機號碼、座標、Wi-Fi 名稱、帳號）
// 用 by lazy：真的要遮資料時才建立，不會拖累其他畫面
// 注意：Android 的正規表示式裡 [ 後面不能直接接 :，要寫成 \\:
private val maskRules by lazy { listOf(
    Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") to "***@***",
    Regex("(?<![0-9A-Fa-f\\:])([0-9A-Fa-f]{2}[\\:\\-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f\\:])") to "XX:XX:XX:XX:XX:XX",
    Regex("(?<![\\d.])89\\d{17,18}(?![\\d.])") to "(SIM 卡號)",
    Regex("(?<![\\d.])\\d{15}(?![\\d.])") to "(序號)",
    Regex("(?<!\\d)(\\+?886|0)9\\d{2}[- ]?\\d{3}[- ]?\\d{3}(?!\\d)") to "(電話號碼)",
    Regex("\\+\\d{10,14}(?!\\d)") to "(電話號碼)",
    Regex("-?\\d{1,3}\\.\\d{4,}\\s*,\\s*-?\\d{1,3}\\.\\d{4,}") to "(座標)",
    Regex("((?:B?SSID|ssid|wifiNetworkKey|networkName|mSsid)[\\:=] ?)\"[^\"]*\"") to "$1\"***\"",
    Regex("(name=)[^,}\\]]*(, type=)") to "$1***$2"
) }

// words：C 程式從報告裡找到的 Wi-Fi 名稱、裝置名稱（常含人名、地址），整個換成 ***
fun maskPrivate(text: String, words: List<String>): String {
    var t = text
    for (w in words) t = t.replace(w, "***")
    for ((re, rep) in maskRules) t = re.replace(t, rep)
    return t
}

/* 結果畫面：呼叫 C 程式分析，可以選一般模式或專業模式 */
class ReportActivity : AppCompatActivity() {

    private lateinit var box: LinearLayout     // 整頁的內容
    private lateinit var scroll: ScrollView
    private lateinit var tabBar: com.google.android.material.tabs.TabLayout
    private lateinit var out: File             // C 程式把結果寫在這個資料夾
    private var screen = 0                     // 0 結果頁、1 原始資料清單、2 某個區段的原文
    private var mainY = 0                      // 回到結果頁時捲回原本的位置

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this, "分析畫面")
        val pad = dp(16)

        box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(pad, pad, pad, pad)
        scroll = ScrollView(this)
        scroll.addView(box)
        tabBar = com.google.android.material.tabs.TabLayout(this)
        tabBar.tabMode = com.google.android.material.tabs.TabLayout.MODE_SCROLLABLE
        tabBar.visibility = View.GONE
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.fitsSystemWindows = true
        root.addView(tabBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        title = "檢測結果"

        // 返回鍵：在原文就回清單，在清單就回結果頁，在結果頁就離開
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (screen) {
                    2 -> showRawList()
                    1 -> { buildAll(); scroll.post { scroll.scrollTo(0, mainY) } }
                    else -> finish()
                }
            }
        })

        out = File(cacheDir, "out")
        if (mode == 0) mode = prefs().getInt("mode", 0)      // 上次選的模式，選過就不再問
        // 主畫面按「看上次的結果」：直接用上次分析好的檔案，不用重新分析
        if (intent.getBooleanExtra("reopen", false) && File(out, "menu.txt").exists()) done = true
        if (done) { if (mode == 0) askMode() else buildAll(); return }   // 已經分析過了（例如畫面重建）

        val msg = TextView(this)
        msg.textSize = 16f
        msg.text = "正在準備..."
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        bar.max = 1000
        box.addView(bar)
        box.addView(msg)

        // 每 0.2 秒問 C 程式讀到哪裡了
        val start = System.currentTimeMillis()
        val ticker = object : Runnable {
            override fun run() {
                val read = doneBytes()
                val total = totalBytes()
                bar.progress = permille(read, total)
                msg.text = when {
                    total <= 0 -> "正在準備..."
                    read >= total -> "正在分析  100%\n正在整理結果..."
                    else -> progressText("正在分析", read, total, start)
                }
                scroll.postDelayed(this, 200)
            }
        }
        scroll.post(ticker)

        val path = intent.getStringExtra("path") ?: ""
        // C 程式用比較多記憶體，給它一個大一點的空間（64 MB）來跑
        Thread(null, {
            out.deleteRecursively()
            out.mkdirs()
            DataSync.prepare(applicationContext)     // 規格資料庫放到 C 程式找得到的地方
            val ok = analyze(path, out.path) == 1
            done = ok
            runOnUiThread {
                scroll.removeCallbacks(ticker)
                if (!isDestroyed) {
                    if (!ok) msg.text = "分析失敗\n\n" + read("log.txt")
                    else afterAnalyze()
                }
            }
        }, "analyze", 64L * 1024 * 1024).start()
    }

    private fun prefs() = getSharedPreferences("settings", MODE_PRIVATE)
    private fun saveMode() = prefs().edit().putInt("mode", mode).apply()

    // 分析完：先檢查是不是完整報告，再看要不要問模式
    private fun afterAnalyze() {
        val next = { if (mode == 0) askMode() else buildAll() }
        if (!File(out, "notreport.txt").exists()) { next(); return }
        AlertDialog.Builder(this)
            .setTitle("這好像不是完整的錯誤報告")
            .setMessage("這個檔案裡幾乎沒有手機的資料，結果會大多顯示「未記錄」。\n\n" +
                "請選手機產生的錯誤報告壓縮檔（檔名 bugreport-…zip），" +
                "或壓縮檔裡「最大的那個」bugreport-….txt。\n\n" +
                "常見選錯：dumpstate_log.txt、main_entry.txt、version.txt 都只是附帶的小檔案。")
            .setPositiveButton("回去重選") { _, _ -> finish() }
            .setNegativeButton("還是看結果") { _, _ -> next() }
            .setCancelable(false)
            .show()
    }

    // 分析完先問要用哪一種模式（第一次才問，之後記住）
    private fun askMode() {
        AlertDialog.Builder(this)
            .setTitle("要用哪一種模式看？")
            .setItems(arrayOf(
                "一般模式\n常用的分類，簡單好懂",
                "專業模式\n全部分類、專業數據、白話說明，還可以看原始資料"
            )) { _, which ->
                mode = which + 1
                saveMode()
                buildAll()
            }
            .setCancelable(false)
            .show()
    }

    private fun read(name: String): String {
        val f = File(out, name)
        return if (f.exists()) f.readText().trim() else ""
    }

    // ================= 結果頁：上方分頁（像 DevCheck），每頁是一張張卡片 =================

    // 分頁 → 裡面放哪些分類（名稱對應 C 程式 menu.txt）；沒列到的分類放進「專業」
    private val tabDefs = listOf(
        "總覽" to listOf(),
        "硬體" to listOf("處理器與螢幕", "零件與規格", "官方規格", "記憶體", "儲存空間"),
        "系統" to listOf("系統", "安全檢查", "設定狀態"),
        "電池" to listOf("電池", "電池查證", "充電紀錄", "耗電分析", "溫度"),
        "網路" to listOf("網路", "藍牙", "定位 (GPS)"),
        "App" to listOf("應用程式", "使用時間", "權限使用", "通知與相機"),
        "感測器" to listOf("感測器", "音訊與震動"),
        "穩定性" to listOf("穩定性", "錯誤訊息", "歷史紀錄", "背景凍結"),
        "專業" to listOf("效能", "進階數據", "原始資料")
    )

    private class Cat(val name: String, val state: String, val page: Int, val pro: Boolean)
    private val cats = ArrayList<Cat>()
    private val tabs = ArrayList<Pair<String, List<Cat>>>()     // 目前模式下看得到的分頁
    private val cardOf = HashMap<String, View>()                // 分類名稱 → 卡片（跳過去用）

    private fun attrColor(id: Int): Int {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(id, tv, true)
        return if (tv.resourceId != 0) getColor(tv.resourceId) else tv.data
    }
    private val grey by lazy { attrColor(android.R.attr.textColorSecondary) }
    private val RED = 0xFFD93025.toInt()
    private val GREEN = 0xFF188038.toInt()

    private fun loadCats() {
        cats.clear()
        read("menu.txt").lines().filter { it.isNotBlank() }.forEachIndexed { i, line ->
            val f = line.split("\t")
            cats.add(Cat(f[0], f.getOrElse(1) { "" }, i + 1, f.getOrElse(2) { "1" } == "2"))
        }
        tabs.clear()
        val used = HashSet<String>()
        for ((tab, names) in tabDefs) {
            val list = ArrayList<Cat>()
            for (n in names) cats.find { it.name == n }?.let { used.add(n); if (!it.pro || mode == 2) list.add(it) }
            if (tab == "專業") for (c in cats) if (c.name !in used && c.name != "總覽" && (!c.pro || mode == 2)) list.add(c)
            if (tab == "總覽" || list.isNotEmpty()) tabs.add(Pair(tab, list))
        }
    }

    private fun buildAll() {
        screen = 0
        pageCache.clear(); cardCache.clear()
        title = read("head.txt").lines().firstOrNull()?.ifBlank { null } ?: "檢測結果"
        loadCats()
        tabBar.visibility = View.VISIBLE
        tabBar.clearOnTabSelectedListeners()
        tabBar.removeAllTabs()
        for ((name, list) in tabs) {
            val warn = list.any { it.state.contains("注意") }
            tabBar.addTab(tabBar.newTab().setText(if (warn) "$name ●" else name))
        }
        if (curTab >= tabs.size) curTab = 0
        tabBar.getTabAt(curTab)?.select()
        tabBar.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: com.google.android.material.tabs.TabLayout.Tab) { curTab = t.position; showTab(curTab, null) }
            override fun onTabUnselected(t: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(t: com.google.android.material.tabs.TabLayout.Tab) { scroll.smoothScrollTo(0, 0) }
        })
        showTab(curTab, null)
        invalidateOptionsMenu()
    }

    // 顯示某個分頁；jump 不是 null 就捲到那個分類的卡片
    // 每個分頁只建立一次，之後切回來直接用（App 分頁有幾百行，每次重建會卡）
    private val pageCache = HashMap<Int, LinearLayout>()
    private val cardCache = HashMap<Int, HashMap<String, View>>()

    private fun showTab(i: Int, jump: String?) {
        val holder = box
        val page: LinearLayout = pageCache[i] ?: run {
            val pg = LinearLayout(this)
            pg.orientation = LinearLayout.VERTICAL
            box = pg                       // 下面的建立函式都是往 box 加東西，先暫時換成這一頁
            cardOf.clear()
            try {
                val (name, list) = tabs[i]
                if (name == "總覽") buildDashboard()
                else for (c in list) box.addView(categoryCard(c))
            } finally { box = holder }
            pageCache[i] = pg
            cardCache[i] = HashMap(cardOf)
            pg
        }
        holder.removeAllViews()
        (page.parent as? android.view.ViewGroup)?.removeView(page)
        holder.addView(page)
        val cards = cardCache[i] ?: HashMap()
        scroll.post {
            val v = if (jump != null) cards[jump] else null
            scroll.scrollTo(0, if (v != null) maxOf(0, page.top + v.top - dp(8)) else 0)
        }
        if (slideDir != 0) {              // 滑過來的：內容從旁邊滑進來
            holder.translationX = slideDir * dp(60).toFloat()
            holder.alpha = 0.3f
            holder.animate().translationX(0f).alpha(1f).setDuration(180).start()
            slideDir = 0
        }
    }

    // 左右滑動換分頁：往左滑 → 下一頁，往右滑 → 上一頁
    private var downX = 0f
    private var downY = 0f
    private var swipeOk = false
    private var slideDir = 0

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (screen == 0 && tabs.isNotEmpty()) {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    val loc = IntArray(2)
                    tabBar.getLocationOnScreen(loc)
                    swipeOk = ev.rawY > loc[1] + tabBar.height      // 在分頁列上滑是捲動分頁列，不算
                }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> swipeOk = false   // 兩指（例如縮放）不算
                android.view.MotionEvent.ACTION_UP -> {
                    // 只看方向：手指往左或往右移動一點點（40dp，大約 0.6 公分）就換頁
                    // 為了上下捲動時不會一直誤換頁，左右移動要比上下移動的一半還多（斜 60 度以內都算）
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (swipeOk && Math.abs(dx) >= dp(40) && Math.abs(dx) >= Math.abs(dy) * 0.6f) {
                        val next = if (dx < 0) curTab + 1 else curTab - 1
                        if (next in tabs.indices) {
                            slideDir = if (dx < 0) 1 else -1
                            tabBar.getTabAt(next)?.select()        // 會呼叫 showTab
                        }
                    }
                    swipeOk = false
                }
                android.view.MotionEvent.ACTION_CANCEL -> swipeOk = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun jumpTo(catName: String) {
        val t = tabs.indexOfFirst { (_, l) -> l.any { it.name == catName } }
        if (t < 0) {
            val inPro = cats.any { it.name == catName && it.pro }
            android.widget.Toast.makeText(this,
                if (inPro) "「$catName」在專業模式才看得到，右上角 ⋮ 可以切換" else "這一項沒有詳細內容",
                android.widget.Toast.LENGTH_LONG).show()
            return
        }
        curTab = t
        tabBar.getTabAt(t)?.select()      // 會觸發 showTab
        showTab(t, catName)
    }

    // 一張卡片
    private fun card(): LinearLayout {
        val cv = com.google.android.material.card.MaterialCardView(this)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(12)
        cv.layoutParams = lp
        cv.radius = dp(14).toFloat()
        cv.cardElevation = dp(1).toFloat()
        cv.useCompatPadding = false
        val inner = LinearLayout(this)
        inner.orientation = LinearLayout.VERTICAL
        inner.setPadding(dp(16), dp(14), dp(16), dp(14))
        cv.addView(inner)
        cv.tag = inner
        return inner
    }
    private fun LinearLayout.cardView(): View = this.parent as View

    private fun tv(text: CharSequence, size: Float, color: Int? = null, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        if (color != null) t.setTextColor(color)
        if (bold) t.setTypeface(null, Typeface.BOLD)
        t.setTextIsSelectable(false)
        return t
    }

    private fun stateColor(s: String): Int? = when {
        s.contains("注意") -> RED
        s.contains("正常") -> GREEN
        else -> null
    }

    // 把「[注意]」「[正常]」換成符號並上色
    private fun colorize(s: String): CharSequence {
        val t = s.replace("[注意]", "⚠ 注意").replace("[正常]", "✓ 正常")
        val sb = SpannableStringBuilder(t)
        for ((word, col) in listOf("⚠ 注意" to RED, "✓ 正常" to GREEN)) {
            var k = t.indexOf(word)
            while (k >= 0) {
                sb.setSpan(ForegroundColorSpan(col), k, k + word.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                k = t.indexOf(word, k + 1)
            }
        }
        return sb
    }

    private val rowRe = Regex("^ (\\S.{0,14}?)\\s{2,}(\\S.*)$")
    private val specRe = Regex("^ ([^ ：]{1,8})：(.+)$")
    private val subRe = Regex("^\\s*-{2,}\\s*(.+?)\\s*-{2,}\\s*$")

    // 報告裡只有套件名稱（例如 com.antutu.ABenchMark）的 App：如果這支手機也有裝，就向系統查中文名稱
    private val labelCache = HashMap<String, String?>()
    private val bareRe = Regex("(?<![\\w.(/])([a-z][a-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+)(?![\\w.)/])")
    private fun appLabel(pkg: String): String? = labelCache.getOrPut(pkg) {
        try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            val l = packageManager.getApplicationLabel(ai).toString().trim()
            if (l.isEmpty() || l == pkg) null else l
        } catch (e: Exception) { null }
    }
    private fun labelize(t: String): String =
        if (!t.contains('.')) t else bareRe.replace(t) { m -> appLabel(m.value)?.let { "$it (${m.value})" } ?: m.value }

    // 一行「標籤　值」
    private fun row(parent: LinearLayout, label: String, value: String) {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.setPadding(0, dp(5), 0, dp(5))
        val l = tv(label, 14f, grey)
        l.layoutParams = LinearLayout.LayoutParams(dp(104), LinearLayout.LayoutParams.WRAP_CONTENT)
        val v = tv(colorize(labelize(value)), 14.5f)
        v.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        v.setTextIsSelectable(true)
        r.addView(l); r.addView(v)
        parent.addView(r)
    }

    // 分類卡片：把 C 程式的文字頁轉成一行行的「標籤／值」
    private fun categoryCard(c: Cat): View {
        val inner = card()
        cardOf[c.name] = inner.cardView()
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        val title = tv(c.name, 18f, bold = true)
        title.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        head.addView(title)
        if (c.state.isNotEmpty()) {
            val st = tv(c.state.replace("[", "").replace("]", ""), 13f, stateColor(c.state) ?: grey, bold = true)
            head.addView(st)
        }
        inner.addView(head)

        val lines = read("p${c.page}.txt").lines()
        val rest = if (lines.isNotEmpty() && lines[0].contains("====")) lines.drop(1) else lines
        var lastBlank = true
        for (raw in rest) {
            val line = raw.trimEnd()
            if (line.isBlank()) { lastBlank = true; continue }
            val trimmed = line.trimStart()
            val indent = line.length - trimmed.length
            when {
                trimmed.startsWith("※") -> {
                    if (mode != 2) continue
                    val n = tv("ⓘ " + trimmed.removePrefix("※").trim(), 12.5f, grey)
                    n.setPadding(0, dp(3), 0, dp(3))
                    inner.addView(n)
                }
                subRe.matches(line) -> {
                    val t = tv(subRe.find(line)!!.groupValues[1], 15f, attrColor(androidx.appcompat.R.attr.colorPrimary), bold = true)
                    t.setPadding(0, dp(14), 0, dp(4))
                    inner.addView(t)
                }
                indent == 1 && specRe.matches(line) -> {
                    val m = specRe.find(line)!!
                    row(inner, m.groupValues[1], m.groupValues[2])
                }
                indent == 1 && rowRe.matches(line) -> {
                    val m = rowRe.find(line)!!
                    row(inner, m.groupValues[1].trim(), m.groupValues[2].trim())
                }
                indent >= 6 -> {      // 接在上一行後面的補充（例如鏡頭規格、說明）
                    val t = tv(colorize(labelize(trimmed)), 13.5f, grey)
                    t.setPadding(dp(104), 0, 0, dp(3))
                    t.setTextIsSelectable(true)
                    inner.addView(t)
                }
                else -> {
                    val t = tv(colorize(labelize(trimmed)), 14f)
                    t.setPadding(if (indent >= 2) dp(4) else 0, dp(if (lastBlank) 6 else 3), 0, dp(3))
                    t.setTextIsSelectable(true)
                    inner.addView(t)
                }
            }
            lastBlank = false
        }
        if (c.name == "電池查證") addChargeLimit(inner)
        if (c.name == "原始資料") {
            val open = Button(this)
            open.isAllCaps = false
            open.text = "打開原始資料清單"
            open.setOnClickListener { mainY = scroll.scrollY; showRawList() }
            inner.addView(open)
        }
        return inner.cardView()
    }

    // ---------- 電池查證：依充電上限微調健康度 ----------
    // 很少充到 100% 的電池，電量計晶片比較少機會「學」到真正的滿電容量，學到的數字容易偏低
    // 所以充電上限越低，實際健康度可能比量到的再高一點（大約每少充 10% 往上調 3%）

    private fun detectChargeLimit(): Int? {
        val c = cats.find { it.name == "充電紀錄" } ?: return null
        val ends = Regex("→ (\\d+)%").findAll(read("p${c.page}.txt")).map { it.groupValues[1].toInt() }.toList()
        if (ends.size < 2) return null
        val max = ends.maxOrNull() ?: return null
        return if (max in 75..98) max else null
    }

    private fun chargeLimit(): Int {
        val saved = prefs().getInt("chargeLimit", 0)
        return if (saved > 0) saved else detectChargeLimit() ?: 100
    }

    private fun adjustedHealth(base: Int, limit: Int): String {
        if (limit >= 100) return "約 $base%（常常充滿，晶片學到的容量比較準，不用調整）"
        val up = Math.round((100 - limit) * 0.3).toInt()
        val hi = minOf(100, base + up)
        return "約 $base% ～ $hi%（平常只充到 $limit%，晶片學到的容量可能偏低，實際可能再高一點）"
    }

    private fun addChargeLimit(inner: LinearLayout) {
        val c = cats.find { it.name == "電池查證" } ?: return
        val base = Regex("實際健康度\\s+約 (\\d+)%").find(read("p${c.page}.txt"))?.groupValues?.get(1)?.toIntOrNull() ?: return
        val detected = detectChargeLimit()

        val head = tv("依充電上限微調", 15f, attrColor(androidx.appcompat.R.attr.colorPrimary), bold = true)
        head.setPadding(0, dp(14), 0, dp(4))
        inner.addView(head)
        inner.addView(tv("你平常把電池充到幾 %？" + (if (detected != null) "（從充電紀錄看起來大約是 $detected%）" else ""), 13.5f, grey))

        val result = tv("", 15f, bold = true)
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(8), 0, dp(8))
        val chips = ArrayList<TextView>()
        fun refresh() {
            val cur = chargeLimit()
            for (ch in chips) {
                val on = ch.tag == cur
                ch.setTextColor(if (on) 0xFFFFFFFF.toInt() else attrColor(android.R.attr.textColorPrimary))
                ch.background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    if (on) setColor(attrColor(androidx.appcompat.R.attr.colorPrimary)) else setStroke(dp(1), grey)
                }
            }
            result.text = "調整後健康度　" + adjustedHealth(base, cur)
        }
        for (v in listOf(80, 85, 90, 95, 100)) {
            val ch = tv("$v%", 14f)
            ch.tag = v
            ch.gravity = android.view.Gravity.CENTER
            ch.setPadding(dp(4), dp(6), dp(4), dp(6))
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.rightMargin = dp(6)
            ch.layoutParams = lp
            ch.setOnClickListener { prefs().edit().putInt("chargeLimit", v).apply(); refresh() }
            chips.add(ch)
            row.addView(ch)
        }
        inner.addView(row)
        inner.addView(result)
        if (mode == 2) inner.addView(tv("ⓘ 電量計晶片是在每次充電的過程中慢慢「學」出電池真正能裝多少電；很少充滿的話，它學到的數字容易偏低。這裡大約每少充 10% 往上調 3%，只是估計。", 12.5f, grey).also { it.setPadding(0, dp(6), 0, 0) })
        refresh()
    }

    // 從某一頁找「標籤  值」的值
    private fun pick(catName: String, label: String): String? {
        val c = cats.find { it.name == catName } ?: return null
        for (line in read("p${c.page}.txt").lines()) {
            val t = line.trim()
            if (t.startsWith(label)) {
                val v = t.removePrefix(label).trim()
                if (v.isNotEmpty() && line.startsWith(" " + label)) return v
            }
        }
        return null
    }

    // 總覽：手機名稱、幾個大數字、要注意的事
    private fun buildDashboard() {
        val head = read("head.txt").lines()
        val top = card()
        top.addView(tv(head.getOrElse(0) { "" }, 22f, bold = true))
        top.addView(tv(head.drop(1).joinToString("  ·  "), 13.5f, grey))
        pick("處理器與螢幕", "處理器")?.let { top.addView(tv(it, 14f).also { v -> v.setPadding(0, dp(8), 0, 0) }) }
        box.addView(top.cardView())

        // 大數字：兩個一排
        val tiles = ArrayList<Triple<String, String, String?>>()   // 標題、數字、分類（點了跳過去）
        pick("電池", "健康度")?.let { tiles.add(Triple("電池健康度", it.substringBefore(" ").trim(), "電池")) }
        pick("電池查證", "實際健康度")?.let { tiles.add(Triple("電池實際健康", it.substringBefore("[").trim(), "電池查證")) }
        pick("電池", "充放電次數")?.let { tiles.add(Triple("充放電次數", it.substringBefore("[").trim(), "電池")) }
        pick("儲存空間", "剩餘空間")?.let { tiles.add(Triple("儲存剩餘", it, "儲存空間")) }
        pick("記憶體", "總量")?.let { tiles.add(Triple("記憶體", it.substringBefore("(").trim(), "記憶體")) }
        pick("溫度", "處理器")?.let { tiles.add(Triple("處理器溫度", it, "溫度")) }
        pick("穩定性", "App 閃退")?.let { tiles.add(Triple("App 閃退", it.substringBefore("[").trim(), "穩定性")) }
        var rowLay: LinearLayout? = null
        tiles.forEachIndexed { k, (label, value, cat) ->
            if (k % 2 == 0) {
                rowLay = LinearLayout(this)
                rowLay!!.orientation = LinearLayout.HORIZONTAL
                box.addView(rowLay)
            }
            val inner = card()
            inner.addView(tv(label, 13f, grey))
            inner.addView(tv(colorize(value), 20f, bold = true))
            val cv = inner.cardView()
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.bottomMargin = dp(12)
            if (k % 2 == 0) lp.rightMargin = dp(6) else lp.leftMargin = dp(6)
            cv.layoutParams = lp
            if (cat != null) cv.setOnClickListener { jumpTo(cat) }
            rowLay!!.addView(cv)
        }
        if (tiles.size % 2 == 1) {
            val filler = View(this)
            filler.layoutParams = LinearLayout.LayoutParams(0, 1, 1f).also { it.leftMargin = dp(6) }
            rowLay?.addView(filler)
        }

        // 要注意的事（來自總覽頁的 [注意] 行）
        val warns = cats.find { it.name == "總覽" }?.let { c ->
            read("p${c.page}.txt").lines().filter { it.contains("[注意]") }
        } ?: emptyList()
        val w = card()
        if (warns.isEmpty()) {
            w.addView(tv("✓ 全部正常", 18f, GREEN, bold = true))
        } else {
            w.addView(tv("⚠ 要注意的 ${warns.size} 件事", 18f, RED, bold = true))
            for (line in warns) {
                val t = line.replace("[注意]", "").trim()
                val cat = t.split(Regex("\\s{2,}|\\s+")).firstOrNull() ?: ""
                val detail = t.removePrefix(cat).trim()
                val item = tv("• $cat：$detail", 15f)
                item.setPadding(0, dp(10), 0, 0)
                item.setOnClickListener { jumpTo(cat) }
                w.addView(item)
            }
            w.addView(tv("點一下可以跳到那個分類看詳細", 12f, grey).also { it.setPadding(0, dp(8), 0, 0) })
        }
        box.addView(w.cardView())

        // 資料庫還沒收錄的型號：只提示一行，回報在右上角 ⋮
        val unknownN = read("unknown.txt").lines().count { it.isNotBlank() }
        if (unknownN > 0) box.addView(tv("有 $unknownN 個型號資料庫還沒收錄，可以從右上角 ⋮ →「回報新型號給資料庫」幫忙補資料", 12.5f, grey).also { it.setPadding(0, 0, 0, dp(8)) })

        // 不是三星、小米、OPPO、vivo 的手機：提示可以回報硬體線索
        val maker = read("hints.txt").lines().firstOrNull()?.substringAfter('\t')?.lowercase() ?: ""
        val known = listOf("samsung", "xiaomi", "redmi", "poco", "oppo", "oneplus", "realme", "vivo", "iqoo")
        if (maker.isNotBlank() && known.none { maker.contains(it) })
            box.addView(tv("這個品牌 App 還不太熟，螢幕、喇叭、鏡頭的零件資料可能讀不到。可以從右上角 ⋮ →「回報硬體線索」幫忙，每晚會自動學會。", 12.5f, grey).also { it.setPadding(0, 0, 0, dp(8)) })

        // 模式說明
        box.addView(tv(if (mode == 2) "目前是專業模式：全部分類＋白話說明。右上角 ⋮ 可以換成一般模式。"
                       else "目前是一般模式：只有常用分類。右上角 ⋮ 可以換成專業模式。", 12.5f, grey))
    }

    // 右上角 ⋮ 選單：一般模式／專業模式（並排二選一）、回報新型號
    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        if (screen == 0 && done && mode != 0) {
            menu.add(1, 1, 0, "一般模式").isChecked = mode != 2
            menu.add(1, 2, 1, "專業模式").isChecked = mode == 2
            menu.setGroupCheckable(1, true, true)
            menu.add(0, 7, 1, "請 AI 分析電池")
            menu.add(0, 5, 2, "搜尋")
            menu.add(0, 4, 3, "分享檢測摘要")
            menu.add(0, 3, 4, "回報新型號給資料庫")
            menu.add(0, 6, 5, "回報硬體線索（教 App 認識這支手機）")
        }
        return true
    }
    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        when (item.itemId) {
            1, 2 -> {
                val want = item.itemId
                if (want == mode) return true
                val name = tabs.getOrNull(curTab)?.first
                mode = want
                saveMode()
                loadCats()
                curTab = maxOf(0, tabs.indexOfFirst { it.first == name })
                buildAll()
                return true
            }
            4 -> { shareSummary(); return true }
            5 -> { askSearch(); return true }
            6 -> { reportHints(); return true }
            7 -> { askAiBattery(); return true }
            3 -> {
                val unknown = read("unknown.txt").lines().filter { it.isNotBlank() }
                if (unknown.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle("回報新型號")
                        .setMessage("這份報告裡的手機和零件型號，資料庫都已經收錄了，不用回報。")
                        .setPositiveButton("好", null)
                        .show()
                } else reportUnknown(unknown)
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    // 搜尋：在目前模式看得到的所有分類裡找關鍵字，點結果跳過去
    private fun askSearch() {
        val input = EditText(this)
        input.hint = "例如：微信、溫度、指紋、IMX"
        input.setSingleLine()
        val wrap = LinearLayout(this)
        wrap.setPadding(dp(20), dp(8), dp(20), 0)
        wrap.addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        AlertDialog.Builder(this)
            .setTitle("搜尋檢測結果")
            .setView(wrap)
            .setPositiveButton("搜尋") { _, _ -> doSearch(input.text.toString().trim()) }
            .setNegativeButton("取消", null)
            .show()
        input.requestFocus()
    }

    private fun doSearch(q: String) {
        if (q.isEmpty()) return
        val hits = ArrayList<Pair<String, String>>()     // 分類、那一行
        val visible = tabs.flatMap { it.second }
        for (c in visible) {
            for (line in read("p${c.page}.txt").lines()) {
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("====") || (t.startsWith("※") && mode != 2)) continue
                if (labelize(t).contains(q, ignoreCase = true)) {
                    hits.add(Pair(c.name, labelize(t).replace(Regex("\\s{2,}"), "  ")))
                    if (hits.size >= 80) break
                }
            }
            if (hits.size >= 80) break
        }
        if (hits.isEmpty()) {
            AlertDialog.Builder(this).setTitle("找不到「$q」")
                .setMessage(if (mode != 2) "一般模式只搜尋常用分類，換成專業模式可以搜尋全部。" else "換個關鍵字試試看。")
                .setPositiveButton("好", null).show()
            return
        }
        val items = hits.map { "【${it.first}】${it.second}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("「$q」找到 ${hits.size} 筆" + if (hits.size >= 80) "（只列前 80 筆）" else "")
            .setItems(items) { _, k -> jumpTo(hits[k].first) }
            .setNegativeButton("關閉", null)
            .show()
    }

    // 硬體線索：報告裡跟硬體有關的幾百行（C 程式挑出來的），再遮一次個資，給使用者看過才回報
    private fun reportHints() {
        val raw = read("hints.txt").lines().filter { it.isNotBlank() }
        if (raw.size <= 1) {
            AlertDialog.Builder(this).setTitle("沒有硬體線索").setMessage("這份報告裡找不到跟硬體有關的資料。")
                .setPositiveButton("好", null).show()
            return
        }
        val phone = raw[0].substringAfter('\t')
        val body = StringBuilder()
        var last = ""
        for (l in raw.drop(1)) {
            val sec = l.substringBefore('\t')
            if (sec != last) { body.append("## ").append(sec).append('\n'); last = sec }
            body.append(l.substringAfter('\t')).append('\n')
        }
        if (maskWords.isEmpty()) maskWords = read("mask.txt").lines().filter { it.length >= 3 }.sortedByDescending { it.length }
        val text = maskPrivate(body.toString(), maskWords).take(60000)
        val tv = TextView(this)
        tv.text = "以下是要回報的硬體線索（${raw.size - 1} 行），只有硬體相關的紀錄，個人資料已經遮掉。請看過確定沒問題再送出。\n\n" + text
        tv.textSize = 11f
        tv.typeface = Typeface.MONOSPACE
        tv.setTextIsSelectable(true)
        tv.setPadding(dp(16), dp(8), dp(16), dp(8))
        val sv = ScrollView(this)
        sv.addView(tv)
        AlertDialog.Builder(this)
            .setTitle("回報硬體線索：$phone")
            .setView(sv)
            .setPositiveButton("複製並打開回報頁") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("硬體線索", "```\n$text```\n"))
                val title = "線索：$phone"
                val hint = "App 已經把硬體線索複製好了，請在這一行下面長按「貼上」，再按綠色的送出按鈕。\n\n"
                val url = "https://github.com/often591-create/phone-log-turn-people-can-understand/issues/new?title=" +
                    java.net.URLEncoder.encode(title, "UTF-8") + "&body=" + java.net.URLEncoder.encode(hint, "UTF-8")
                AlertDialog.Builder(this)
                    .setTitle("已經複製好了")
                    .setMessage("接下來會打開 GitHub 的回報頁（要登入）。\n\n在內容欄長按 →「貼上」，再按綠色的送出按鈕。\n\n每晚的排程會從這些線索學會這支手機把螢幕、喇叭、鏡頭寫在哪裡，之後打開 App 就讀得到。")
                    .setPositiveButton("打開") { _, _ ->
                        try { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) {}
                    }
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // 請 AI 分析電池：把電池相關的資料整理成一段問題，分享給 Claude 這類 AI App（也會複製一份）
    private fun askAiBattery() {
        val sb = StringBuilder()
        sb.append("我是一般使用者，請用繁體中文、白話幫我分析這支手機的電池狀況。\n")
        sb.append("請告訴我：1. 電池實際健康度大概多少、設定裡顯示的數字可不可信 2. 這是不是原廠電池、有沒有被換過的跡象 ")
        sb.append("3. 以充放電次數來說老化得快不快 4. 充電習慣有沒有要改的地方 5. 要不要換電池。\n")
        sb.append("資料是手機錯誤報告分析出來的（星米OV手機日誌分析 App）：\n\n")
        sb.append("手機：").append(read("head.txt").lines().joinToString("　")).append("\n")
        val lim = chargeLimit()
        if (lim < 100) sb.append("充電習慣：我平常設定只充到 $lim%，很少充滿，請考慮這會讓電量計學到的滿電容量偏低，幫我微調實際健康度。\n")
        for (name in listOf("電池", "電池查證", "充電紀錄", "溫度")) {
            val c = cats.find { it.name == name } ?: continue
            val t = read("p${c.page}.txt").lines().filter { it.isNotBlank() && !it.trim().startsWith("※") }
            sb.append("\n").append(t.joinToString("\n") { it.trimEnd() }).append("\n")
        }
        val text = sb.toString().take(12000)
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("電池資料", text))
        AlertDialog.Builder(this)
            .setTitle("請 AI 分析電池")
            .setMessage("已經把電池資料和問題整理好、複製起來了。\n\n" +
                "下一步選一個 AI App（例如 Claude），會自動貼上；如果沒有自動貼上，就在對話框長按「貼上」再送出。\n\n" +
                "只有電池、充電、溫度的數字，沒有個人資料。")
            .setPositiveButton("選 AI App") { _, _ ->
                val i = android.content.Intent(android.content.Intent.ACTION_SEND)
                i.type = "text/plain"
                i.putExtra(android.content.Intent.EXTRA_TEXT, text)
                startActivity(android.content.Intent.createChooser(i, "選擇 AI App"))
            }
            .setNegativeButton("只複製就好", null)
            .show()
    }

    // 分享檢測摘要（純文字，可以貼到 LINE、訊息）：手機、幾個大數字、要注意的事
    private fun shareSummary() {
        val sb = StringBuilder()
        val head = read("head.txt").lines()
        sb.append("【手機檢測摘要】").append(head.getOrElse(0) { "" }).append('\n')
        sb.append(head.drop(1).joinToString("　")).append("\n\n")
        val items = listOf(
            Triple("電池", "健康度", "電池健康度"), Triple("電池", "充放電次數", "充放電次數"),
            Triple("儲存空間", "剩餘空間", "儲存剩餘"), Triple("記憶體", "總量", "記憶體"),
            Triple("溫度", "處理器", "處理器溫度"), Triple("穩定性", "App 閃退", "App 閃退"))
        for ((cat, label, show) in items) {
            pick(cat, label)?.let { sb.append(show).append("：").append(it.replace("[正常]", "").replace("[注意]", "（注意）").trim()).append('\n') }
        }
        val warns = cats.find { it.name == "總覽" }?.let { c -> read("p${c.page}.txt").lines().filter { it.contains("[注意]") } } ?: emptyList()
        sb.append('\n')
        if (warns.isEmpty()) sb.append("全部正常\n")
        else {
            sb.append("要注意的事：\n")
            for (w in warns) sb.append("・").append(w.replace("[注意]", "").trim().replace(Regex("\\s{2,}"), "：")).append('\n')
        }
        sb.append("\n（星米OV手機日誌分析）")
        val i = android.content.Intent(android.content.Intent.ACTION_SEND)
        i.type = "text/plain"
        i.putExtra(android.content.Intent.EXTRA_TEXT, sb.toString())
        startActivity(android.content.Intent.createChooser(i, "分享檢測摘要"))
    }

    // 打開瀏覽器到 GitHub 的「新問題」頁，內容已經填好；只有型號和零件代號，沒有個人資料
    private fun reportUnknown(lines: List<String>) {
        val head = read("head.txt").lines()
        val model = head.getOrElse(0) { "" }
        val kindCn = mapOf("device" to "手機", "cam" to "鏡頭", "panel" to "螢幕", "soc" to "處理器", "amp" to "喇叭/震動晶片")
        val body = StringBuilder()
        body.append("App 自動回報（只有型號和零件代號，沒有個人資料）\n\n")
        body.append("手機：").append(model).append('\n')
        body.append(head.getOrElse(1) { "" }).append("\n\n")
        body.append("```\n")
        for (l in lines) {
            val f = l.split("\t")
            body.append(kindCn[f[0]] ?: f[0]).append('\t').append(f.drop(1).joinToString("\t")).append('\n')
        }
        body.append("```\n")
        val title = "回報：$model 有 ${lines.size} 個型號待收錄"
        val url = "https://github.com/often591-create/phone-log-turn-people-can-understand/issues/new?title=" +
            java.net.URLEncoder.encode(title, "UTF-8") + "&body=" + java.net.URLEncoder.encode(body.toString(), "UTF-8")
        AlertDialog.Builder(this)
            .setTitle("回報新型號")
            .setMessage("會打開瀏覽器到 GitHub，內容已經填好（只有手機型號和零件代號）。\n\n" +
                "登入 GitHub 後按綠色的送出按鈕就完成了。資料庫每天會自動上網查規格補上，之後打開 App 就看得到。")
            .setPositiveButton("打開") { _, _ ->
                try {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                } catch (_: Exception) {}
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 原始資料 ----------------

    private class Sec(val start: Long, val end: Long, val kind: String, val name: String, val priv: Boolean, val note: String)
    private var rawPath = ""
    private val secs = ArrayList<Sec>()
    private var maskWords: List<String> = emptyList()

    private fun loadSections() {
        if (secs.isNotEmpty()) return
        maskWords = read("mask.txt").lines().filter { it.length >= 3 }.sortedByDescending { it.length }
        val lines = read("sections.txt").lines()
        if (lines.isEmpty()) return
        rawPath = lines[0].split("\t")[0]
        for (k in 1 until lines.size) {
            val f = lines[k].split("\t")
            if (f.size < 5) continue
            val s = f[0].toLongOrNull() ?: continue
            val e = f[1].toLongOrNull() ?: continue
            if (e <= s) continue
            secs.add(Sec(s, e, f[2], f[3], f[4] == "1", f.getOrElse(5) { "" }))
        }
    }

    private fun sizeText(b: Long): String = when {
        b >= 1024L * 1024 -> String.format("%.1f MB", b / 1024.0 / 1024.0)
        b >= 1024 -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
    }

    // 清單：每個區段的名稱、白話說明、大小，上面可以搜尋
    private fun showRawList() {
        screen = 1
        title = "原始資料"
        tabBar.visibility = View.GONE
        invalidateOptionsMenu()
        loadSections()
        box.removeAllViews()

        val warn = TextView(this)
        warn.textSize = 14f
        warn.setTextColor(0xFFB3261E.toInt())
        warn.text = "這裡是報告的原文，共 ${secs.size} 個區段。已經遮掉常見的個人資料（帳號、電話、IMEI、Wi-Fi 名稱、座標等），" +
                "但仍可能有漏網之魚，請不要截圖分享。標示「個人資料」的區段不提供原文。"
        box.addView(warn)

        val search = EditText(this)
        search.hint = "搜尋區段名稱或說明，例如 battery、電池"
        search.setSingleLine()
        box.addView(search)

        val items = ArrayList<Pair<TextView, String>>()
        for (sec in secs) {
            val t = TextView(this)
            t.textSize = 14f
            t.setPadding(dp(8), dp(10), dp(8), dp(10))
            val note = if (sec.note.isNotEmpty()) sec.note else if (sec.kind == "D") "系統服務的狀態" else "系統資訊"
            val tag = if (sec.priv) "  (個人資料，不提供原文)" else ""
            t.text = "${sec.name}\n  $note · ${sizeText(sec.end - sec.start)}$tag"
            if (sec.priv) t.setTextColor(0xFF9AA0A6.toInt())
            else t.setOnClickListener { showSection(sec) }
            box.addView(t)
            items.add(Pair(t, (sec.name + " " + note).lowercase()))
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s.toString().trim().lowercase()
                for ((t, key) in items) t.visibility = if (q.isEmpty() || key.contains(q)) View.VISIBLE else View.GONE
            }
        })
        scroll.post { scroll.scrollTo(0, 0) }
    }

    // 讀檔案裡的一段（最多 200 KB 一次）
    private fun readChunk(from: Long, len: Long): String {
        return try {
            RandomAccessFile(rawPath, "r").use { f ->
                f.seek(from)
                val buf = ByteArray(len.toInt())
                val n = f.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
            }
        } catch (e: Exception) {
            "讀不到原文：" + e.message
        }
    }

    // 某個區段的原文
    private fun showSection(sec: Sec) {
        screen = 2
        title = sec.name
        box.removeAllViews()
        val chunk = 200L * 1024
        var pos = sec.start

        val info = TextView(this)
        info.textSize = 14f
        info.text = "${sec.name}\n${if (sec.note.isNotEmpty()) sec.note else "說明：系統的內部資料"}\n大小 ${sizeText(sec.end - sec.start)}，每次顯示 200 KB\n藍色「←」後面是英文詞的中文意思；紅色是錯誤或警告"
        box.addView(info)

        val text = TextView(this)
        text.typeface = Typeface.MONOSPACE
        text.textSize = 11f
        text.setTextIsSelectable(true)
        box.addView(text)

        val more = Button(this)
        more.text = "再載入 200 KB"
        box.addView(more)

        // 讀檔、遮個資、加中文註解比較花時間，放到背景做，畫面不會卡住
        fun load() {
            val len = minOf(chunk, sec.end - pos)
            if (len <= 0) { more.visibility = View.GONE; return }
            more.isEnabled = false
            more.text = "載入中…"
            val from = pos
            Thread {
                val shown = Glossary.annotate(maskPrivate(readChunk(from, len), maskWords))
                runOnUiThread {
                    if (screen != 2 || isDestroyed) return@runOnUiThread     // 已經離開這個畫面了
                    text.append(shown)
                    pos = from + len
                    more.isEnabled = true
                    more.text = "再載入 200 KB"
                    if (pos >= sec.end) more.visibility = View.GONE
                }
            }.start()
        }
        more.setOnClickListener { load() }
        load()
        scroll.post { scroll.scrollTo(0, 0) }
    }

    // 離開結果畫面就結束這個分析用的程序，下次分析會從乾淨的狀態開始
    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) Process.killProcess(Process.myPid())
    }

    external fun analyze(path: String, outDir: String): Int
    external fun doneBytes(): Double
    external fun totalBytes(): Double

    companion object {
        var done = false
        var mode = 0          // 0 還沒選、1 一般模式、2 專業模式
        var curTab = 0        // 目前在哪個分頁
        init {
            System.loadLibrary("ov")
        }
    }
}
