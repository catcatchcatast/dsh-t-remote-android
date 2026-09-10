package com.dsh.t.remote.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import com.dsh.t.remote.model.DshHistoryEntry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class DshGoalAndImageImportTest {
    @Test
    fun goalProjectionParser_readsGoalPayload() {
        val projection = parseGoalProjection(
            available = true,
            projection = JSONObject(
                """{"goal":{"id":"goal-1","revision":2,"objective":"Ship the native client","phase":"active","maxGoalRounds":16},"roundsStarted":3,"createdAt":1,"updatedAt":2}""",
            ),
        )

        assertTrue(projection.available)
        assertEquals("goal-1", projection.id)
        assertEquals(2, projection.revision)
        assertEquals("Ship the native client", projection.objective)
    }

    @Test
    fun sessionProjection_readsGoalFromHostValues() {
        val projection = parseSessionProjection(
            """{"values":{"goal":{"goal":{"id":"goal-1","revision":2,"objective":"Ship the native client","phase":"active","maxGoalRounds":16},"roundsStarted":3,"createdAt":1,"updatedAt":2}}}""",
        )

        assertTrue(projection.goal.available)
        assertEquals("Ship the native client", projection.goal.objective)
        assertEquals("active", projection.goal.phase)
        assertEquals(3, projection.goal.roundsStarted)
        assertEquals(16, projection.goal.maxGoalRounds)
        assertTrue(projection.goal.shouldShowGoalDock())
    }

    @Test
    fun goalDockHidesOnlyMissingAndCompletedGoals() {
        assertFalse(DshGoalProjectionUi().shouldShowGoalDock())
        assertFalse(DshGoalProjectionUi(available = true, phase = "active").shouldShowGoalDock())
        assertFalse(
            DshGoalProjectionUi(available = true, id = "g", objective = "Done", phase = "complete")
                .shouldShowGoalDock(),
        )
        assertTrue(
            DshGoalProjectionUi(available = true, id = "g", objective = "Keep working", phase = "active")
                .shouldShowGoalDock(),
        )
    }

    @Test
    fun sessionProjection_distinguishesAvailableGoalWithoutCurrentGoal() {
        val projection = parseSessionProjection("""{"values":{"goal":null}}""")

        assertTrue(projection.goal.available)
        assertNull(projection.goal.objective)
        assertNull(projection.goal.phase)
    }

    @Test
    fun sessionProjection_appliesGoalChangeAndClearInServerOrder() {
        val active = reduceSessionProjection(
            SessionProjectionUi(),
            DshHistoryEntry(
                eventJson = """{"seq":20,"type":"goal/change","data":{"kind":"goal/change","version":1,"operation":"create","goal":{"id":"goal-1","revision":1,"objective":"Finish validation","phase":"active","maxGoalRounds":8},"roundsStarted":0,"createdAt":1,"updatedAt":1}}""",
                viewJson = null,
            ),
        )

        assertTrue(active.goal.available)
        assertEquals("Finish validation", active.goal.objective)
        assertEquals("active", active.goal.phase)

        val cleared = reduceSessionProjection(
            active,
            DshHistoryEntry(
                eventJson = """{"seq":21,"type":"goal/change","data":{"kind":"goal/change","version":1,"operation":"clear","goal":null,"roundsStarted":0,"createdAt":1,"updatedAt":2}}""",
                viewJson = null,
            ),
        )

        assertTrue(cleared.goal.available)
        assertNull(cleared.goal.objective)
        assertNull(cleared.goal.phase)
    }

    @Test
    fun selectedImage_resolvesMissingMimeTypeFromPngSignature() {
        val png = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )

        assertEquals("image/png", resolveSelectedImageMediaType(null, png))
        assertEquals("image/png", resolveSelectedImageMediaType("image/*", png))
    }

    @Test
    fun selectedImage_readerStopsAtHardLimit() {
        val result = runCatching {
            readSelectedImageBytes(ByteArrayInputStream(ByteArray(9)), maxBytes = 8)
        }

        assertTrue(result.exceptionOrNull() is SelectedImageTooLargeException)
        assertFalse(result.isSuccess)
    }

    @Test
    fun selectedImage_normalizesOversizedDimensionsToHostLimits() {
        val source = Bitmap.createBitmap(1_080, 2_400, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream().also { source.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

        val normalized = normalizeSelectedImage(
            bytes = encoded,
            mediaType = "image/png",
            maxBytes = 200_000,
            maxDimension = 1_536,
            maxPixels = 2_000_000,
        )
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(normalized.bytes, 0, normalized.bytes.size, bounds)

        assertTrue(bounds.outWidth <= 1_536)
        assertTrue(bounds.outHeight <= 1_536)
        assertTrue(bounds.outWidth.toLong() * bounds.outHeight <= 2_000_000)
        assertTrue(normalized.bytes.size <= 200_000)
    }

    @Test
    fun selectedImage_rejectsAnimatedGifEvenWhenBytesAlreadyFit() {
        val animatedGif = java.util.Base64.getDecoder().decode(
            "R0lGODlhAgACAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACgAAACwAAAAAAgACAAAIBgABCAQQEAAh+QQBCgABACwAAAAAAgACAIEAAP8AAAAAAAAAAAAIBgABCAQQEAA7",
        )
        val result = runCatching {
            normalizeSelectedImage(
                bytes = animatedGif,
                mediaType = "image/gif",
                maxBytes = 200_000,
                maxDimension = 2_000,
                maxPixels = 40_000_000,
            )
        }
        assertTrue(result.exceptionOrNull() is SelectedImageAnimatedException)
    }

    @Test
    fun selectedImage_stagesThroughFileAndAlwaysDeletesTemporarySource() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.cacheDir, "selected-image-staging-test").also {
            it.deleteRecursively()
            it.mkdirs()
        }
        val source = Bitmap.createBitmap(1_080, 2_400, Bitmap.Config.ARGB_8888)
        val encoded = ByteArrayOutputStream().also { source.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        source.recycle()

        var stagedOnSuccess: File? = null
        val normalized = withStagedSelectedImage(
            ByteArrayInputStream(encoded),
            directory,
            MAX_SELECTED_IMAGE_SOURCE_BYTES.toLong(),
        ) { staged ->
            stagedOnSuccess = staged
            assertTrue(staged.isFile)
            normalizeSelectedImage(
                file = staged,
                declaredMediaType = "image/png",
                maxBytes = 200_000,
                maxDimension = 2_000,
                maxPixels = 4_000_000,
            )
        }
        assertFalse(stagedOnSuccess!!.exists())
        assertTrue(normalized.bytes.size <= 200_000)

        var stagedOnFailure: File? = null
        val failure = runCatching {
            withStagedSelectedImage(ByteArrayInputStream(encoded), directory, encoded.size.toLong()) { staged ->
                stagedOnFailure = staged
                throw IOException("test failure")
            }
        }
        assertTrue(failure.isFailure)
        assertFalse(stagedOnFailure!!.exists())
        directory.deleteRecursively()
    }
}
