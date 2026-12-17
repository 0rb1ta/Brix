package app.brix.streaming.overlay

import android.graphics.Bitmap
import com.pedro.encoder.input.gl.render.filters.`object`.ImageFilterRender
import com.pedro.library.view.GlInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Renders an in-stream overlay natively: an [ImageFilterRender] is added
 * to the stream's GL pipeline and its bitmap is updated per frame. `setImage`
 * is safe to call from any thread (the texture is uploaded on the GL thread
 * during the filter's draw pass).
 *
 * RootEncoder's `glInterface.stop()` clears the filter chain and releases each
 * filter, so the last frame and geometry are kept here and replayed on the next
 * [attach]. Иначе после возврата из фона оверлей оставался пустым (issue #3).
 */
class NativeOverlayRenderer {
    private val filter = ImageFilterRender()
    private val attachment = GlFilterAttachment()

    @Volatile
    private var lastFrame: Bitmap? = null

    @Volatile
    private var lastPosX = 0.5f

    @Volatile
    private var lastPosY = 0.5f

    @Volatile
    private var lastSize: OverlaySize? = null

    @Volatile
    private var lastAlpha = 1f

    val isApplied: Boolean get() = attachment.isAttached

    fun attach(gl: GlInterface) {
        if (!attachment.onAttachRequested()) return
        try {
            gl.addFilter(filter)
            // После пересоздания цепочки у фильтра сброшены текстура и спрайт.
            applyStoredState()
            android.util.Log.d("NativeOverlay", "attach: addFilter ok, filtersCount=${gl.filtersCount()}")
        } catch (e: Exception) {
            attachment.onDetached()
            android.util.Log.e("NativeOverlay", "attach: addFilter failed", e)
        }
    }

    /** Цепочку разрушил RootEncoder: нашего фильтра в ней больше нет. */
    fun onGlReset() {
        attachment.onGlReset()
    }

    fun detach(gl: GlInterface) {
        // Кадр отпускаем всегда: у донат-алертов он весит мегабайты.
        lastFrame = null
        if (!attachment.isAttached) return
        try {
            gl.removeFilter(filter)
            android.util.Log.d("NativeOverlay", "detach: removeFilter ok, filtersCount=${gl.filtersCount()}")
        } catch (e: Exception) {
            android.util.Log.e("NativeOverlay", "detach: removeFilter failed", e)
        } finally {
            attachment.onDetached()
        }
    }

    fun setFrame(bitmap: Bitmap) {
        lastFrame = bitmap
        filter.setImage(bitmap)
    }

    fun setAlpha(alpha: Float) {
        lastAlpha = alpha.coerceIn(0f, 1f)
        filter.alpha = lastAlpha
    }

    /**
     * [posX]/[posY] are the box's center as fractions (0..1) of the video
     * frame — the same convention [OverlayConfig]/the placement wizard use.
     * RootEncoder's `Sprite` (which backs this filter) takes scale and
     * position in *percent* (0..100, not 0..1) and position is the box's
     * *top-left* corner, not its center — see `Sprite.java`/
     * `BaseObjectFilterRender.java` upstream. Scale must be set before
     * position: `Sprite.scale()` rescales the already-stored position as a
     * side effect, which would clobber a position set beforehand.
     */
    fun setTransform(posX: Float, posY: Float, size: OverlaySize) {
        lastPosX = posX
        lastPosY = posY
        lastSize = size
        applyTransform(posX, posY, size)
    }

    private fun applyStoredState() {
        lastFrame?.let { filter.setImage(it) }
        lastSize?.let { applyTransform(lastPosX, lastPosY, it) }
        filter.alpha = lastAlpha
    }

    private fun applyTransform(posX: Float, posY: Float, size: OverlaySize) {
        val widthPct = (size.widthFraction.coerceAtLeast(0.01f) * 100f)
        val heightPct = (size.heightFraction.coerceAtLeast(0.01f) * 100f)
        filter.setScale(widthPct, heightPct)
        val leftPct = (posX * 100f - widthPct / 2f).coerceIn(0f, (100f - widthPct).coerceAtLeast(0f))
        val topPct = (posY * 100f - heightPct / 2f).coerceIn(0f, (100f - heightPct).coerceAtLeast(0f))
        filter.setPosition(leftPct, topPct)
    }

    fun clear() {
        filter.setImage(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
    }
}

/**
 * Лежит ли фильтр в GL-цепочке RootEncoder прямо сейчас. Цепочка может быть
 * разрушена снаружи (`MainRender.release()`), и без явного сброса рендерер
 * навсегда считает фильтр добавленным — это и был issue #3.
 *
 * Состояние атомарное, а не `@Volatile`-флаг: `attach` приходит с главного
 * потока, `detach` — из IO-корутины `OverlayHost`, а проверка с записью тогда
 * не один шаг. Разойдясь, они дают либо потерянный виджет (флаг true, фильтра
 * нет), либо второй `addFilter` (ревизия правки, 07.12).
 */
internal class GlFilterAttachment {
    private val attached = AtomicBoolean(false)

    val isAttached: Boolean get() = attached.get()

    /** @return true, если фильтр надо добавить в цепочку. */
    fun onAttachRequested(): Boolean = attached.compareAndSet(false, true)

    fun onGlReset() {
        attached.set(false)
    }

    fun onDetached() {
        attached.set(false)
    }
}
