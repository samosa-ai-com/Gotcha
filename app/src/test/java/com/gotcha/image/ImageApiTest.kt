package com.gotcha.image

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageApiTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a 401 signs the session out once and says so`() {
        var signOuts = 0
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"expired"}}"""))
        val api = ImageApi(server.url("/v1").toString(), "token", onUnauthorized = { signOuts++ })

        val error = assertThrows(ImageApi.ImageApiException::class.java) {
            api.generate("samosa-image-small", "a bicycle", "1024x1024")
        }

        // SamosaAuthInterceptor reports the 401; the error mapping must not report it again.
        assertEquals(1, signOuts)
        assertEquals(401, error.statusCode)
        assertEquals("Your session expired. Sign in again to generate images.", error.message)
    }
}
