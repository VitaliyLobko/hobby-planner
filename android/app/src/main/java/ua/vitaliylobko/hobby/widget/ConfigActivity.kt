package ua.vitaliylobko.hobby.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Яка адреса на цьому віджеті головна (крупно). Лаунчер відкриває при додаванні й «Налаштувати»,
 * застосунок — з «На екрані» (у Nova «Налаштувати» немає). Далі адреси перемикають стрілки на віджеті.
 */
class ConfigActivity : Activity() {

    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return finish()
        // Вийшли без вибору — віджет усе одно ставиться (configuration_optional), з головною адресою застосунку
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK && resultCode == RESULT_OK) finish()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val PICK = 1
    }

    private fun render() {
        val addrs = Store.addrs(this)
        val cur = Store.widgetAddr(this, widgetId) ?: addrs.firstOrNull()?.id
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
            addView(TextView(this@ConfigActivity).apply {
                text = "Адреса на віджеті"
                textSize = 24f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(getColor(R.color.text))
            })
            addView(TextView(this@ConfigActivity).apply {
                text = if (addrs.isEmpty()) "Адрес ще немає — додай у застосунку, потім вибери тут." else "Вибрана — крупно, з відліком і графіком; до інших — стрілками ◀ ▶ на самому віджеті."
                textSize = 14f
                setTextColor(getColor(R.color.muted))
            })
            for (a in addrs) addView(Button(this@ConfigActivity).apply {
                text = "${if (a.id == cur) "✓ " else ""}${a.title} · ${a.region.city} · черга ${Dtek.groupName(a.group)}"
                isAllCaps = false
                setOnClickListener {
                    Store.setWidgetAddr(this@ConfigActivity, widgetId, a.id)
                    Widget.updateAll(this@ConfigActivity)
                    finish()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            // Нова адреса з сайту ДТЕК — одразу головна на цьому віджеті (PickActivity ставить її сама)
            for (r in Dtek.Region.entries) addView(Button(this@ConfigActivity).apply {
                text = "+ Нова адреса · ${r.city}"
                isAllCaps = false
                setOnClickListener {
                    @Suppress("DEPRECATION")
                    startActivityForResult(
                        Intent(this@ConfigActivity, PickActivity::class.java)
                            .putExtra(PickActivity.EXTRA_REGION, r.id)
                            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
                        PICK,
                    )
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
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
}
