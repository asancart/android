package io.github.asancart.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.asancart.android.BuildConfig
import io.github.asancart.android.LocalAppContainer
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.ApiTarget
import io.github.asancart.android.core.profile.Profile
import io.github.asancart.android.core.profile.RemoveState
import io.github.asancart.android.core.profile.worksAt
import io.github.asancart.android.ui.activity.ActivityScreen
import io.github.asancart.android.ui.activity.ActivityTab
import io.github.asancart.android.ui.activity.UnparsedDetailScreen
import io.github.asancart.android.ui.components.BottomNav
import io.github.asancart.android.ui.components.NavItem
import io.github.asancart.android.ui.format.PersianFormat
import io.github.asancart.android.ui.home.HomeActions
import io.github.asancart.android.ui.home.HomeRoute
import io.github.asancart.android.ui.home.HomeViewModel
import io.github.asancart.android.ui.home.homeViewModel
import io.github.asancart.android.ui.logs.LogsRoute
import io.github.asancart.android.ui.listener.ListenerRoute
import io.github.asancart.android.ui.listener.SetupScreen
import io.github.asancart.android.ui.permissions.PermissionStatus
import io.github.asancart.android.ui.profile.ProfileActions
import io.github.asancart.android.ui.permissions.PermissionsRoute
import io.github.asancart.android.ui.profile.ConnectedScreen
import io.github.asancart.android.ui.profile.DialogText
import io.github.asancart.android.ui.profile.ElsewhereDialog
import io.github.asancart.android.ui.profile.PairRoute
import io.github.asancart.android.ui.profile.ProfileRoute
import io.github.asancart.android.ui.profile.TargetRoute
import io.github.asancart.android.ui.profile.Told
import io.github.asancart.android.ui.profile.otherWorks
import io.github.asancart.android.ui.settings.SettingsScreen
import io.github.asancart.android.ui.templates.TemplateEditRoute
import io.github.asancart.android.ui.templates.TemplatesScreen
import io.github.asancart.android.ui.theme.AcTheme
import io.github.asancart.android.ui.welcome.WelcomeScreen

/** The four tabs of daily use (design C8). */
enum class Tab { HOME, ACTIVITY, TEMPLATES, SETTINGS }

/** App root: Welcome on first launch, then the tab shell. The UI is Persian and right-to-left. */
@Composable
fun AppRoot() {
    val container = LocalAppContainer.current
    val firstRunDone by container.settings.firstRunDone.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        // «شروع» goes straight into the default Profile's setup (REQ-APP-021, REQ-APP-022).
        var start by rememberSaveable { mutableStateOf(false) }
        if (firstRunDone) {
            MainShell(startSetup = start)
        } else {
            WelcomeScreen(
                versionName = BuildConfig.VERSION_NAME,
                onStart = {
                    start = true
                    container.settings.completeFirstRun()
                },
            )
        }
    }
}

/** A screen over the tabs, without the bottom navigation. */
private sealed interface Overlay {
    data object Permissions : Overlay

    data object Logs : Overlay

    data class Unparsed(val id: String) : Overlay

    /** The custom template [name], or a new one, made from the unparsed SMS [smsId] if given. */
    data class Template(val name: String?, val smsId: String?) : Overlay

    /** The Profile screen. */
    data class OfProfile(val id: String) : Overlay

    /** Setup step 1, the service; [id] null: a new Profile. */
    data class Target(val id: String?) : Overlay

    /** Setup step 2, the pairing code; also pairing again. */
    data class Pair(val id: String) : Overlay

    data class Connected(val id: String) : Overlay

    /** The setup checklist (REQ-APP-024). */
    data class Setup(val id: String) : Overlay

    /** A Card Binding by its [place] in the Profile's list, or a new one for a Card, by the Card's id. */
    data class Listener(val id: String, val place: Int?, val cardId: String?) : Overlay

    /** The Profile this screen can't be shown without. */
    val profileId: String?
        get() = when (this) {
            is OfProfile -> id
            is Target -> id
            is Pair -> id
            is Connected -> id
            is Setup -> id
            is Listener -> id
            Permissions, Logs, is Unparsed, is Template -> null
        }

    companion object {
        fun save(o: Overlay): String = when (o) {
            Permissions -> "permissions"
            Logs -> "logs"
            is Unparsed -> "unparsed:" + o.id
            is Template -> "template:${o.smsId.orEmpty()}:${o.name.orEmpty()}"
            is OfProfile -> "profile:" + o.id
            is Target -> "target:" + o.id.orEmpty()
            is Pair -> "pair:" + o.id
            is Connected -> "connected:" + o.id
            is Setup -> "setup:" + o.id
            is Listener -> "listener:${o.id}:${o.place ?: ""}:${o.cardId.orEmpty()}"
        }

        fun restore(s: String): Overlay? = when {
            s == "permissions" -> Permissions
            s == "logs" -> Logs
            s.startsWith("unparsed:") -> Unparsed(s.removePrefix("unparsed:"))
            s.startsWith("template:") -> s.removePrefix("template:").split(':', limit = 2).takeIf { it.size == 2 }?.let { (sms, name) -> Template(name.ifEmpty { null }, sms.ifEmpty { null }) }
            s.startsWith("profile:") -> OfProfile(s.removePrefix("profile:"))
            s.startsWith("target:") -> Target(s.removePrefix("target:").ifEmpty { null })
            s.startsWith("pair:") -> Pair(s.removePrefix("pair:"))
            s.startsWith("connected:") -> Connected(s.removePrefix("connected:"))
            s.startsWith("setup:") -> Setup(s.removePrefix("setup:"))
            s.startsWith("listener:") -> s.removePrefix("listener:").split(':', limit = 3).takeIf { it.size == 3 }?.let { (id, place, card) -> Listener(id, place.toIntOrNull(), card.ifEmpty { null }) }
            else -> null
        }
    }
}

/**
 * The state of each screen over the tabs, by its key: kept while the screen is in the stack, also when the
 * activity is made again, and gone with it. In the activity's own store an editor that was saved would still
 * be there, saved, when it is opened the next time.
 */
internal class OverlayStores : ViewModel() {
    private val owners = HashMap<String, ViewModelStoreOwner>()

    fun owner(key: String): ViewModelStoreOwner = owners.getOrPut(key) {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }

    fun keepOnly(keys: Collection<String>) {
        for (key in owners.keys - keys.toSet()) owners.remove(key)?.viewModelStore?.clear()
    }

    override fun onCleared() = keepOnly(emptySet())
}

@Composable
fun MainShell(initialTab: Tab = Tab.HOME, initialActivityTab: ActivityTab = ActivityTab.SENT, startSetup: Boolean = false) {
    val container = LocalAppContainer.current
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    var activityTab by rememberSaveable { mutableStateOf(initialActivityTab) }
    val profiles by container.profiles.profiles.collectAsStateWithLifecycle()
    // The screens over the tabs, the last on top. Only ids are kept: never a code or an SMS.
    var keys by rememberSaveable {
        val first = container.profiles.profiles.value.firstOrNull()
        mutableStateOf(if (startSetup && first?.paired == false) arrayListOf(Overlay.save(Overlay.Target(first.id))) else arrayListOf())
    }
    val overlays = keys.mapNotNull(Overlay::restore)
    val overlay = overlays.lastOrNull()
    val tooLate by container.capture.tooLate.collectAsStateWithLifecycle()
    if (tooLate) Told(stringResource(R.string.unparsed_too_late_title), stringResource(R.string.unparsed_too_late_body), onRead = container.capture::tooLateTold)
    val stores = viewModel { OverlayStores() }
    LaunchedEffect(keys) { stores.keepOnly(keys) }
    fun show(vararg stack: Overlay) {
        keys = stack.mapTo(ArrayList(), Overlay::save)
    }
    fun open(o: Overlay) = show(*(overlays + o).toTypedArray())
    fun back() = show(*overlays.dropLast(1).toTypedArray())
    val homeModel = homeViewModel()
    val unparsed by container.capture.unparsed.collectAsStateWithLifecycle()
    val sentReports by container.sending.sent.collectAsStateWithLifecycle()
    val queuedReports by container.sending.queued.collectAsStateWithLifecycle()
    val sendAgain by container.sending.again.collectAsStateWithLifecycle()
    var missingPermissions by remember { mutableStateOf(PermissionStatus.read(context, container.settings).requiredMissing) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { missingPermissions = PermissionStatus.read(context, container.settings).requiredMissing }

    BackHandler(enabled = overlay != null) { back() }
    BackHandler(enabled = overlay == null && tab != Tab.HOME) { tab = Tab.HOME }

    // Asked on the tabs, not in the middle of a Profile's setup.
    if (overlay == null) {
        CrashReportsQuestion()
        ElsewhereNote()
    }
    RemovalsDone()

    val insets = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
    if (overlay != null) {
        // Also above the keyboard: edge to edge, the window doesn't shrink for it.
        Box(Modifier.fillMaxSize().background(AcTheme.colors.bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
            val id = Overlay.save(overlay)
            key(id) {
                CompositionLocalProvider(LocalViewModelStoreOwner provides stores.owner(id)) {
                    when (overlay) {
                        Overlay.Permissions -> PermissionsRoute(onBack = ::back)
                        Overlay.Logs -> LogsRoute(onBack = ::back)
                        is Overlay.Unparsed -> {
                            val entry = unparsed.firstOrNull { it.id == overlay.id }
                            // Re-read or dismiss removed it: back to the list.
                            LaunchedEffect(entry == null) { if (entry == null) back() }
                            if (entry != null) {
                                UnparsedDetailScreen(
                                    u = entry,
                                    onBack = ::back,
                                    onReread = { container.capture.reread(entry.id) },
                                    onDismiss = { container.capture.dismiss(entry) },
                                    onMakeTemplate = { open(Overlay.Template(null, entry.id)) },
                                )
                            }
                        }
                        is Overlay.Template -> TemplateEditRoute(overlay.name, overlay.smsId, onClose = ::back, onOpenPermissions = { open(Overlay.Permissions) })
                        is Overlay.Target if overlay.id == null -> TargetRoute(
                            profile = null,
                            profileCount = profiles.size,
                            onBack = ::back,
                            // Back from the code leads to the Profile that was just made, not to one more new one.
                            onSaved = { show(Overlay.Target(it), Overlay.Pair(it)) },
                        )
                        is Overlay.OfProfile, is Overlay.Target, is Overlay.Pair, is Overlay.Connected, is Overlay.Setup, is Overlay.Listener -> {
                            val profile = profiles.firstOrNull { it.id == overlay.profileId }
                            // Removed: nothing left to show here.
                            LaunchedEffect(profile == null) { if (profile == null) show() }
                            if (profile != null) ProfileOverlay(overlay, profile, profiles.size, homeModel, missingPermissions, ::back, ::open) { show(*it) }
                        }
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().background(AcTheme.colors.bg)) {
        Box(Modifier.weight(1f).fillMaxWidth().then(insets)) {
            when (tab) {
                Tab.HOME -> HomeRoute(
                    homeModel,
                    HomeActions(
                        onOpenUnparsed = {
                            activityTab = ActivityTab.UNPARSED
                            tab = Tab.ACTIVITY
                        },
                        onOpenProfile = { open(Overlay.OfProfile(it)) },
                        onContinueSetup = { id ->
                            val paired = profiles.firstOrNull { it.id == id }?.paired == true
                            open(if (paired) Overlay.Setup(id) else Overlay.Target(id))
                        },
                        onReconnect = { open(Overlay.Pair(it)) },
                        onNewProfile = { open(Overlay.Target(null)) },
                    ),
                )
                Tab.ACTIVITY -> ActivityScreen(
                    tab = activityTab,
                    onTab = { activityTab = it },
                    unparsed = unparsed,
                    onOpenUnparsed = { open(Overlay.Unparsed(it)) },
                    onRereadAll = { container.capture.reread() },
                    sent = sentReports,
                    queued = queuedReports.map { it.second },
                    again = sendAgain,
                    onSendAgain = { container.sending.sendAgain() },
                )
                Tab.TEMPLATES -> {
                    val templates by container.capture.templates.collectAsStateWithLifecycle()
                    val check by container.capture.templatesCheck.collectAsStateWithLifecycle()
                    TemplatesScreen(
                        templates, check, profiles,
                        onRefresh = { container.capture.refreshTemplates() },
                        onOpenCustom = { open(Overlay.Template(it, null)) },
                        onNew = { open(Overlay.Template(null, null)) },
                    )
                }
                Tab.SETTINGS -> {
                    val theme by container.settings.theme.collectAsStateWithLifecycle()
                    SettingsScreen(
                        theme = theme,
                        onTheme = container.settings::setTheme,
                        versionName = BuildConfig.VERSION_NAME,
                        missingPermissions = missingPermissions,
                        onOpenPermissions = { open(Overlay.Permissions) },
                        onOpenLogs = { open(Overlay.Logs) },
                    )
                }
            }
        }
        BottomNav(
            items = listOf(
                NavItem(Tab.HOME, stringResource(R.string.nav_home), R.drawable.ic_home),
                NavItem(Tab.ACTIVITY, stringResource(R.string.nav_activity), R.drawable.ic_activity, badge = unparsed.size, badgeText = stringResource(R.string.nav_unparsed_count, PersianFormat.number(unparsed.size.toLong()))),
                NavItem(Tab.TEMPLATES, stringResource(R.string.nav_templates), R.drawable.ic_doc),
                NavItem(Tab.SETTINGS, stringResource(R.string.nav_settings), R.drawable.ic_sliders),
            ),
            selected = tab,
            onSelect = { tab = it },
        )
    }
}

/** The screens of one Profile. */
@Composable
private fun ProfileOverlay(overlay: Overlay, profile: Profile, count: Int, model: HomeViewModel, permissionsMissing: Int, back: () -> Unit, open: (Overlay) -> Unit, show: (Array<Overlay>) -> Unit) {
    val container = LocalAppContainer.current
    val tasks = container.profileTasks
    when (overlay) {
        is Overlay.OfProfile -> ProfileRoute(
            profile = profile,
            vm = model,
            onBack = back,
            onConnect = { open(Overlay.Target(profile.id)) },
            onReconnect = { open(Overlay.Pair(profile.id)) },
            onEdit = { open(Overlay.Target(profile.id)) },
            onOpenPermissions = { open(Overlay.Permissions) },
            onOpenListener = { open(Overlay.Listener(profile.id, it, null)) },
            onNewListener = { open(Overlay.Listener(profile.id, null, it)) },
        )
        is Overlay.Target -> TargetRoute(
            profile = profile,
            profileCount = count,
            onBack = back,
            onSaved = {
                if (profile.paired) {
                    back()
                } else {
                    // What an earlier try said was about the address as it was then.
                    tasks.clearPair(profile.id)
                    open(Overlay.Pair(profile.id))
                }
            },
        )
        is Overlay.Pair -> PairRoute(profile, onBack = back, onPaired = { show(arrayOf(if (profile.cardBindings.isEmpty()) Overlay.Setup(profile.id) else Overlay.OfProfile(profile.id), Overlay.Connected(profile.id))) })
        is Overlay.Connected -> {
            val leftovers by tasks.leftovers.collectAsStateWithLifecycle()
            val connection = profile.connection
            LaunchedEffect(connection == null) { if (connection == null) back() }
            val moved by tasks.movedFrom.collectAsStateWithLifecycle()
            if (connection != null) {
                ConnectedScreen(profile, connection, leftovers[profile.id], onLeftoverChecked = { tasks.leftoverChecked(profile.id) }, onContinue = { tasks.movedRead(profile.id); back() }, movedFrom = moved[profile.id], otherWorks = otherWorks(profile, leftovers[profile.id]))
            }
        }
        is Overlay.Setup -> {
            val state by model.state.collectAsStateWithLifecycle()
            val refreshing by tasks.refreshing.collectAsStateWithLifecycle()
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.refresh() }
            val connection = profile.connection
            LaunchedEffect(connection == null) { if (connection == null) back() }
            val card = state.profiles.firstOrNull { it.id == profile.id }
            if (connection != null && card != null) {
                SetupScreen(
                    profile, connection, card, permissionsMissing, refreshing[profile.id],
                    ProfileActions(
                        onBack = back,
                        onToggle = { model.setEnabled(profile.id, it) },
                        onTest = { model.test(profile.id) },
                        onRefreshCards = { tasks.refresh(profile.id) },
                        onOpenPermissions = { open(Overlay.Permissions) },
                        onOpenListener = { open(Overlay.Listener(profile.id, it, null)) },
                        onNewListener = { open(Overlay.Listener(profile.id, null, it)) },
                    ),
                    onHome = { show(emptyArray()) },
                )
            }
        }
        is Overlay.Listener -> ListenerRoute(profile, overlay.place, overlay.cardId, onClose = back, onOpenPermissions = { open(Overlay.Permissions) })
        Overlay.Permissions, Overlay.Logs, is Overlay.Unparsed, is Overlay.Template -> Unit
    }
}

/** A removed Profile takes its screen along; what the user must still do is in [ElsewhereNote]. */
@Composable
private fun RemovalsDone() {
    val tasks = LocalAppContainer.current.profileTasks
    val removals by tasks.removing.collectAsStateWithLifecycle()
    val done = removals.filterValues { it is RemoveState.Removed }.keys
    LaunchedEffect(done) { done.forEach(tasks::clearRemoval) }
}

/**
 * A service that may still list this phone although no Profile uses that Device any more (REQ-APP-040,
 * qa-91 S1). Said until the user confirms it, also after a restart.
 */
@Composable
private fun ElsewhereNote() {
    val container = LocalAppContainer.current
    val services by container.profileTasks.elsewhere.collectAsStateWithLifecycle()
    val profiles by container.profiles.profiles.collectAsStateWithLifecycle()
    val (service, names) = services.entries.firstOrNull() ?: return
    // Its Device has the same name there: that one must stay.
    ElsewhereDialog(service, names, keepOne = profiles.worksAt(service)) { container.profileTasks.elsewhereRead(service) }
}

/**
 * REQ-OPS-013: crash reports are off until the user says yes; for the Asancart Profile the app
 * asks once (my call in the docs). Custom targets are only switched on in Settings → Logs.
 */
@Composable
private fun CrashReportsQuestion() {
    val container = LocalAppContainer.current
    var show by remember { mutableStateOf(!container.crashReports.asked) }
    val profiles by container.profiles.profiles.collectAsStateWithLifecycle()
    if (!show) return
    val platform = profiles.firstOrNull { it.target.kind == ApiTarget.Kind.PLATFORM }
    if (platform == null) return
    fun answer(yes: Boolean) {
        container.crashReports.setOptIn(platform.id, platform.target.baseUrl, yes)
        container.log.info("crash_reports_setting", "profile_id" to platform.id, "on" to yes)
        show = false
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.crash_prompt_title), style = AcTheme.type.title) },
        text = { DialogText(stringResource(R.string.crash_prompt_body)) },
        confirmButton = { TextButton(onClick = { answer(true) }) { Text(stringResource(R.string.crash_prompt_yes), color = AcTheme.colors.primaryText) } },
        dismissButton = { TextButton(onClick = { answer(false) }) { Text(stringResource(R.string.crash_prompt_no), color = AcTheme.colors.muted) } },
        containerColor = AcTheme.colors.surface,
    )
}
