package app.brix.streaming.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ревизия правки issue #3 (07.12). `attach` зовётся с главного потока, `detach` —
 * из IO-корутины `OverlayHost`, поэтому флаг «фильтр в цепочке» обязан быть
 * атомарным: проверка с записью в два шага давала либо потерянный виджет (флаг
 * true, фильтра нет), либо второй `addFilter`.
 */
class GlFilterAttachmentTest {

    @Test
    fun `сброс и detach разрешают attach заново`() {
        val attachment = GlFilterAttachment()

        assertTrue(attachment.onAttachRequested())
        assertFalse("повторный attach не должен добавлять второй фильтр", attachment.onAttachRequested())

        attachment.onGlReset()
        assertTrue(attachment.onAttachRequested())

        attachment.onDetached()
        assertTrue(attachment.onAttachRequested())
    }

    @Test
    fun `одновременный attach пропускает ровно один поток`() {
        repeat(200) {
            val attachment = GlFilterAttachment()
            val passed = AtomicInteger()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(8)
            repeat(8) {
                pool.execute {
                    start.await()
                    if (attachment.onAttachRequested()) passed.incrementAndGet()
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            assertEquals("в цепочку попали бы два фильтра", 1, passed.get())
        }
    }
}
