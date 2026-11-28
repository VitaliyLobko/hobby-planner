package ua.vitaliylobko.hobby.widget

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject
import java.util.UUID

/**
 * Вибір адреси — на самому сайті ДТЕК у WebView: там їхні підказки міст, вулиць і будинків, а справжній браузер
 * проходить захист сайту. «Зберегти» питає getHomeNum зі сторінки (її jQuery сам додає CSRF) і бере чергу будинку.
 */
class PickActivity : Activity() {

    private lateinit var region: Dtek.Region
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        region = Dtek.Region.of(intent.getStringExtra(EXTRA_REGION).orEmpty()) ?: return finish()
        CookieManager.getInstance().setAcceptCookie(true)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "HobbySvitlo")
            loadUrl("${region.site}/ua/shutdowns")
        }
        val save = Button(this).apply {
            text = "Зберегти цю адресу"
            setOnClickListener { web.evaluateJavascript(ASK, null) }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(save, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Android 15 малює вікно під рядком стану й навігацією
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(box)
        Toast.makeText(this, "Введи адресу на сайті ДТЕК (${region.city}) і натисни «Зберегти»", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    /** Сторінка чужа — довіряємо лише формі відповіді, нічого не виконуємо з неї. */
    private inner class Bridge {
        @JavascriptInterface
        fun done(json: String) = runOnUiThread { save(json) }
    }

    private fun save(json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return toast("ДТЕК відповів незрозуміло")
        o.optString("err").takeIf { it.isNotEmpty() }?.let { return toast(it) }
        val group = o.optJSONObject("home")?.optJSONArray("sub_type_reason")?.optString(0).orEmpty()
        if (!group.startsWith("GPV")) return toast("Не знайшов черги — вибери будинок зі списку підказок")
        o.optString("token").takeIf { it.isNotEmpty() }?.let { Store.saveToken(this, region, it) }
        CookieManager.getInstance().flush()
        val a = Store.Addr(UUID.randomUUID().toString(), region, o.optString("city"), o.optString("street"), o.optString("house"), group)
        Store.addAddr(this, a)
        Store.saveHome(this, a.id, o.getJSONObject("home"), System.currentTimeMillis())
        // Прийшли з налаштувань віджета — нова адреса стає його головною
        val widget = intent.getIntExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID)
        if (widget != android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID) Store.setWidgetAddr(this, widget, a.id)
        setResult(RESULT_OK)
        Widget.refreshNow(this)
        toast("${a.title}: черга ${Dtek.groupName(group)}")
        finish()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object {
        const val EXTRA_REGION = "region"

        // Будинок, якого в списку немає (у селі без вулиць), сайт віддає під ключем "-"
        private val ASK = """
            (function(){
              var c=(${'$'}('#city').val()||'').trim(), s=(${'$'}('#street').val()||'').trim(), h=(${'$'}('#house_num').val()||'').trim();
              if(!c){HobbySvitlo.done('{"err":"Спершу введи населений пункт"}');return;}
              ${'$'}.post(DisconSchedule.ajax.url,{method:'getHomeNum',data:[{name:'city',value:c},{name:'street',value:s}]},function(a){
                var m=(a&&a.data)||{};
                HobbySvitlo.done(JSON.stringify({city:c,street:s,house:h,home:m[h]||m['-']||null,token:(window.yii&&yii.getCsrfToken())||''}));
              },'json').fail(function(){HobbySvitlo.done('{"err":"ДТЕК не відповів — спробуй ще"}');});
            })()
        """.trimIndent()
    }
}
