package com.dsh.t.remote.filetransfer

import com.dsh.t.remote.dsh.HttpTransportResponse
import com.dsh.t.remote.ui.normalizeSelectedImage
import com.dsh.t.remote.ui.readJpegExifOrientation
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DshImageIntakeTest {
    @Test
    fun parsesOptionalImageIntakePolicy() {
        val policy = JSONObject(
            """
            {
              "version": 1,
              "mode": "auto-fit",
              "modelAcceptsImages": true,
              "acceptedMediaTypes": ["image/png", "image/jpeg"],
              "sourceMaxMessageBytes": 536870912,
              "sourceMaxDimension": 65535,
              "target": {
                "maxImageBytes": 3670016,
                "maxImagesPerMessage": 20,
                "maxMessageImageBytes": 104857600,
                "maxImagePixels": 40000000,
                "maxImageDimension": 2000
              },
              "policyFingerprint": "policy-1"
            }
            """.trimIndent(),
        ).parseImageIntakeOrNull()

        assertThat(policy).isNotNull
        assertThat(policy?.mode).isEqualTo("auto-fit")
        assertThat(policy?.modelAcceptsImages).isTrue
        assertThat(policy?.acceptedMediaTypes).containsExactlyInAnyOrder("image/png", "image/jpeg")
        assertThat(policy?.sourceMaxMessageBytes).isEqualTo(536870912)
        assertThat(policy?.sourceMaxDimension).isEqualTo(65535)
        assertThat(policy?.target?.maxImageBytes).isEqualTo(3670016)
        assertThat(policy?.policyFingerprint).isEqualTo("policy-1")
    }

    @Test
    fun fileTransferDescribeExposesImageIntakePolicy() {
        runBlocking {
            val transport = object : FileTransferTransport {
                override suspend fun execute(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: FileTransferRequestBody?,
                ): HttpTransportResponse = HttpTransportResponse(
                    statusCode = 200,
                    body = """
                    {"protocolVersion":2,"chunkSize":4194304,"maxFileBytes":1073741824,
                     "imageIntake":{"version":1,"mode":"auto-fit","modelAcceptsImages":false,
                     "acceptedMediaTypes":["image/png"],"sourceMaxMessageBytes":536870912,
                     "sourceMaxDimension":65535,"target":{"maxImageBytes":3670016,
                     "maxImagesPerMessage":20,"maxMessageImageBytes":104857600,
                     "maxImagePixels":40000000,"maxImageDimension":2000},
                     "policyFingerprint":"policy-2"}}
                    """.trimIndent(),
                )
            }

            val description = DshFileTransferV2Client(transport).describe("session-1")

            assertThat(description.imageIntake?.modelAcceptsImages).isFalse
            assertThat(description.imageIntake?.policyFingerprint).isEqualTo("policy-2")
        }
    }

    @Test
    fun malformedOptionalImageIntakeFallsBackToLegacyLimits() {
        val policy = JSONObject("""{"version":1,"mode":"auto-fit"}""").parseImageIntakeOrNull()

        assertThat(policy).isNull()
    }

    @Test
    fun parserRejectsUnknownVersionsAndTreatsEmptyMediaTypesAsDenyAll() {
        val unsupported = JSONObject(
            """{"version":2,"mode":"auto-fit","modelAcceptsImages":true,"acceptedMediaTypes":["image/png"],"sourceMaxMessageBytes":100,"sourceMaxDimension":100,"target":{"maxImageBytes":10,"maxImagesPerMessage":1,"maxMessageImageBytes":10,"maxImagePixels":100,"maxImageDimension":10},"policyFingerprint":"p"}""",
        ).parseImageIntakeOrNull()
        assertThat(unsupported).isNull()

        val denyAll = JSONObject(
            """{"version":1,"mode":"auto-fit","modelAcceptsImages":true,"acceptedMediaTypes":[],"sourceMaxMessageBytes":100,"sourceMaxDimension":100,"target":{"maxImageBytes":10,"maxImagesPerMessage":1,"maxMessageImageBytes":10,"maxImagePixels":100,"maxImageDimension":10},"policyFingerprint":"p"}""",
        ).parseImageIntakeOrNull()
        assertThat(denyAll).isNotNull
        assertThat(denyAll?.modelAcceptsImages).isFalse
        assertThat(denyAll?.acceptedMediaTypes).isEmpty()
    }

    @Test
    fun jpegExifOrientationIsReadBeforeLegacyDecode() {
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x22,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0x00, 0x00,
            'I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00,
            0x08, 0x00, 0x00, 0x00,
            0x01, 0x00,
            0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x06, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0xFF.toByte(), 0xD9.toByte(),
        )
        assertThat(readJpegExifOrientation(jpeg)).isEqualTo(6)
    }

    @Test
    fun normalizedImageCarriesDimensionsAndPolicyFingerprint() {
        val normalized = normalizeSelectedImage(
            bytes = testPng(120, 80),
            mediaType = "image/png",
            maxBytes = 200_000,
            maxDimension = 2_000,
            maxPixels = 40_000_000,
            policyFingerprint = "policy-1",
        )

        assertThat(normalized.mediaType).isEqualTo("image/png")
        assertThat(normalized.width).isEqualTo(120)
        assertThat(normalized.height).isEqualTo(80)
        assertThat(normalized.policyFingerprint).isEqualTo("policy-1")
        assertThat(normalized.adapted).isFalse
    }

    private fun testPng(width: Int, height: Int): ByteArray = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888).let { bitmap ->
        java.io.ByteArrayOutputStream().use { output ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }
}
