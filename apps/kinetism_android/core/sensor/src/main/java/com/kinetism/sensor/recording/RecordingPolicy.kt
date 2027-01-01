package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.sensor.Source
import java.util.UUID

/** What an engineer deliberately allows to be recorded. Nothing is allowed until one is chosen. */
enum class EngineeringScope {
    /** Synthetic data: the built-in simulator only. */
    SIMULATOR_ONLY,

    /**
     * The Bluetooth sensors only, worn by someone who is not a patient or research participant.
     * Choosing this is the engineer's statement that this is so; a demo account alone is not.
     */
    NON_PARTICIPANT_HARDWARE,
}

/** The signed-in account. Local only: it never appears in controller state or in an export. */
data class RecordingOwner(
    val accountRef: String,
    val isDemo: Boolean,
) {
    init {
        require(accountRef.isNotBlank()) { "owner account reference must not be blank" }
    }

    override fun toString(): String = "RecordingOwner(accountRef=<hidden>, isDemo=$isDemo)"
}

/**
 * A request for an explicit engineering recording. It carries no participant, assessment,
 * consent or calibration: the controller records none of those.
 */
data class EngineeringRecordingRequest(
    val source: Source,
    /** Never needed: the source decides the origin. A request for research or care data is refused. */
    val requestedOrigin: DataOrigin? = null,
    val movement: Movement? = null,
    val side: Side? = null,
    val parentSessionId: UUID? = null,
)

enum class RecordingRejection {
    DISPOSED,
    BUILD_NOT_ELIGIBLE,
    NOT_ENABLED,
    RESEARCH_NOT_AVAILABLE,
    CLINICAL_CAPTURE_NOT_AVAILABLE,
    NO_OWNER,
    DEMO_ACCOUNT_REQUIRED,
    MODE_MISMATCH,
    NOT_FOREGROUND,
    UNSUPPORTED_SOURCE,
    SOURCE_MISMATCH,
    HARDWARE_NOT_APPROVED,

    /** Another recording is starting, running or still being finalized. */
    BUSY,

    /** The account, source, foreground state or enablement changed, or the start was cancelled. */
    START_INVALIDATED,
    SINK_OPEN_FAILED,
    OUTPUT_UNAVAILABLE,
}

/**
 * Decides whether an engineering recording may start. [debuggableBuild] is fixed when the app
 * builds its controller, so no request can lift the release restriction.
 */
class RecordingPolicy(
    private val debuggableBuild: Boolean,
) {
    val allowsEngineering: Boolean get() = debuggableBuild

    /** Null when [request] is allowed. */
    fun refusal(
        request: EngineeringRecordingRequest,
        scope: EngineeringScope?,
        owner: RecordingOwner?,
        foreground: Boolean,
        activeSource: Source,
    ): RecordingRejection? = when {
        !debuggableBuild -> RecordingRejection.BUILD_NOT_ELIGIBLE

        request.requestedOrigin == DataOrigin.AUTHORIZED_RESEARCH -> RecordingRejection.RESEARCH_NOT_AVAILABLE

        request.requestedOrigin == DataOrigin.ROUTINE_CLINICAL_CARE -> RecordingRejection.CLINICAL_CAPTURE_NOT_AVAILABLE

        scope == null -> RecordingRejection.NOT_ENABLED

        owner == null -> RecordingRejection.NO_OWNER

        !owner.isDemo -> RecordingRejection.DEMO_ACCOUNT_REQUIRED

        !foreground -> RecordingRejection.NOT_FOREGROUND

        request.source != Source.SIMULATOR && request.source != Source.BLUETOOTH -> RecordingRejection.UNSUPPORTED_SOURCE

        request.source != activeSource -> RecordingRejection.SOURCE_MISMATCH

        request.source == Source.BLUETOOTH && scope != EngineeringScope.NON_PARTICIPANT_HARDWARE -> RecordingRejection.HARDWARE_NOT_APPROVED

        request.source == Source.SIMULATOR && scope != EngineeringScope.SIMULATOR_ONLY -> RecordingRejection.MODE_MISMATCH

        else -> null
    }

    /** The origin follows the source; a caller cannot choose it. */
    fun originFor(source: Source): DataOrigin = if (source == Source.SIMULATOR) DataOrigin.SYNTHETIC else DataOrigin.ENGINEERING_TEST
}
