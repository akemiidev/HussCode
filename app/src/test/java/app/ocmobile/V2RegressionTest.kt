package app.ocmobile

import app.ocmobile.api.ApiLimits
import app.ocmobile.api.MessageOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class V2RegressionTest {
    private data class Row(val id: String, val created: Long)
    private fun key(r: Row) = MessageOrder.key(r.created, r.id)

    @Test
    fun `V2 messages returned newest first are ordered oldest first`() {
        val server = listOf(Row("msg_assistant", 1010), Row("msg_user", 1000))
        assertEquals(listOf("msg_user", "msg_assistant"), MessageOrder.sorted(server, ::key).map { it.id })
    }

    @Test
    fun `an optimistic local message stays before the streaming answer`() {
        val rows = listOf(Row("msg_answer", 1010), Row("zzzz-local-1", 1000))
        assertEquals(listOf("zzzz-local-1", "msg_answer"), MessageOrder.sorted(rows, ::key).map { it.id })
    }

    @Test
    fun `a placeholder with the SSE event time does not jump above the user message`() {
        val rows = listOf(Row("msg_assistant", 1100), Row("msg_user", 1000))
        assertEquals(listOf("msg_user", "msg_assistant"), MessageOrder.sorted(rows, ::key).map { it.id })
    }

    @Test
    fun `merging REST with optimistic messages keeps one copy in chronological order`() {
        val local = Row("zzzz-local-1", 1000)
        val rest = listOf(Row("msg_user", 1000), Row("msg_answer", 1010))
        val merged = MessageOrder.merge(local, rest, ::key) { a, b -> a.id == b.id || a.created == b.created }
        assertEquals(listOf("msg_user", "msg_answer"), merged.map { it.id })
    }

    @Test
    fun `V2 page limits are clamped to the schema maximum`() {
        assertEquals(200, ApiLimits.clamp(400))
        assertEquals(200, ApiLimits.clamp(300))
        assertEquals(200, ApiLimits.clamp(200))
        assertEquals(1, ApiLimits.clamp(0))
        assertEquals(1, ApiLimits.clamp(-5))
    }
}
