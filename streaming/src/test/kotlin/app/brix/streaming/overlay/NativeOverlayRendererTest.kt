package app.brix.streaming.overlay

import com.pedro.library.view.GlInterface
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Регрессия issue #3: `StreamBase.stopPreview()` без эфира зовёт
 * `glInterface.stop()` → `MainRender.release()`, и цепочка фильтров пустеет.
 * Рендерер обязан добавить фильтр заново, когда цепочку поднимут.
 */
class NativeOverlayRendererTest {

    private class GlRecorder : InvocationHandler {
        val added = mutableListOf<Any>()
        val removed = mutableListOf<Any>()

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            when (method.name) {
                "addFilter" -> added += args!![0] as Any
                "removeFilter" -> removed += args!![0] as Any
                "filtersCount" -> return added.size - removed.size
            }
            return when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Float::class.javaPrimitiveType -> 0f
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        }
    }

    private fun gl(recorder: GlRecorder): GlInterface =
        Proxy.newProxyInstance(
            GlInterface::class.java.classLoader,
            arrayOf(GlInterface::class.java),
            recorder,
        ) as GlInterface

    @Test
    fun `attach is idempotent while the chain is alive`() {
        val recorder = GlRecorder()
        val renderer = NativeOverlayRenderer()
        val gl = gl(recorder)

        renderer.attach(gl)
        renderer.attach(gl)

        assertEquals(1, recorder.added.size)
    }

    @Test
    fun `filter is added again after the GL chain was torn down`() {
        val recorder = GlRecorder()
        val renderer = NativeOverlayRenderer()
        val gl = gl(recorder)

        renderer.attach(gl)
        renderer.onGlReset()
        renderer.attach(gl)

        assertEquals(
            "виджет не возвращался, пока фильтр считался добавленным",
            2,
            recorder.added.size,
        )
    }

    @Test
    fun `detach releases the filter and re-arms attach`() {
        val recorder = GlRecorder()
        val renderer = NativeOverlayRenderer()
        val gl = gl(recorder)

        renderer.attach(gl)
        renderer.detach(gl)
        renderer.attach(gl)

        assertEquals(1, recorder.removed.size)
        assertEquals(2, recorder.added.size)
    }
}
