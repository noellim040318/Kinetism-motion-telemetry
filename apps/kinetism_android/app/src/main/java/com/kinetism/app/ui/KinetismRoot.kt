package com.kinetism.app.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.kinetism.app.AppContainer
import com.kinetism.app.AppSession
import com.kinetism.app.demo.FunctionalTasks
import com.kinetism.app.reports.ReportScreen
import com.kinetism.app.ui.auth.AuthFlow
import com.kinetism.app.ui.auth.ClaimInviteScreen
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.app.ui.common.LocalDemo
import com.kinetism.app.ui.common.LocalEdgeLine
import com.kinetism.app.ui.demo.ExerciseHistoryScreen
import com.kinetism.app.ui.demo.OutcomeSessionScreen
import com.kinetism.app.ui.demo.OutcomesScreen
import com.kinetism.app.ui.demo.ProgrammeScreen
import com.kinetism.app.ui.demo.ReplayScreen
import com.kinetism.app.ui.demo.TaskScreen
import com.kinetism.app.ui.games.PlayScreen
import com.kinetism.app.ui.nav.AssessRoute
import com.kinetism.app.ui.nav.ConfirmGradeRoute
import com.kinetism.app.ui.nav.ConnectSensorRoute
import com.kinetism.app.ui.nav.HistoryRoute
import com.kinetism.app.ui.nav.MassageRoute
import com.kinetism.app.ui.nav.NewPatientRoute
import com.kinetism.app.ui.nav.NewPlanRoute
import com.kinetism.app.ui.nav.NotificationsRoute
import com.kinetism.app.ui.nav.OutcomeSessionRoute
import com.kinetism.app.ui.nav.OutcomesRoute
import com.kinetism.app.ui.nav.PatientDetailRoute
import com.kinetism.app.ui.nav.PatientHomeRoute
import com.kinetism.app.ui.nav.PatientProgressRoute
import com.kinetism.app.ui.nav.PhysioHomeRoute
import com.kinetism.app.ui.nav.PlanReviewRoute
import com.kinetism.app.ui.nav.PlansRoute
import com.kinetism.app.ui.nav.PlayRoute
import com.kinetism.app.ui.nav.ProgrammeRoute
import com.kinetism.app.ui.nav.ProgressRoute
import com.kinetism.app.ui.nav.ReplayAtRoute
import com.kinetism.app.ui.nav.ReplayRoute
import com.kinetism.app.ui.nav.ReportRoute
import com.kinetism.app.ui.nav.SettingsRoute
import com.kinetism.app.ui.notifications.NotificationsScreen
import com.kinetism.app.ui.patient.MassageScreen
import com.kinetism.app.ui.patient.PatientHomeScreen
import com.kinetism.app.ui.patient.PlansScreen
import com.kinetism.app.ui.patient.visiblePlans
import com.kinetism.app.ui.physio.ConfirmGradeScreen
import com.kinetism.app.ui.physio.NewPatientScreen
import com.kinetism.app.ui.physio.NewPlanScreen
import com.kinetism.app.ui.physio.PatientDetailScreen
import com.kinetism.app.ui.physio.PhysioHomeScreen
import com.kinetism.app.ui.physio.PlanReviewScreen
import com.kinetism.app.ui.progress.ProgressScreen
import com.kinetism.app.ui.session.AssessScreen
import com.kinetism.app.ui.session.ConnectSensorScreen
import com.kinetism.app.ui.settings.SettingsScreen
import com.kinetism.data.backend.AuthState
import com.kinetism.data.model.PatientRow
import com.kinetism.data.model.PlanRow
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.KinTabBar
import com.kinetism.ui.components.LoadingBox
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.TabItem
import com.kinetism.ui.components.Tone
import com.kinetism.ui.icons.KinIcons
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.launch
import java.time.Instant

/** Root: authentication, then the patient or physiotherapist app by role. */
@Composable
fun KinetismRoot(
    container: AppContainer,
    deepLink: String? = null,
    onDeepLinkHandled: () -> Unit = {},
) {
    val session by container.session.collectAsStateWithLifecycle()
    val auth by container.authState.collectAsStateWithLifecycle()
    val repository by container.repository.collectAsStateWithLifecycle()
    val inDemo by container.inDemo.collectAsStateWithLifecycle()

    CompositionLocalProvider(LocalDemo provides inDemo) {
        val s = session
        when (val a = auth) {
            AuthState.Loading -> LoadingBox(text = "Starting Kinetism…")
            AuthState.SignedOut -> AuthFlow(backend = s?.backend, onStartDemo = container::startDemo)
            is AuthState.SignedIn -> {
                val repo = repository
                if (s == null || repo == null) {
                    LoadingBox()
                } else {
                    // A new demo account starts its screens afresh.
                    key(a.userId) { SignedIn(container, s, repo, a, DeepLink(deepLink, onDeepLinkHandled)) }
                }
            }
        }
    }
}

@Composable
private fun SignedIn(
    container: AppContainer,
    session: AppSession,
    repository: KinetismRepository,
    auth: AuthState.SignedIn,
    deepLink: DeepLink,
) {
    val scope = rememberCoroutineScope()
    var refreshed by remember(auth.userId) { mutableStateOf(false) }
    LaunchedEffect(auth.userId) {
        repository.refresh()
        refreshed = true
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) {
        repository.startRealtime(auth.userId)
        // The first refresh runs in the LaunchedEffect above; later starts catch up.
        if (refreshed) scope.launch { repository.refresh() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { repository.stopRealtime() }

    val signOut: () -> Unit = {
        scope.launch {
            container.sensorHub.disconnect()
            if (session.isDemo) container.exitDemo() else session.signOut()
        }
    }
    val profile = auth.profile
    when {
        profile == null && !refreshed -> LoadingBox(text = "Loading your account…")
        profile == null ->
            KScaffold(title = "Kinetism") {
                Banner("Your account could not be loaded. Check the internet connection and try again.", tone = Tone.WARN)
                PrimaryButton("Try again", { scope.launch { repository.refresh() } })
                QuietButton("Sign out", signOut)
            }
        profile.isPhysio -> PhysioApp(PhysioDeps(container, session, repository, auth.userId, profile), signOut, deepLink)
        else -> {
            val own by repository.ownPatient(auth.userId).collectAsStateWithLifecycle(initialValue = null)
            val patient = own
            when {
                patient != null -> PatientApp(PatientDeps(container, session, repository, auth.userId, patient), signOut, deepLink)
                !refreshed -> LoadingBox(text = "Loading your plan…")
                else -> ClaimInviteScreen(repository, profile.fullName, signOut)
            }
        }
    }
}

@Composable
private fun PatientApp(
    deps: PatientDeps,
    signOut: () -> Unit,
    deepLink: DeepLink,
) {
    val nav = rememberNavController()
    val actions =
        remember(nav) {
            PatientNav(
                toConnectSensor = { nav.navigate(ConnectSensorRoute) { launchSingleTop = true } },
                toAssess = { nav.navigate(AssessRoute(it)) },
                toPlay = { nav.navigate(PlayRoute(it)) },
                toMassage = { nav.navigate(MassageRoute(it)) },
                toPlans = { nav.switchTab(PlansRoute, ::patientTab) },
                toProgress = { nav.switchTab(ProgressRoute, ::patientTab) },
                toNotifications = { nav.navigate(NotificationsRoute) { launchSingleTop = true } },
                toSettings = { nav.switchTab(SettingsRoute, ::patientTab) },
                toReport = { nav.navigate(ReportRoute(deps.patient.id)) },
                toOutcomes = { nav.navigate(OutcomesRoute(deps.patient.id)) },
                back = { nav.popBackStack() },
            )
        }
    LaunchedEffect(deepLink.target) {
        when (deepLink.target) {
            DEEP_LINK_PLANS -> actions.toPlans()
            DEEP_LINK_NOTIFICATIONS -> actions.toNotifications()
        }
        if (deepLink.target != null) deepLink.handled()
    }
    val appearance by deps.container.appearance.prefsFlow.collectAsStateWithLifecycle()
    val entry by nav.currentBackStackEntryAsState()
    CompositionLocalProvider(LocalEdgeLine provides appearance.edgeLine) {
        TabShell(
            tabs = PATIENT_TABS,
            selected = patientTab(entry?.destination),
            onSelect = { key ->
                when (key) {
                    TAB_TODAY -> nav.switchTab(PatientHomeRoute, ::patientTab)
                    TAB_EXERCISES -> actions.toPlans()
                    TAB_PROGRESS -> actions.toProgress()
                    TAB_ME -> actions.toSettings()
                }
            },
        ) { modifier -> PatientNavHost(nav, deps, actions, signOut, modifier) }
    }
}

@Composable
private fun PatientNavHost(
    nav: NavHostController,
    deps: PatientDeps,
    actions: PatientNav,
    signOut: () -> Unit,
    modifier: Modifier,
) {
    NavHost(nav, startDestination = PatientHomeRoute, modifier = modifier) {
        composable<PatientHomeRoute> { PatientHomeScreen(deps, actions) }
        composable<ConnectSensorRoute> { ConnectSensorScreen(deps, onBack = actions.back, onConnected = actions.back) }
        composable<AssessRoute> { entry ->
            AssessScreen(deps, entry.toRoute<AssessRoute>().movement, onBack = actions.back, onConnectSensor = actions.toConnectSensor, onDone = actions.back)
        }
        composable<PlayRoute> { entry -> ExerciseRouter(deps, entry.toRoute<PlayRoute>().planItemId, onBack = actions.back, onConnectSensor = actions.toConnectSensor) }
        composable<MassageRoute> { entry -> MassageScreen(deps, entry.toRoute<MassageRoute>().massage, onBack = actions.back) }
        composable<PlansRoute> { PlansScreen(deps, onBack = null, onPlay = actions.toPlay, onAssess = actions.toAssess) }
        composable<ProgressRoute> {
            ProgressScreen(
                deps.repository,
                deps.patient,
                physioView = false,
                onBack = null,
                onReport = actions.toReport,
                onOutcomes = actions.toOutcomes.takeIf { deps.isDemo },
            )
        }
        composable<OutcomesRoute> {
            OutcomesScreen(deps.container, deps.patient.id, onSession = { nav.navigate(OutcomeSessionRoute(deps.patient.id, it)) }, onBack = actions.back)
        }
        composable<OutcomeSessionRoute> { entry ->
            val route = entry.toRoute<OutcomeSessionRoute>()
            OutcomeSessionScreen(deps.container, deps.patient.id, route.sessionId, onReplay = null, onBack = actions.back)
        }
        composable<NotificationsRoute> { NotificationsScreen(deps.repository, onBack = actions.back, onOpenPlan = { actions.toPlans() }) }
        composable<SettingsRoute> {
            SettingsScreen(deps.container, deps.session, deps.repository, deps.patient, onBack = null, onSignOut = signOut, onConnectSensor = actions.toConnectSensor)
        }
        composable<ReportRoute> { entry -> ReportScreen(deps.repository, entry.toRoute<ReportRoute>().patientId, onBack = actions.back) }
    }
}

/** A plan item opens its everyday task (approved, current plans only) or its game. */
@Composable
private fun ExerciseRouter(
    deps: PatientDeps,
    planItemId: String,
    onBack: () -> Unit,
    onConnectSensor: () -> Unit,
) {
    val plans by remember(deps.repository) { deps.repository.plans(deps.patient.id) }.collectAsStateWithLifecycle<List<PlanRow>?>(initialValue = null)
    val rows = plans
    if (rows == null) {
        LoadingBox()
        return
    }
    val now = Instant.now()
    val playable = visiblePlans(rows).filter { it.isPlayable(now) }.flatMap { p -> p.items.map { p.id to it.id } }
    val found = rows.firstNotNullOfOrNull { plan -> plan.items.firstOrNull { it.id == planItemId }?.let { plan to it } }
    val task = found?.let { FunctionalTasks.byKey(it.second.exerciseKey) }
    if (found != null && task != null && playable.any { it.second == planItemId }) {
        TaskScreen(deps, found.first, found.second, task, onBack, onConnectSensor)
    } else {
        PlayScreen(deps, planItemId, onBack = onBack, onConnectSensor = onConnectSensor)
    }
}

@Composable
private fun PhysioApp(
    deps: PhysioDeps,
    signOut: () -> Unit,
    deepLink: DeepLink,
) {
    val nav = rememberNavController()
    val actions =
        remember(nav) {
            PhysioNav(
                toPatient = { nav.navigate(PatientDetailRoute(it)) },
                toNewPatient = { nav.navigate(NewPatientRoute) },
                toConfirmGrade = { nav.navigate(ConfirmGradeRoute(it)) },
                toPlanReview = { nav.navigate(PlanReviewRoute(it)) },
                toNewPlan = { nav.navigate(NewPlanRoute(it)) },
                toProgramme = { nav.navigate(ProgrammeRoute(it)) },
                toHistory = { nav.navigate(HistoryRoute(it)) },
                toOutcomes = { nav.navigate(OutcomesRoute(it)) },
                toProgress = { nav.navigate(PatientProgressRoute(it)) },
                toReport = { nav.navigate(ReportRoute(it)) },
                toNotifications = { nav.switchTab(NotificationsRoute, ::physioTab) },
                toSettings = { nav.switchTab(SettingsRoute, ::physioTab) },
                back = { nav.popBackStack() },
            )
        }
    LaunchedEffect(deepLink.target) {
        if (deepLink.target == DEEP_LINK_NOTIFICATIONS || deepLink.target == DEEP_LINK_PLANS) actions.toNotifications()
        if (deepLink.target != null) deepLink.handled()
    }
    val unread by remember(deps.repository) { deps.repository.notifications() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val unreadCount = unread.count { it.readAt == null }
    val entry by nav.currentBackStackEntryAsState()
    TabShell(
        tabs = physioTabs(unreadCount),
        selected = physioTab(entry?.destination),
        onSelect = { key ->
            when (key) {
                TAB_PATIENTS -> nav.switchTab(PhysioHomeRoute, ::physioTab)
                TAB_INBOX -> actions.toNotifications()
                TAB_SETTINGS -> actions.toSettings()
            }
        },
    ) { modifier ->
        NavHost(nav, startDestination = PhysioHomeRoute, modifier = modifier) {
            composable<PhysioHomeRoute> { PhysioHomeScreen(deps, actions) }
            composable<PatientDetailRoute> { entry -> PatientDetailScreen(deps, entry.toRoute<PatientDetailRoute>().patientId, actions) }
            composable<ConfirmGradeRoute> { entry -> ConfirmGradeScreen(deps, entry.toRoute<ConfirmGradeRoute>().clientId, onBack = actions.back) }
            composable<PlanReviewRoute> { entry ->
                val planId = entry.toRoute<PlanReviewRoute>().planId
                if (deps.isDemo) {
                    // One approval workflow: a plan opens in its patient's programme.
                    val plans by remember { deps.repository.allPlans() }.collectAsStateWithLifecycle(initialValue = emptyList())
                    plans.firstOrNull { it.id == planId }?.let { ProgrammeScreen(deps, it.patientId, onBack = actions.back) }
                } else {
                    PlanReviewScreen(deps, planId, onBack = actions.back)
                }
            }
            composable<NewPlanRoute> { entry ->
                val patientId = entry.toRoute<NewPlanRoute>().patientId
                if (deps.isDemo) ProgrammeScreen(deps, patientId, onBack = actions.back) else NewPlanScreen(deps, patientId, onBack = actions.back)
            }
            composable<ProgrammeRoute> { entry -> ProgrammeScreen(deps, entry.toRoute<ProgrammeRoute>().patientId, onBack = actions.back) }
            composable<HistoryRoute> { entry ->
                val id = entry.toRoute<HistoryRoute>().patientId
                ExerciseHistoryScreen(deps, id, onReplay = { nav.navigate(ReplayRoute(id, it)) }, onBack = actions.back)
            }
            composable<ReplayRoute> { entry ->
                val route = entry.toRoute<ReplayRoute>()
                ReplayScreen(deps, route.patientId, route.sessionId, onBack = actions.back)
            }
            composable<OutcomesRoute> { entry ->
                val id = entry.toRoute<OutcomesRoute>().patientId
                OutcomesScreen(deps.container, id, onSession = { nav.navigate(OutcomeSessionRoute(id, it)) }, onBack = actions.back)
            }
            composable<OutcomeSessionRoute> { entry ->
                val route = entry.toRoute<OutcomeSessionRoute>()
                OutcomeSessionScreen(
                    deps.container,
                    route.patientId,
                    route.sessionId,
                    onReplay = { nav.navigate(ReplayAtRoute(route.patientId, route.sessionId, it)) },
                    onBack = actions.back,
                )
            }
            composable<ReplayAtRoute> { entry ->
                val route = entry.toRoute<ReplayAtRoute>()
                ReplayScreen(deps, route.patientId, route.sessionId, onBack = actions.back, atMs = route.atMs)
            }
            composable<NewPatientRoute> {
                NewPatientScreen(deps, onBack = actions.back, onCreated = { id ->
                    nav.popBackStack()
                    actions.toPatient(id)
                })
            }
            composable<PatientProgressRoute> { entry ->
                val id = entry.toRoute<PatientProgressRoute>().patientId
                val patient by deps.repository.patient(id).collectAsStateWithLifecycle(initialValue = null)
                patient?.let { p: PatientRow -> ProgressScreen(deps.repository, p, physioView = true, onBack = actions.back, onReport = { actions.toReport(id) }) }
            }
            composable<ReportRoute> { entry -> ReportScreen(deps.repository, entry.toRoute<ReportRoute>().patientId, onBack = actions.back) }
            composable<NotificationsRoute> {
                NotificationsScreen(deps.repository, onBack = null, onOpenPlan = { planId -> actions.toPlanReview(planId) }, title = "Inbox")
            }
            composable<SettingsRoute> { SettingsScreen(deps.container, deps.session, deps.repository, null, onBack = null, onSignOut = signOut) }
        }
    }
}

const val TAB_TODAY = "today"
const val TAB_EXERCISES = "exercises"
const val TAB_PROGRESS = "progress"
const val TAB_ME = "me"
const val TAB_PATIENTS = "patients"
const val TAB_INBOX = "inbox"
const val TAB_SETTINGS = "settings"

private val PATIENT_TABS =
    listOf(
        TabItem(TAB_TODAY, "Today", KinIcons.Today),
        TabItem(TAB_EXERCISES, "Exercises", KinIcons.Exercises),
        TabItem(TAB_PROGRESS, "Progress", KinIcons.Progress),
        TabItem(TAB_ME, "Me", KinIcons.Me),
    )

private fun physioTabs(unread: Int): List<TabItem> = listOf(
    TabItem(TAB_PATIENTS, "Patients", KinIcons.Patients),
    TabItem(TAB_INBOX, "Inbox", KinIcons.Inbox, badge = unread),
    TabItem(TAB_SETTINGS, "Settings", KinIcons.Settings),
)

/** The patient's tab whose own page [destination] is; null for a screen opened from a tab. */
internal fun patientTab(destination: NavDestination?): String? = when {
    destination == null -> null
    destination.hasRoute<PatientHomeRoute>() -> TAB_TODAY
    destination.hasRoute<PlansRoute>() -> TAB_EXERCISES
    destination.hasRoute<ProgressRoute>() -> TAB_PROGRESS
    destination.hasRoute<SettingsRoute>() -> TAB_ME
    else -> null
}

/** The physiotherapist's tab whose own page [destination] is; null for a screen opened from a tab. */
internal fun physioTab(destination: NavDestination?): String? = when {
    destination == null -> null
    destination.hasRoute<PhysioHomeRoute>() -> TAB_PATIENTS
    destination.hasRoute<NotificationsRoute>() -> TAB_INBOX
    destination.hasRoute<SettingsRoute>() -> TAB_SETTINGS
    else -> null
}

/**
 * The bottom tabs (DESIGN.md) around a role's screens. The bar shows on the tabs' own pages only;
 * a screen opened from a tab (a game, a measurement, a detail) has the whole height and a back
 * arrow. The bar's height, system navigation bar included, is consumed here.
 */
@Composable
private fun TabShell(
    tabs: List<TabItem>,
    selected: String?,
    onSelect: (String) -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    Scaffold(
        containerColor = Kin.Bg,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = { if (selected != null) KinTabBar(tabs, selected, onSelect) },
    ) { inner -> content(Modifier.padding(inner).consumeWindowInsets(inner)) }
}

/**
 * Opens a tab on its own page. Screens opened from a tab (notifications, a plan review, a game)
 * close first, so a tab's history holds only its page: switching back restores the page's scroll
 * and choices, never a screen that was left. Links and notifications that lead to a tab use this
 * too, so they always land on that tab's page. Back from a tab leads to the first.
 */
internal fun NavHostController.switchTab(
    route: Any,
    tabOf: (NavDestination?) -> String?,
) {
    while (tabOf(currentDestination) == null) {
        if (!popBackStack()) break
    }
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

const val DEEP_LINK_PLANS = "plans"
const val DEEP_LINK_NOTIFICATIONS = "notifications"

/** A notification's link: followed once, then [handled] clears it so it never fires again. */
@Immutable
private class DeepLink(
    val target: String?,
    val handled: () -> Unit,
)
