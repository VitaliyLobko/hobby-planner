package ua.vitaliylobko.raduvalka.call

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

const val CREAM = 0xFFFFF4FA.toInt()
const val DARK = 0xFF24122B.toInt()
const val PLAIN = 0x4DFFF4FA
const val OFF = 0xB3D9364F.toInt()
const val GREEN = 0xFF2E9E64.toInt()
const val RED = 0xFFE0405A.toInt()

fun View.dp(x: Int) = (x * resources.displayMetrics.density).toInt()
fun shape(color: Int, radius: Float) = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF),
    GradientDrawable().apply { setColor(color); cornerRadius = radius }, null)

/** Кругла кнопка з іконкою й підписом, як у дзвінку Радовалки. */
@SuppressLint("ViewConstructor")
class RoundButton(ctx: Context, icon: Int, text: String, bg: Int, size: Int, onClick: () -> Unit) : LinearLayout(ctx) {
    private val image = ImageView(ctx)
    private val label = TextView(ctx)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        image.scaleType = ImageView.ScaleType.CENTER
        addView(image, LayoutParams(dp(size), dp(size)))
        label.textSize = 12f
        label.setTextColor(CREAM)
        label.maxLines = 1
        label.setShadowLayer(6f, 0f, 1f, 0xFF000000.toInt())
        addView(label, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        setOnClickListener { onClick() }
        set(icon, text, bg)
    }

    fun set(icon: Int, text: String, bg: Int) {
        if (label.text == text && tag == icon to bg) return
        tag = icon to bg
        image.setImageResource(icon)
        image.setColorFilter(if (bg == CREAM) DARK else CREAM)
        image.background = shape(bg, dp(60).toFloat())
        label.text = text
        contentDescription = text
    }

    // Коло натискається разом із підписом
    override fun dispatchSetPressed(pressed: Boolean) { image.isPressed = pressed }
}

/** Своє віконце: TextureView, бо SurfaceView не вміє круглих кутів. */
class SelfView(ctx: Context) : TextureView(ctx), TextureView.SurfaceTextureListener, VideoSink {
    private val egl = EglRenderer("self")

    init {
        egl.init(CallSession.egl.eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        surfaceTextureListener = this
    }

    override fun onFrame(f: VideoFrame) = egl.onFrame(f)
    fun setMirror(on: Boolean) = egl.setMirror(on)
    fun clearImage() = egl.clearImage()
    fun release() = egl.release()

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
        egl.setLayoutAspectRatio(w.toFloat() / h)
        egl.createEglSurface(s)
    }
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
        val done = CountDownLatch(1)
        egl.releaseEglSurface { done.countDown() }
        done.await(1, TimeUnit.SECONDS)
        return true
    }
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = egl.setLayoutAspectRatio(w.toFloat() / h)
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
}
