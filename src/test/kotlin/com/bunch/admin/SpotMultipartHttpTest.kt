package com.bunch.admin

import com.bunch.global.image.R2TestServer
import com.fasterxml.jackson.databind.JsonNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.LinkedMultiValueMap
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import javax.imageio.ImageIO

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["management.server.port=0"])
@ActiveProfiles("test")
class SpotMultipartHttpTest : AdminIntegrationSupport() {
    @Autowired private lateinit var http: TestRestTemplate

    companion object {
        private val r2 = R2TestServer()

        @JvmStatic
        @DynamicPropertySource
        fun registerR2Properties(registry: DynamicPropertyRegistry) {
            registry.add("r2.endpoint") { r2.endpoint }
            registry.add("r2.bucket") { "bunch-test" }
            registry.add("r2.access-key-id") { "test-key" }
            registry.add("r2.secret-access-key") { "test-secret" }
        }

        @JvmStatic
        @AfterAll
        fun closeR2Server() = r2.close()
    }

    @AfterEach
    fun clean() {
        jdbc.update("DELETE FROM spot_drafts")
        jdbc.update("DELETE FROM image_assets WHERE object_key LIKE 'spots/%'")
    }

    // MockMvc bypasses the servlet multipart limits.
    @Test
    fun `four 10 MiB photos fit in one request including multipart headers`() {
        val png = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(40, 50, BufferedImage.TYPE_INT_RGB), "png", png)
        val file = object : ByteArrayResource(png.toByteArray().copyOf(10 * 1024 * 1024)) {
            override fun getFilename() = "spot.png"
        }
        val parts = LinkedMultiValueMap<String, Any>()
        parts.add("spot", HttpEntity(mapOf("mode" to "DRAFT"), HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
        }))
        repeat(4) { parts.add("photo", file) }
        val cookie = adminCookie()
        val headers = HttpHeaders().apply {
            contentType = MediaType.MULTIPART_FORM_DATA
            set(HttpHeaders.COOKIE, "${cookie.name}=${cookie.value}")
        }
        val result = http.postForEntity("/api/v1/admin/spots", HttpEntity(parts, headers), JsonNode::class.java)
        assertThat(result.statusCode.value()).isEqualTo(200)
        val data = result.body!!["data"]
        val paths = data["photoUrls"].map { URI(it.asText()).path }
        assertThat(paths).hasSize(4).doesNotHaveDuplicates()
        assertThat(URI(data["photoUrl"].asText()).path).isEqualTo(paths.first())
        assertThat(r2.requests.filter { it.method == "PUT" }.map { it.path }).isEqualTo(paths)
        paths.forEach { assertThat(r2.objects[it]?.contentType).isEqualTo("image/webp") }
    }
}
