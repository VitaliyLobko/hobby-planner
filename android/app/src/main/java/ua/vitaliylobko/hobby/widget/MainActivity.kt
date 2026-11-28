package ua.vitaliylobko.hobby.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.ZonedDateTime

/** Адреси (додати на сайті ДТЕК, прибрати), що зараз на кожній, і кнопка «Додати віджет на екран». */
class MainActivity : Activity() {

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, color: Int = R.color.text, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(getColor(color))
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun render() {
        val now = ZonedDateTime.now(Dtek.ZONE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
            addView(text("Світло", 26f, bold = true))
            addView(text("Графік відключень ДТЕК на головному екрані · версія ${version()}", 14f, R.color.muted))
            val addrs = Store.addrs(this@MainActivity)
            if (addrs.isEmpty()) addView(text("Адрес ще немає. Додай свою — і віджет покаже чергу, що зараз і графік на сьогодні й завтра.", 15f), lp(20))
            for (a in addrs) {
                val l = Widget.line(this@MainActivity, a, now)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(dp(16), dp(12), dp(16), dp(8))
                    addView(text("${a.region.city} · ${a.title}", 16f, bold = true))
                    addView(text("Черга ${Dtek.groupName(a.group)} · ${l.text}", 14f, R.color.muted))
                    addView(button("Прибрати") {
                        Store.removeAddr(this@MainActivity, a.id)
                        Widget.updateAll(this@MainActivity)
                        render()
                    })
                }, lp(12))
            }
            if (addrs.size >= 3) addView(text("На віджеті вміщається три адреси — перші три.", 13f, R.color.muted), lp(8))
            for (r in Dtek.Region.entries) addView(button("+ Адреса · ${r.city}") {
                startActivity(Intent(this@MainActivity, PickActivity::class.java).putExtra(PickActivity.EXTRA_REGION, r.id))
            }, lp(16))
            val m = AppWidgetManager.getInstance(this@MainActivity)
            if (addrs.isNotEmpty() && Widget.ids(this@MainActivity).isEmpty() && m.isRequestPinAppWidgetSupported) {
                addView(button("Додати віджет на екран") { m.requestPinAppWidget(ComponentName(this@MainActivity, Widget::class.java), null, null) }, lp(8))
            }
            if (addrs.isNotEmpty()) addView(button("Оновити зараз") { Widget.refreshNow(this@MainActivity) }, lp(8))
            Store.error(this@MainActivity)?.let { addView(text(it, 14f, R.color.off_text), lp(8)) }
            addView(text("Графік — з дзеркала сайту ДТЕК (outage-data-ua на GitHub), оновлюється раз на 15 хвилин і тапом по нижньому рядку віджета. Аварійні й планові роботи на будинку — із сайту ДТЕК, коли він пускає.", 13f, R.color.muted), lp(20))
        }
        setContentView(ScrollView(this).apply {
            addView(box)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        })
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(top) }

    private fun version(): String = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
}
