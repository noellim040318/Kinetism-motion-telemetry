package com.kinetism.app

import android.content.Context
import com.kinetism.app.care.CareLog
import com.kinetism.app.demo.DemoRecords
import com.kinetism.app.demo.DemoSessionStore
import com.kinetism.app.demo.DemoViewer
import com.kinetism.app.demo.seedSamples
import com.kinetism.app.recording.EngineeringRecording
import com.kinetism.app.settings.AppearanceStore
import com.kinetism.app.settings.PrefsProfileCache
import com.kinetism.app.settings.SettingsStore
import com.kinetism.app.ui.session.LiveArms
import com.kinetism.data.backend.AuthState
import com.kinetism.data.backend.BackendConfig
import com.kinetism.data.backend.KinetismBackend
import com.kinetism.data.backend.SupabaseBackend
import com.kinetism.data.demo.DemoBackend
import com.kinetism.data.demo.DemoRole
import com.kinetism.data.demo.DemoWorldStore
import com.kinetism.data.local.KinetismDatabase
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.data.sync.SyncWorker
import com.kinetism.sensor.SensorHub
import com.kinetism.sensor.recording.AndroidRecordingClock
import com.kinetism.sensor.recording.FileRecordingSink
import com.kinetism.sensor.recording.RecordingController
import com.kinetism.sensor.recording.RecordingOwner
import com.kinetism.sensor.recording.RecordingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

/**
 * One signed-in world: a backend (real or demo) plus, once someone is signed in, the
 * repository over that person's own local database.
 */
class AppSession(
    val backend: KinetismBackend,
    private val context: Context,
    private val scope: CoroutineScope,
) {
    val isDemo: Boolean get() = backend.isDemo
    val authState: StateFlow<AuthState> get() = backend.authState

    /** Today's massage ticks: in memory for the demo, on this phone for a real account. */
    val careLog: CareLog = if (backend.isDemo) CareLog.inMemory() else CareLog.onPhone(context)

    private val repositories = mutableMapOf<String, KinetismRepository>()

    val repository: StateFlow<KinetismRepository?> =
        backend.authState
            .map { state -> (state as? AuthState.SignedIn)?.let { repositoryFor(it.userId) } }
            .stateIn(scope, SharingStarted.Eagerly, null)

    @Synchronized
    fun repositoryFor(userId: String): KinetismRepository = repositories.getOrPut(userId) {
        if (backend.isDemo) {
            lateinit var repo: KinetismRepository
            repo = KinetismRepository(backend, KinetismDatabase.inMemory(context), scope, { scope.launch { repo.flushOutbox() } })
            repo
        } else {
            KinetismRepository(backend, KinetismDatabase.forUser(context, userId), scope, { SyncWorker.enqueue(context) })
        }
    }

    suspend fun signOut() {
        (authState.value as? AuthState.SignedIn)?.let { repositoryFor(it.userId).clearSyncedCache() }
        careLog.clear()
        backend.signOut()
    }
}

/** Application-wide objects. Manual dependency injection: no reflection, no code generation. */
class AppContainer(
    private val context: Context,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore(context)
    val appearance = AppearanceStore(context)
    val profileCache = PrefsProfileCache(context)
    val backendConfig = BackendConfig(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_PUBLISHABLE_KEY)
    val sensorHub: SensorHub by lazy { SensorHub(context, scope) }

    /** The patient's live arm, kept across screens so the calibration survives navigation. */
    val liveArms: LiveArms by lazy { LiveArms(sensorHub) }

    /**
     * The application's one research recorder. Disabled by default: only
     * [engineeringRecording] enables it, and a release build never can.
     */
    val recording: RecordingController by lazy {
        val appContext = context.applicationContext
        RecordingController(
            parentScope = scope,
            policy = RecordingPolicy(debuggableBuild = BuildConfig.DEBUG),
            appVersion = BuildConfig.VERSION_NAME,
            newSink = { FileRecordingSink.inAppStorage(appContext) },
            clock = AndroidRecordingClock,
        )
    }

    /** The debug engineering switch that feeds [recording] from the simulator. */
    val engineeringRecording: EngineeringRecording by lazy {
        val appContext = context.applicationContext
        EngineeringRecording(
            available = BuildConfig.DEBUG,
            scope = scope,
            hub = { sensorHub },
            createController = { recording },
            demoAccount = {
                (demo.value?.authState?.value as? AuthState.SignedIn)?.let { RecordingOwner(it.userId, isDemo = true) }
            },
            findFiles = { FileRecordingSink.findInAppStorage(appContext, it) },
        )
    }

    val serverConfigured: Boolean get() = backendConfig.isConfigured

    private val realSession: AppSession? by lazy {
        if (serverConfigured) AppSession(SupabaseBackend(context, backendConfig, scope, profileCache), context, scope) else null
    }

    /** The demo's fictional records on this phone; a real account never reads or writes them. */
    private val demoDirectory: File get() = File(context.filesDir, "physio_demo")
    private val demoWorld by lazy { DemoWorldStore(File(demoDirectory, "world.json")) }
    val demoRecords by lazy { DemoRecords(File(demoDirectory, "records.json")) }
    val demoSessions by lazy { DemoSessionStore(File(demoDirectory, "sessions")) }

    /** Who is using the demo now, or null outside it. */
    fun demoViewer(): DemoViewer? = (demo.value?.authState?.value as? AuthState.SignedIn)?.let {
        DemoViewer(it.userId, it.profile?.isPhysio == true, demoWorld.assignedTo(it.userId), demoWorld.patientOf(it.userId))
    }

    /** The demo patient the next switch to the patient role opens: the one last looked at. */
    var demoPatientId: String? = null

    /** Adds whichever sample recordings are missing; returns how many. */
    fun restoreSamples(): Int = seedSamples(demoSessions, File(demoDirectory, "sessions"))

    private val demo = MutableStateFlow<AppSession?>(null)
    private var demoScope: CoroutineScope? = null

    /** The active session: the demo while it runs, otherwise the real server (if this build has one). */
    val session: StateFlow<AppSession?> =
        demo
            .map { it ?: realSession }
            .stateIn(scope, SharingStarted.Eagerly, realSession)

    val inDemo: StateFlow<Boolean> = demo.map { it != null }.stateIn(scope, SharingStarted.Eagerly, false)

    @OptIn(ExperimentalCoroutinesApi::class)
    val authState: StateFlow<AuthState> =
        session
            .flatMapLatest { it?.authState ?: flowOf(AuthState.SignedOut) }
            .stateIn(scope, SharingStarted.Eagerly, AuthState.Loading)

    @OptIn(ExperimentalCoroutinesApi::class)
    val repository: StateFlow<KinetismRepository?> =
        session
            .flatMapLatest { it?.repository ?: flowOf(null) }
            .stateIn(scope, SharingStarted.Eagerly, null)

    fun startDemo(role: DemoRole) {
        engineeringRecording.accountChanged()
        demoScope?.cancel()
        val demoJobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        demoScope = demoJobs
        runCatching { seedSamples(demoSessions, File(demoDirectory, "sessions"), onlyFirstTime = true) }
        demo.value = AppSession(DemoBackend(role, store = demoWorld, patientId = demoPatientId), context, demoJobs)
    }

    fun exitDemo() {
        // Before the account goes away, not from a state flow that might merge two changes.
        engineeringRecording.accountChanged()
        demo.value = null
        demoScope?.cancel()
        demoScope = null
        sensorHub.disconnect()
    }

    /** The signed-in real user's repository, for background upload work (never the demo). */
    fun realRepository(): KinetismRepository? {
        val real = realSession ?: return null
        val state = real.authState.value as? AuthState.SignedIn ?: return null
        return real.repositoryFor(state.userId)
    }

    /** The real backend, for push-token registration (never the demo). */
    fun realBackend(): KinetismBackend? = realSession?.backend
}
