package com.kinetism.app.ui.games

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.kinetism.data.backend.KinetismBackend
import com.kinetism.data.local.KinetismDatabase
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.domain.game.Mode
import com.kinetism.domain.model.GameLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a finished round leaves on the phone: the app's repository writing to a real SQLite file
 * through Room, read back by a second database instance. No server: any backend call fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GameResultPersistenceTest : GameRig() {
    private val account = "persistence-test-${UUID.randomUUID()}"

    private fun repository(): KinetismRepository {
        val backend =
            Proxy.newProxyInstance(KinetismBackend::class.java.classLoader, arrayOf(KinetismBackend::class.java)) { _, method, _ ->
                error("no server in this test: ${method.name}")
            } as KinetismBackend
        val context = ApplicationProvider.getApplicationContext<Context>()
        return KinetismRepository(backend, KinetismDatabase.forUser(context, account), CoroutineScope(Dispatchers.Unconfined), {})
    }

    private val writer by lazy { repository() }

    private fun stored(): List<GameSessionRow> = runBlocking { repository().gameSessions(patient.id).first() }

    private fun round(
        level: GameLevel,
        reps: Int = 1,
        warmup: Boolean = false,
        isDemo: Boolean = true,
    ) = Round(level, warmup, reps, isDemo, writer::saveGameSession)

    /** Waits for the database write behind the result card. */
    private fun Round.savedResult(): RoundResult {
        repeat(500) {
            val result = assertNotNull(session.result)
            if (result.save != SaveState.Saving) return result
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        error("the round was never saved")
    }

    private fun GameSessionRow.points() = assertNotNull(results["points"]).jsonPrimitive.long

    /** The one stored row, which must say what the card says and be what would be uploaded. */
    private fun Round.storedRow(): GameSessionRow {
        val card = savedResult()
        assertEquals(SaveState.Saved, card.save)
        val row = stored().single()
        assertEquals(card.clientId, row.clientId)
        assertEquals(card.scorePercent, row.gameScore)
        assertEquals(card.reps, row.reps)
        assertEquals(card.cleanReps, row.cleanReps)
        assertEquals(game.points(), row.points())
        assertEquals(MeasurementRow.DATA_SOURCE_SIMULATOR, row.dataSource)
        val queued = runBlocking { repository().outboxItems.first().single() }
        assertEquals(row, Json { ignoreUnknownKeys = true }.decodeFromString(GameSessionRow.serializer(), queued.payload))
        return row
    }

    @Test
    fun aCompleteReachRoundIsStoredAsPlayed() {
        val round = round(GameLevel.SUPINE)
        round.until { session.result != null }
        val row = round.storedRow()
        assertEquals(100.0, row.gameScore)
        assertEquals(1, row.reps)
        assertEquals(1, row.cleanReps)
        assertEquals(40L, row.points())
    }

    @Test
    fun pointsEarnedBeforeTheForearmWasLostAreStoredAndNoMore() {
        val round = round(GameLevel.SUPINE)
        round.until { reach.hits == 2 }
        sensors = Sensors.UPPER_ONLY
        round.play(40.0)
        assertNull(round.session.result)
        assertTrue(stored().isEmpty())
        round.session.skip()
        val row = round.storedRow()
        assertEquals(50.0, row.gameScore)
        assertEquals(20L, row.points())
        assertEquals(0, row.reps)
    }

    @Test
    fun aReachRoundWithoutAForearmIsStoredEmpty() {
        for (missing in listOf(Sensors.UPPER_ONLY, Sensors.FOREARM_ONLY, Sensors.SILENT)) {
            val round = round(GameLevel.SUPINE)
            round.session.autoPlay = false
            round.arm.simSetAngles(elevationDeg = 36.0, planeDeg = 90.0, elbowDeg = 90.0)
            round.play(0.5)
            sensors = missing
            // The upper arm points at the first target; only a fabricated wrist could be on it.
            round.play(60.0)
            assertNull(round.session.result, missing.name)
            round.session.skip()
            val card = round.savedResult()
            val row = stored().single { it.clientId == card.clientId }
            assertEquals(0.0, row.gameScore, missing.name)
            assertEquals(0, row.reps)
            assertEquals(0, row.cleanReps)
            assertEquals(0L, row.points())
            assertEquals(0.0, assertNotNull(row.results["completion_percent"]).jsonPrimitive.double)
            sensors = Sensors.BOTH
        }
        assertEquals(3, stored().size)
    }

    @Test
    fun aDiagonalWithoutAForearmIsStoredEmpty() {
        for (level in listOf(GameLevel.PNF_D1, GameLevel.PNF_D2)) {
            val round = round(level)
            sensors = Sensors.UPPER_ONLY
            round.play(30.0)
            assertNull(round.session.result)
            round.session.skip()
            val card = round.savedResult()
            val row = stored().single { it.clientId == card.clientId }
            assertEquals(0.0, row.gameScore, level.name)
            assertEquals(0, row.reps)
            assertEquals(0L, row.points())
            sensors = Sensors.BOTH
        }
    }

    @Test
    fun aDiagonalRepEarnedBeforeTheForearmWasLostIsStored() {
        val round = round(GameLevel.PNF_D1, reps = 2)
        val pnf = assertIs<Mode.Pnf3d>(round.game.mode).round
        round.until { pnf.scoredReps() == 1 }
        val score = round.game.finalScore()
        val points = pnf.points
        assertTrue(score > 0.0 && points > 0L)
        sensors = Sensors.UPPER_ONLY
        round.play(30.0)
        round.session.skip()
        val row = round.storedRow()
        assertEquals(score, row.gameScore)
        assertEquals(points, row.points())
        assertEquals(1, row.reps)
    }

    @Test
    fun aWarmUpAndTheSimulatorOutsideTheDemoStoreNothing() {
        val apple = round(GameLevel.APPLE_TRACE, warmup = true)
        apple.until { tracer.next > 5 }
        sensors = Sensors.UPPER_ONLY
        apple.play(1.0)
        val score = apple.tracer.score()
        apple.play(20.0)
        assertEquals(score, apple.tracer.score())
        repeat(3) {
            apple.session.skip()
            apple.play(2.0)
        }
        assertIs<SaveState.NotSaved>(assertNotNull(apple.session.result).save)
        sensors = Sensors.BOTH

        val real = round(GameLevel.SUPINE, isDemo = false)
        real.until { session.result != null }
        assertIs<SaveState.NotSaved>(assertNotNull(real.session.result).save)

        assertTrue(stored().isEmpty())
        assertEquals(0, runBlocking { repository().pendingUploads() })
    }
}
