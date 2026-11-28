package ua.vitaliylobko.hobby.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.util.Date
import java.util.Locale

/**
 * Адреси: черга, що зараз, графік на сьогодні й завтра (на віджеті — лише сьогодні); перша — головна, її віджет
 * показує крупно. Додати адресу на сайті ДТЕК, додати будь-який з трьох віджетів.
 */
class MainActivity : Activity() {

    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    // Прийшов графік чи помилка — екран перемальовується сам
    override fun onStart() {
        super.onStart()
        listener = Store.listen(this) { runOnUiThread { render() } }
        render()
    }

    override fun onStop() {
        listener?.let { Store.unlisten(this, it) }
        listener = null
        super.onStop()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: CharSequence, size: Float, color: Int = R.color.text, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(getColor(color))
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun caption(s: String) = text(s.uppercase(), 12f, R.color.muted, bold = true).apply {
        letterSpacing = 0.06f
        setPadding(dp(4), dp(22), dp(4), dp(8))
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }

    private fun graph(slots: IntArray, now: ZonedDateTime?, w: Int) = ImageView(this).apply {
        val (light, dark) = Strip.bar(this@MainActivity, slots, now, w)
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        setImageIcon(if (night) dark else light)
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_START
        importantForAccessibility = ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun render() {
        val now = ZonedDateTime.now(Dtek.ZONE)
        val addrs = Store.addrs(this)
        // Ширина картки в dp: екран мінус відступи сторінки й картки
        val w = (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt() - 72
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(32))
            addView(text("Світло", 28f, bold = true))
            addView(text("Графік відключень ДТЕК на головному екрані · версія ${version()}", 14f, R.color.muted))

            addView(caption("Адреси"))
            if (addrs.isEmpty()) addView(text("Адрес ще немає. Додай свою — віджет покаже чергу, що зараз, відлік до зміни й графік на сьогодні.", 15f))
            addrs.forEachIndexed { i, a ->
                val l = Widget.line(this@MainActivity, a, now)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(16), dp(14), dp(16), dp(8))
                    addView(LinearLayout(this@MainActivity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(text("${a.title} · ${a.region.city}", 16f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        addView(text("Черга ${Dtek.groupName(a.group)}", 13f, R.color.pill_text, bold = true).apply {
                            setBackgroundResource(R.drawable.pill)
                            setPadding(dp(10), dp(3), dp(10), dp(3))
                        })
                    })
                    val next = l.now?.let { Dtek.next(it, now) }
                    addView(text(listOfNotNull(l.text.substringBefore(" · до"), next).joinToString(" · "), 14f,
                        if (l.now?.state == Dtek.OFF) R.color.text else R.color.on_text, bold = true), lp(6))
                    addView(text("Сьогодні", 12f, R.color.muted), lp(10))
                    if (l.today != null) addView(graph(l.today, now, w), lp(2)) else addView(text("графіка немає", 13f, R.color.muted))
                    addView(text("Завтра", 12f, R.color.muted), lp(8))
                    // ДТЕК публікує завтрашній графік увечері, не щодня
                    if (l.tomorrow != null) addView(graph(l.tomorrow, null, w), lp(2))
                    else addView(text("ДТЕК ще не опублікував — з’явиться тут, щойно дасть", 13f, R.color.muted))
                    addView(LinearLayout(this@MainActivity).apply {
                        if (i > 0) addView(button("Зробити головною") {
                            Store.moveFirst(this@MainActivity, a.id)
                            Widget.updateAll(this@MainActivity)
                        })
                        else addView(text("Головна — крупно на віджеті", 13f, R.color.muted).apply { setPadding(dp(4), 0, dp(12), 0) })
                        addView(button("Прибрати") {
                            Store.removeAddr(this@MainActivity, a.id)
                            Widget.updateAll(this@MainActivity)
                        })
                        gravity = Gravity.CENTER_VERTICAL
                    }, lp(6))
                }, lp(if (i == 0) 0 else 12))
            }
            if (addrs.size > 3) addView(text("На віджеті — головна й ще одна-дві адреси, решта лише тут.", 13f, R.color.muted), lp(8))
            for (r in Dtek.Region.entries) addView(button("+ Адреса · ${r.city}") {
                startActivity(Intent(this@MainActivity, PickActivity::class.java).putExtra(PickActivity.EXTRA_REGION, r.id))
            }, lp(10))

            val m = AppWidgetManager.getInstance(this@MainActivity)
            if (addrs.isNotEmpty() && m.isRequestPinAppWidgetSupported) {
                addView(caption("Додати на екран"))
                for ((cls, name) in listOf(
                    LampWidget::class.java to "Лампа — стан, відлік, смужка доби",
                    TabloWidget::class.java to "Табло — великий відлік, черга плиткою",
                    RingWidget::class.java to "Кільце доби — циферблат з відліком",
                )) {
                    val placed = Widget.ids(this@MainActivity, cls).size
                    addView(button(name + if (placed > 0) " · уже на екрані" else "") {
                        m.requestPinAppWidget(ComponentName(this@MainActivity, cls), null, null)
                    }, lp(4))
                }
            }

            // Яка адреса на якому віджеті: у Nova «Налаштувати» на віджеті немає — міняти звідси
            val placed = listOf(LampWidget::class.java to "Лампа", TabloWidget::class.java to "Табло", RingWidget::class.java to "Кільце")
                .flatMap { (cls, name) -> Widget.ids(this@MainActivity, cls).map { it to name } }
            if (placed.isNotEmpty() && addrs.isNotEmpty()) {
                addView(caption("На екрані"))
                for ((wid, name) in placed) {
                    val main = Store.addrsFor(this@MainActivity, wid).first()
                    addView(button("$name · ${main.title} — змінити адресу") {
                        startActivity(Intent(this@MainActivity, ConfigActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, wid))
                    }, lp(4))
                }
            }

            addView(caption("Оновлення"))
            val at = Store.at(this@MainActivity)
            addView(text(if (at > 0) "Графік оновлено о ${SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at))}" else "Ще не оновлювався", 15f))
            Store.error(this@MainActivity)?.let { addView(text(it, 14f, R.color.off_text), lp(4)) }
            if (addrs.isNotEmpty()) addView(button("Оновити зараз") { Widget.refreshNow(this@MainActivity) }, lp(6))
            addView(text("Графік — з дзеркала сайту ДТЕК (outage-data-ua на GitHub; воно забирає його кожні кілька хвилин). Віджет бере його раз на 15 хвилин — частіше Android не дає — і тапом по ⟳. Відлік тікає сам, а в момент зміни стану віджет перемальовується одразу. Аварійні й планові роботи на будинку — із сайту ДТЕК, коли він пускає (відкрий «+ Адреса» того ж міста, щоб оновити доступ).", 13f, R.color.muted), lp(10))
        }
        val old = (findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0) as? ScrollView)?.scrollY ?: 0
        val page = ScrollView(this).apply {
            addView(box)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(page)
        page.post { page.scrollTo(0, old) }
    }

    private fun version(): String = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
}
