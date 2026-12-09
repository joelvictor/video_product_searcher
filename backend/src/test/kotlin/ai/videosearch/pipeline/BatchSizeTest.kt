package ai.videosearch.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BatchSizeTest {
    @Test
    fun `o lote respeita o limite de imagens por pedido do provedor`() {
        assertEquals(8, SearchPipeline.effectiveBatch(8, Int.MAX_VALUE))
        // Groq aceita no máximo 3 imagens por pedido de visão
        assertEquals(3, SearchPipeline.effectiveBatch(8, 3))
        assertEquals(2, SearchPipeline.effectiveBatch(2, 3))
        assertEquals(1, SearchPipeline.effectiveBatch(0, 3))
        assertEquals(1, SearchPipeline.effectiveBatch(8, 0))
    }
}
