package dev.freenerf.app

import dev.freenerf.app.net.KeepAliveEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class KeepAliveEndpointTest {
    @Test
    fun appendsModelsToTheConfiguredApiBasePath() {
        assertEquals(
            "https://example.test/v1/models",
            KeepAliveEndpoint.modelsUrl("https://example.test/v1/").toString(),
        )
    }

    @Test
    fun doesNotAppendModelsTwice() {
        assertEquals(
            "https://example.test/v1/models",
            KeepAliveEndpoint.modelsUrl("https://example.test/v1/models").toString(),
        )
    }

    @Test
    fun rejectsNonHttpUrlsAndEmbeddedCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            KeepAliveEndpoint.modelsUrl("file:///tmp/server")
        }
        assertThrows(IllegalArgumentException::class.java) {
            KeepAliveEndpoint.modelsUrl("https://user:secret@example.test/v1")
        }
    }
}
