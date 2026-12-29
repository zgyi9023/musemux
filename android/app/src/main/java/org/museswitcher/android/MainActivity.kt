package org.museswitcher.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import org.museswitcher.android.data.AccountRecord
import org.museswitcher.android.data.AccountRouting
import org.museswitcher.android.data.AccountStore
import org.museswitcher.android.data.AppSettings
import org.museswitcher.android.data.BackupAccountDto
import org.museswitcher.android.data.BackupCrypto
import org.museswitcher.android.data.BackupPayload
import org.museswitcher.android.data.CookieParser
import org.museswitcher.android.data.CookieSpec
import org.museswitcher.android.data.LoginSync
import org.museswitcher.android.data.LoginSyncAuditRecord
import org.museswitcher.android.data.SyncedLoginRecord
import org.museswitcher.android.data.DesktopBackupCollections
import org.museswitcher.android.data.DirectChatRecord
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.GroupChatRecord
import org.museswitcher.android.data.MemberKey
import org.museswitcher.android.data.MemoryBackupCrypto
import org.museswitcher.android.data.MemoryBackupEngine
import org.museswitcher.android.data.MemoryBackupRecord
import org.museswitcher.android.data.MemorySnapshot
import org.museswitcher.android.data.MuseJson
import org.museswitcher.android.data.MuseNotificationHelper
import org.museswitcher.android.data.PersistedAppState
import org.museswitcher.android.data.QuickPromptRecord
import org.museswitcher.android.data.ReleaseUpdateInfo
import org.museswitcher.android.data.SyncEngine
import org.museswitcher.android.data.UpdateCheckCache
import org.museswitcher.android.data.UpdateInstaller
import org.museswitcher.android.data.WebDavConfig
import org.museswitcher.android.data.WebDavSync
import org.museswitcher.android.group.DirectDispatcher
import org.museswitcher.android.group.DomChannel
import org.museswitcher.android.group.DomException
import org.museswitcher.android.group.GroupDispatcher
import org.museswitcher.android.group.GroupStateAccess
import org.museswitcher.android.group.MemoryBackupRunner
import org.museswitcher.android.group.ProtocolChannelRunner
import org.museswitcher.android.ui.AccountEditorSheet
import org.museswitcher.android.ui.DirectScreen
import org.museswitcher.android.ui.GroupScreen
import org.museswitcher.android.ui.QuotaScreen
import org.museswitcher.android.ui.KeepAliveGuide
import org.museswitcher.android.ui.ApprovalScreen
import org.museswitcher.android.ui.RemoteHomeScreen
import org.museswitcher.android.ui.RemoteScreen
import org.museswitcher.android.data.remote.ScannedPairing
import org.museswitcher.android.data.remote.RemoteController
import org.museswitcher.android.data.remote.RemoteKeepAliveService
import org.museswitcher.android.data.remote.RemotePairing
import org.museswitcher.android.ui.AppLang
import org.museswitcher.android.ui.MainScreen
import org.museswitcher.android.ui.MemoryBackupScreen
import org.museswitcher.android.ui.PassphraseDialog
import org.museswitcher.android.ui.QuickPromptsSheet
import org.museswitcher.android.ui.SettingsScreen
import org.museswitcher.android.ui.UpdateAvailableDialog
import org.museswitcher.android.ui.theme.MuseAtelierTheme
import org.museswitcher.android.protocol.ProtocolChannel
import org.museswitcher.android.protocol.ProtocolSelfTest
import org.museswitcher.android.webview.ProfileWebViewPool
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {
    companion object {
        private val AVATAR_PALETTE = listOf(
            "#0064E0", "#0E9F6E", "#7C3AED", "#D97706", "#DC2626", "#0891B2", "#4F46E5",
        )
    }

    private lateinit var store: AccountStore
    private lateinit var webViewPool: ProfileWebViewPool

    private var appState by mutableStateOf(PersistedAppState())
    private var pageProgress by mutableIntStateOf(0)
    private var toastMessage by mutableStateOf<String?>(null)
    private var busyStatus by mutableStateOf<String?>(null)
    private var updateInfo by mutableStateOf<ReleaseUpdateInfo?>(null)
    // 1.13.12: persisted last update-check failure, shown durably on
    // the settings card (manual failures are no longer toast-only).
    private var updateCheckError by mutableStateOf<UpdateCheckCache.LastError?>(null)
    private var showUpdateDialog by mutableStateOf(false)
    private var updateDownloadProgress by mutableStateOf<Float?>(null)
    private var pendingInstallApk: File? = null
    private var pendingAudioPermissionCallback: ((Boolean) -> Unit)? = null
    private var promptedUnknownSourcesForPending = false
    private var hasNotificationPerm by mutableStateOf(true)

    private var isAppForeground = false

    private var showAccountEditor by mutableStateOf(false)
    private var editingAccount by mutableStateOf<AccountRecord?>(null)
    private var pendingDeleteAccount by mutableStateOf<AccountRecord?>(null)
    private var showSettings by mutableStateOf(false)
    private var showGroups by mutableStateOf(false)
    private var showDirect by mutableStateOf(false)
    private var showQuota by mutableStateOf(false)
    private var showRemote by mutableStateOf(false)
    // 1.12.0: remote-host mode is the default home (original Switcher
    // shell, Mac data over the relay). Local container mode is an
    // explicit secondary entry and never mixes with remote data.
    private var localMode by mutableStateOf(false)
    private var focusApprovals by mutableStateOf(false)
    // 1.13.1 independent approval page; focus card from notification.
    private var showApprovals by mutableStateOf(false)
    private var approvalFocusCardId by mutableStateOf<String?>(null)
    private var showKeepAliveGuide by mutableStateOf(false)
    private lateinit var remoteController: RemoteController
    private var showMemoryBackup by mutableStateOf(false)
    private lateinit var memoryBackupRunner: MemoryBackupRunner
    // Memory-backup passphrase: same as the sync passphrase, memory-only.
    private var memoryPassphraseInMemory: String? = null
    private var memoryPassphraseArmed by mutableStateOf(false)
    private var memoryRunningAccounts by mutableStateOf<Set<String>>(emptySet())
    private val memoryBackupSemaphore = Semaphore(2)
    private var memoryPreview by mutableStateOf<Pair<String, List<Pair<String, Int>>>?>(null)
    private var pendingMemoryExportId: String? = null
    private lateinit var groupDispatcher: GroupDispatcher
    private lateinit var directDispatcher: DirectDispatcher
    private val stateLock = Any()
    private val domMutex = Mutex()
    private var showQuickPrompts by mutableStateOf(false)
    private var pendingImportUri by mutableStateOf<Uri?>(null)
    private var pendingExportUri by mutableStateOf<Uri?>(null)
    private var pendingSyncPackagePassphrase: String = ""
    // Milestone D auto-sync: passphrase in memory only, never persisted
    // or logged; cleared when auto-sync is turned off.
    private var autoSyncPassphraseInMemory: String? = null
    private var incrementalSyncInFlight = false

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var protocolTestText by mutableStateOf<String?>(null)
    private var protocolTestRunning by mutableStateOf(false)

    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val cb = pendingFileCallback
        pendingFileCallback = null
        if (cb == null) return@registerForActivityResult
        val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        cb.onReceiveValue(uris)
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) pendingImportUri = uri
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) pendingExportUri = uri
    }

    private val importSyncPackageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importSyncPackageFromUri(uri, pendingSyncPackagePassphrase)
        pendingSyncPackagePassphrase = ""
    }

    private val exportSyncPackageLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) exportSyncPackageToUri(uri, pendingSyncPackagePassphrase)
        pendingSyncPackagePassphrase = ""
    }

    private val exportMemoryBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val backupId = pendingMemoryExportId
        pendingMemoryExportId = null
        if (uri != null && backupId != null) exportMemoryBackupToUri(uri, backupId)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPerm = granted
        val isEn = isEn()
        if (granted) {
            MuseNotificationHelper.ensureChannel(applicationContext, isEn)
            MuseNotificationHelper.ensureApprovalChannel(applicationContext, isEn)
            updateSettings(
                appState.settings.copy(
                    notificationsEnabled = true,
                    approvalNotificationsEnabled = true,
                ),
            )
            showMessage(AppLang.bi(isEn, "已开启后台通知提醒", "Background alerts enabled"))
        } else {
            updateSettings(appState.settings.copy(notificationsEnabled = false))
            showMessage(AppLang.bi(isEn, "未授予通知权限，可在系统设置中开启", "Notification permission denied"))
        }
    }

    // Runtime RECORD_AUDIO for in-page dictation (WebView media request).
    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val callback = pendingAudioPermissionCallback
        pendingAudioPermissionCallback = null
        callback?.invoke(granted)
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = pendingInstallApk
        pendingInstallApk = null
        if (apk != null && apk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                try {
                    UpdateInstaller.launchApkInstaller(this, apk)
                    showUpdateDialog = false
                } catch (e: Exception) {
                    showMessage(e.message ?: AppLang.bi(isEn(), "拉起安装器失败", "Failed to launch installer"))
                }
            } else {
                showMessage(AppLang.bi(isEn(), "未开启安装未知应用权限，可在设置中重试更新", "Install unknown apps permission not granted"))
            }
        }
    }

    private fun isEn(): Boolean = AppLang.isEnglish(appState.settings.language)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        store = AccountStore(applicationContext)
        appState = store.load()
        hasNotificationPerm = MuseNotificationHelper.hasNotificationPermission(this)
        MuseNotificationHelper.ensureChannel(applicationContext, isEn())
        MuseNotificationHelper.ensureApprovalChannel(applicationContext, isEn())

        webViewPool = ProfileWebViewPool(
            context = this,
            getLatestAccount = { id -> appState.accounts.firstOrNull { it.id == id } },
            onFileChooserRequest = { callback, params ->
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = callback
                try {
                    webFileChooserLauncher.launch(params.createIntent())
                } catch (_: Exception) {
                    pendingFileCallback = null
                    callback.onReceiveValue(null)
                    showMessage(AppLang.bi(isEn(), "无法打开系统文件选择器", "Unable to open file picker"))
                }
            },
            onStatusUpdate = { accId, authState, botState ->
                handleAccountStatusUpdate(accId, authState, botState)
            },
            onQuotaUpdate = { accId, quota ->
                mutateAccount(accId) { it.copy(quota = quota) }
            },
            onAutoApproved = { _, label ->
                showMessage(AppLang.bi(isEn(), "已自动批准：$label", "Auto-approved: $label"))
            },
            onPageProgress = { accId, progress ->
                if (accId == appState.activeAccountId) {
                    pageProgress = progress
                }
            },
            onToast = { showMessage(it) },
            onRequestAudioPermission = { callback ->
                pendingAudioPermissionCallback = callback
                try {
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } catch (_: Exception) {
                    pendingAudioPermissionCallback = null
                    callback(false)
                }
            },
        )
        webViewPool.updateSettings(appState.settings)

        // Milestone B: migrate raw desktop groupChats (preserved by older
        // builds / Mac backups) into the typed model once.
        if (appState.groupChats.isEmpty() && appState.desktopCollections.groupChats.isNotEmpty()) {
            val migrated = appState.desktopCollections.groupChats.mapNotNull { el ->
                runCatching {
                    MuseJson.decodeFromJsonElement(GroupChatRecord.serializer(), el)
                }.getOrNull()
            }
            if (migrated.isNotEmpty()) {
                persist(appState.copy(groupChats = migrated))
            }
        }
        // P1: migrate raw desktop externalAgents into the typed
        // device-local model once (config/API keys never sync).
        if (appState.externalAgents.isEmpty() &&
            appState.desktopCollections.externalAgents.isNotEmpty()
        ) {
            val migratedAgents = appState.desktopCollections.externalAgents.mapNotNull { el ->
                runCatching {
                    MuseJson.decodeFromJsonElement(ExternalAgentRecord.serializer(), el)
                }.getOrNull()
            }
            if (migratedAgents.isNotEmpty()) {
                persist(appState.copy(externalAgents = migratedAgents))
            }
        }
        groupDispatcher = GroupDispatcher(
            stateAccess = object : GroupStateAccess {
                override fun snapshot(): PersistedAppState = appState
                override fun update(
                    persist: Boolean,
                    transform: (PersistedAppState) -> PersistedAppState,
                ) {
                    synchronized(stateLock) {
                        val next = transform(appState)
                        appState = next
                        if (persist) store.save(next)
                    }
                }
            },
            sidecar = ProtocolChannelRunner(
                ProtocolChannel(applicationContext) { acc ->
                    webViewPool.exportCookiesFromProfile(acc)
                },
            ),
            dom = domChannel(),
            filesDir = filesDir,
        )
        directDispatcher = DirectDispatcher(
            stateAccess = object : GroupStateAccess {
                override fun snapshot(): PersistedAppState = appState
                override fun update(
                    persist: Boolean,
                    transform: (PersistedAppState) -> PersistedAppState,
                ) {
                    synchronized(stateLock) {
                        val next = transform(appState)
                        appState = next
                        if (persist) store.save(next)
                    }
                }
            },
            sidecar = ProtocolChannelRunner(
                ProtocolChannel(applicationContext) { acc ->
                    webViewPool.exportCookiesFromProfile(acc)
                },
            ),
            filesDir = filesDir,
        )
        // Crash reconciliation for submitted-unconfirmed protocol turns.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { groupDispatcher.reconcileCheckpointsOnLaunch() }
            runCatching { directDispatcher.reconcileCheckpointsOnLaunch() }
        }
        memoryBackupRunner = MemoryBackupRunner(
            stateAccess = object : GroupStateAccess {
                override fun snapshot(): PersistedAppState = appState
                override fun update(
                    persist: Boolean,
                    transform: (PersistedAppState) -> PersistedAppState,
                ) {
                    synchronized(stateLock) {
                        val next = transform(appState)
                        appState = next
                        if (persist) store.save(next)
                    }
                }
            },
            sidecar = ProtocolChannelRunner(
                ProtocolChannel(applicationContext) { acc ->
                    webViewPool.exportCookiesFromProfile(acc)
                },
            ),
            dom = domChannel(),
            filesDir = filesDir,
        )
        runCatching { memoryBackupRunner.reconcilePendingOnLaunch() }
        // Bound-device remote control (docs/remote-relay.md): session
        // controller lives with the activity; pairing/queue/history share
        // the atomic app-state file via the same synchronized persist path.
        remoteController = RemoteController(
            appContext = applicationContext,
            readState = { appState },
            updateState = { transform ->
                synchronized(stateLock) {
                    val next = transform(appState)
                    appState = next
                    store.save(next)
                }
            },
            onConfirmationsPending = { cards -> notifyRemoteConfirmations(cards) },
            onLoginSyncLogout = { macAccountId, alias ->
                executePhoneLogout(macAccountId, alias)
            },
            onConfirmationsResolved = { ids ->
                ids.forEach {
                    MuseNotificationHelper.cancelRemoteConfirmation(applicationContext, it)
                }
            },
        )
        handleRemoteIntent(intent)
        // Keep-alive guide: once per process, only when something that
        // blocks approval alerts is unset and the user has not chosen
        // 不再提醒 / recently skipped. Never forced, never repeated.
        run {
            val status = KeepAliveGuide.check(this, appState.remoteKeepAlive)
            val incomplete = status.incomplete(paired = appState.remotePairing != null)
            // Only after pairing: before that the welcome/pairing page
            // must be the first thing seen (approval alerts need a Mac).
            if (appState.remotePairing != null &&
                incomplete.isNotEmpty() && !appState.keepAliveGuideDismissed &&
                System.currentTimeMillis() > appState.keepAliveGuideSnoozedUntilMs &&
                !showRemote
            ) {
                showKeepAliveGuide = true
            }
        }
        // Memory-backup scheduler: foreground only, ticks every minute;
        // the first tick shortly after launch is the catch-up run for
        // overdue accounts. Needs the passphrase armed in memory.
        lifecycleScope.launch {
            delay(5_000L)
            while (true) {
                runDueMemoryBackups()
                delay(60_000L)
            }
        }

        val notifiedId = intent?.getStringExtra(MuseNotificationHelper.EXTRA_ACCOUNT_ID)
        val initialAccount = notifiedId?.let { id -> appState.accounts.firstOrNull { it.id == id } }
            ?: appState.accounts.firstOrNull { it.id == appState.activeAccountId }
            ?: appState.accounts.firstOrNull()
        if (initialAccount != null) {
            selectAccount(initialAccount)
        }

        // Update-notification tap lands on the settings update card.
        MuseNotificationHelper.ensureUpdateChannel(this, isEn())
        // Restore the last check result/failure so the settings card
        // is accurate before any new check runs.
        UpdateCheckCache.load(applicationContext)?.info?.let { cachedInfo ->
            updateInfo = cachedInfo.copy(
                hasUpdate = WebDavSync.compareSemver(
                    cachedInfo.version, BuildConfig.VERSION_NAME,
                ) > 0,
            )
        }
        updateCheckError = UpdateCheckCache.loadError(applicationContext)
        if (intent?.getBooleanExtra(MuseNotificationHelper.EXTRA_OPEN_UPDATE, false) == true) {
            showSettings = true
            UpdateCheckCache.load(applicationContext)?.info?.let { cachedInfo ->
                updateInfo = cachedInfo
                if (cachedInfo.hasUpdate) showUpdateDialog = true
            }
        }

        // Silent background update check on launch (when enabled,
        // 6h-cached inside runCheckUpdate; failures retry next launch)
        if (appState.settings.autoCheckUpdates) {
            runCheckUpdate(silent = true)
        }

        // Milestone D auto-sync loop: OFF by default. Ticks every 5 min
        // and only syncs when the user enabled it AND one manual sync
        // this session armed the in-memory passphrase. Offline failures
        // record status and catch up on the next tick.
        lifecycleScope.launch {
            while (true) {
                delay(5 * 60_000L)
                val pass = autoSyncPassphraseInMemory
                if (appState.settings.autoSyncEnabled && pass != null && pass.length >= 12 &&
                    appState.settings.webDav.url.isNotBlank() && !incrementalSyncInFlight &&
                    busyStatus == null
                ) {
                    runSyncNow(appState.settings.webDav, pass, false, silent = true)
                }
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (showGroups) {
                        if (appState.activeGroupId != null) {
                            persist(appState.copy(activeGroupId = null))
                        } else {
                            showGroups = false
                        }
                        return
                    }
                    if (showDirect) {
                        if (appState.activeDirectChatId != null) {
                            persist(appState.copy(activeDirectChatId = null))
                        } else {
                            showDirect = false
                        }
                        return
                    }
                    if (showQuota) {
                        showQuota = false
                        return
                    }
                    if (showApprovals) {
                        showApprovals = false
                        approvalFocusCardId = null
                        return
                    }
                    if (showRemote) {
                        showRemote = false
                        return
                    }
                    if (showMemoryBackup) {
                        showMemoryBackup = false
                        return
                    }
                    if (showSettings) {
                        showSettings = false
                        return
                    }
                    if (localMode) {
                        if (webViewPool.goBackActive()) return
                        localMode = false
                        return
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            },
        )

        setContent {
            val english = AppLang.isEnglish(appState.settings.language)
            MuseAtelierTheme(darkModePref = appState.settings.darkMode) {
                // IME fix (1.12.2): enableEdgeToEdge() makes the window
                // decor not fit system windows, so adjustResize no longer
                // shrinks the window and the keyboard covered every
                // bottom composer. Padding the whole UI by the IME inset
                // lifts composers above the keyboard on every screen
                // (remote/local chat, group, pairing, search, settings,
                // WebView). imePadding consumes the inset, so inner
                // navigationBarsPadding() shrinks by the same amount:
                // total bottom padding stays max(ime, navBar), with no
                // double gap while typing. Dialogs/sheets live in their
                // own windows and are handled separately.
                val density = LocalDensity.current
                val imeInsets = WindowInsets.ime
                val imeVisible by remember(density, imeInsets) {
                    derivedStateOf { imeInsets.getBottom(density) > 0 }
                }
                Box(modifier = Modifier.fillMaxSize().imePadding()) {
                val drawerState = rememberDrawerState(DrawerValue.Closed)
                val snackbarHostState = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()

                LaunchedEffect(toastMessage) {
                    val msg = toastMessage ?: return@LaunchedEffect
                    toastMessage = null
                    snackbarHostState.showSnackbar(msg)
                }

                if (showKeepAliveGuide) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = {
                            showKeepAliveGuide = false
                            persist(
                                appState.copy(
                                    keepAliveGuideSnoozedUntilMs =
                                        System.currentTimeMillis() + 7L * 24 * 3600 * 1000,
                                ),
                            )
                        },
                        title = {
                            androidx.compose.material3.Text(
                                AppLang.bi(english, "保活与审批通知未设置完", "Keep-alive not fully set up"),
                            )
                        },
                        text = {
                            androidx.compose.material3.Text(
                                AppLang.bi(
                                    english,
                                    "待审批确认卡靠长连接推送到手机弹通知，不接第三方推送。" +
                                        "通知权限、忽略电池优化、后台保活（绑定 Mac 后）未设置时，" +
                                        "App 在后台被杀可能收不到审批通知，打开 App 会补拉列表。" +
                                        "保活默认关、开启会增加耗电，由你决定。",
                                    "Approval alerts arrive over the long connection (no third-party push). " +
                                        "Without notification permission, battery exemption and keep-alive, " +
                                        "alerts may not arrive while the app is killed; opening it re-pulls the list.",
                                ),
                            )
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(
                                onClick = {
                                    showKeepAliveGuide = false
                                    showRemote = true
                                },
                            ) {
                                androidx.compose.material3.Text(
                                    AppLang.bi(english, "查看保活设置", "View settings"),
                                )
                            }
                        },
                        dismissButton = {
                            androidx.compose.foundation.layout.Row {
                                androidx.compose.material3.TextButton(
                                    onClick = {
                                        showKeepAliveGuide = false
                                        persist(
                                            appState.copy(keepAliveGuideDismissed = true),
                                        )
                                    },
                                ) {
                                    androidx.compose.material3.Text(
                                        AppLang.bi(english, "不再提醒", "Don't remind"),
                                    )
                                }
                                androidx.compose.material3.TextButton(
                                    onClick = {
                                        showKeepAliveGuide = false
                                        persist(
                                            appState.copy(
                                                keepAliveGuideSnoozedUntilMs =
                                                    System.currentTimeMillis() +
                                                        7L * 24 * 3600 * 1000,
                                            ),
                                        )
                                    },
                                ) {
                                    androidx.compose.material3.Text(
                                        AppLang.bi(english, "跳过", "Skip"),
                                    )
                                }
                            }
                        },
                    )
                }

                if (showGroups) {
                    GroupScreen(
                        imeVisible = imeVisible,
                        snackbarHostState = snackbarHostState,
                        accounts = appState.accounts,
                        externalAgents = appState.externalAgents,
                        groups = appState.groupChats,
                        activeGroupId = appState.activeGroupId,
                        settings = appState.settings,
                        isEn = english,
                        onBack = { showGroups = false },
                        onSelectGroup = { id ->
                            persist(appState.copy(activeGroupId = id))
                        },
                        onCreateGroup = { name, members, mode ->
                            createGroup(name, members, mode)
                        },
                        onUpdateGroup = { updated ->
                            persist(
                                appState.copy(
                                    groupChats = appState.groupChats.map {
                                        if (it.id == updated.id) updated else it
                                    },
                                ),
                            )
                        },
                        onDeleteGroup = { id ->
                            persist(
                                appState.copy(
                                    groupChats = appState.groupChats.filterNot { it.id == id },
                                    activeGroupId = null,
                                ),
                            )
                        },
                        onSend = { groupId, content, attachments ->
                            runGroupSend(groupId, content, attachments)
                        },
                        onDecideApproval = { groupId, msgId, decision ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val err = runCatching {
                                    groupDispatcher.decideApproval(groupId, msgId, decision)
                                }.getOrElse { it.message }
                                if (err != null) showMessage(err)
                            }
                        },
                        onRetry = { groupId, msgId ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val err = runCatching {
                                    groupDispatcher.retryMessage(groupId, msgId)
                                }.getOrElse { it.message }
                                if (err != null) showMessage(err)
                            }
                        },
                        onStop = { groupId -> groupDispatcher.stopGroup(groupId) },
                        onToggleGlobalProtocol = { enabled ->
                            updateSettings(appState.settings.copy(protocolGroupEnabled = enabled))
                        },
                        onToggleAccountProtocol = { accountId, enabled ->
                            mutateAccount(accountId) { it.copy(protocolEnabled = enabled) }
                        },
                        onOpenAccount = { acc ->
                            showGroups = false
                            selectAccount(acc)
                        },
                        onShowMessage = { showMessage(it) },
                    )
                } else if (showDirect) {
                    DirectScreen(
                        imeVisible = imeVisible,
                        snackbarHostState = snackbarHostState,
                        accounts = appState.accounts,
                        externalAgents = appState.externalAgents,
                        directChats = appState.directChats,
                        activeDirectChatId = appState.activeDirectChatId,
                        isEn = english,
                        onBack = { showDirect = false },
                        onSelectChat = { id ->
                            persist(appState.copy(activeDirectChatId = id))
                        },
                        onCreateChat = { member ->
                            directDispatcher.createDirectChat(member)
                                ?.let { showMessage(it) }
                        },
                        onDeleteChat = { id -> directDispatcher.deleteDirectChat(id) },
                        onSaveAgent = { agent ->
                            val exists = appState.externalAgents.any { it.id == agent.id }
                            persist(
                                appState.copy(
                                    externalAgents = if (exists) {
                                        appState.externalAgents.map {
                                            if (it.id == agent.id) agent else it
                                        }
                                    } else {
                                        appState.externalAgents + agent
                                    },
                                ),
                            )
                        },
                        onDeleteAgent = { id ->
                            // Chats keep dangling and show
                            // 「成员未在本机配置」 explicitly.
                            persist(
                                appState.copy(
                                    externalAgents =
                                        appState.externalAgents.filterNot { it.id == id },
                                ),
                            )
                        },
                        onSend = { chatId, content, attachments ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val err = runCatching {
                                    directDispatcher.sendDirectMessage(
                                        chatId, content, attachments,
                                    )
                                }.getOrElse { it.message ?: "单聊发送失败" }
                                if (err != null) showMessage(err)
                            }
                        },
                        onStop = { chatId -> directDispatcher.stopDirectChat(chatId) },
                        onDecideApproval = { chatId, msgId, decision ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val err = runCatching {
                                    directDispatcher.decideApproval(chatId, msgId, decision)
                                }.getOrElse { it.message }
                                if (err != null) showMessage(err)
                            }
                        },
                        onRetry = { chatId, msgId ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val err = runCatching {
                                    directDispatcher.retryMessage(chatId, msgId)
                                }.getOrElse { it.message }
                                if (err != null) showMessage(err)
                            }
                        },
                        onSetModel = { chatId, model ->
                            directDispatcher.setDirectChatModel(chatId, model)
                        },
                        onUpdateChat = { updated ->
                            persist(
                                appState.copy(
                                    directChats = appState.directChats.map {
                                        if (it.id == updated.id) updated else it
                                    },
                                ),
                            )
                        },
                        onShowMessage = { showMessage(it) },
                    )
                } else if (showQuota) {
                    QuotaScreen(
                        snackbarHostState = snackbarHostState,
                        accounts = appState.accounts,
                        quotaAvoidThresholdPercent =
                            appState.settings.quotaAvoidThresholdPercent,
                        isEn = english,
                        onBack = { showQuota = false },
                        onOpenAccount = { acc ->
                            showQuota = false
                            selectAccount(acc)
                        },
                    )
                } else if (showApprovals) {
                    ApprovalScreen(
                        snackbarHostState = snackbarHostState,
                        controller = remoteController,
                        isEn = english,
                        focusCardId = approvalFocusCardId,
                        onBack = {
                            showApprovals = false
                            approvalFocusCardId = null
                        },
                        onShowMessage = { showMessage(it) },
                        onOpenRemoteSettings = {
                            showApprovals = false
                            approvalFocusCardId = null
                            focusApprovals = false
                            showRemote = true
                        },
                    )
                } else if (showRemote) {
                    RemoteScreen(
                        snackbarHostState = snackbarHostState,
                        controller = remoteController,
                        pairing = appState.remotePairing,
                        dispatches = appState.remoteDispatches,
                        queuedCount = appState.remoteQueue.size,
                        keepAlive = appState.remoteKeepAlive,
                        guideDismissed = appState.keepAliveGuideDismissed,
                        notificationsEnabled =
                            appState.settings.approvalNotificationsEnabled,
                        focusApprovals = focusApprovals,
                        isEn = english,
                        onOpenApprovals = {
                            showRemote = false
                            focusApprovals = false
                            approvalFocusCardId = null
                            showApprovals = true
                        },
                        onBack = { showRemote = false; focusApprovals = false },
                        onShowMessage = { showMessage(it) },
                        onGuideDismissedChange = { dismissed ->
                            persist(
                                appState.copy(
                                    keepAliveGuideDismissed = dismissed,
                                    keepAliveGuideSnoozedUntilMs = 0L,
                                ),
                            )
                        },
                        onOpenNotificationSettings = {
                            KeepAliveGuide.openNotificationSettings(this@MainActivity)
                        },
                    )
                } else if (showMemoryBackup) {
                    MemoryBackupScreen(
                        snackbarHostState = snackbarHostState,
                        accounts = appState.accounts,
                        settings = appState.settings,
                        backups = appState.memoryBackups,
                        pendingJobs = appState.memoryBackupPendingJobs,
                        runningAccountIds = memoryRunningAccounts,
                        passphraseArmed = memoryPassphraseArmed,
                        restoreLastResult = appState.memoryRestoreLastResult,
                        preview = memoryPreview,
                        isEn = english,
                        onBack = { showMemoryBackup = false },
                        onArmPassphrase = { pass -> armMemoryPassphrase(pass) },
                        onClearPassphrase = {
                            memoryPassphraseInMemory = null
                            memoryPassphraseArmed = false
                        },
                        onUpdateSettings = { next ->
                            updateSettings(next)
                            persist(MemoryBackupEngine.applyRetention(appState))
                        },
                        onToggleAccount = { accountId, enabled ->
                            mutateAccount(accountId) {
                                it.copy(memoryBackupEnabled = enabled)
                            }
                        },
                        onBackupNow = { accountId -> runMemoryBackup(accountId) },
                        onDeleteBackup = { backupId ->
                            persist(
                                appState.copy(
                                    memoryBackups = appState.memoryBackups
                                        .filterNot { it.id == backupId },
                                ),
                            )
                            showMessage(
                                AppLang.bi(
                                    english,
                                    "已删除该备份（删除将随下次同步传播）",
                                    "Backup deleted (deletion syncs next round)",
                                ),
                            )
                        },
                        onExportBackup = { record: MemoryBackupRecord ->
                            pendingMemoryExportId = record.id
                            exportMemoryBackupLauncher.launch(
                                "memory-backup-${record.accountAlias}-" +
                                    "${record.createdAtMs / 1000}.txt",
                            )
                        },
                        onPreviewBackup = { backupId -> previewMemoryBackup(backupId) },
                        onDismissPreview = { memoryPreview = null },
                        onRestore = { backupId, targetId, mode ->
                            runMemoryRestore(backupId, targetId, mode)
                        },
                        onDecideApproval = { jobId, decision ->
                            decideMemoryApproval(jobId, decision)
                        },
                    )
                } else if (showSettings) {
                    SettingsScreen(
                        snackbarHostState = snackbarHostState,
                        settings = appState.settings,
                        isEn = english,
                        notificationsActive = appState.settings.notificationsEnabled && hasNotificationPerm,
                        multiProfileSupported = webViewPool.isMultiProfileSupported,
                        systemWebViewVersion = webViewPool.systemWebViewVersion,
                        busyText = busyStatus,
                        updateInfo = updateInfo,
                        updateCheckError = updateCheckError,
                        updateDownloadProgress = updateDownloadProgress,
                        onBack = { showSettings = false },
                        onUpdateSettings = { next -> updateSettings(next) },
                        onToggleNotifications = { enabled -> handleToggleNotifications(enabled) },
                        onToggleApprovalNotifications = { enabled ->
                            handleToggleApprovalNotifications(enabled)
                        },
                        onTestWebDav = { dav -> runTestWebDav(dav) },
                        onPullWebDav = { dav, pass -> runPullWebDav(dav, pass) },
                        onPushWebDav = { dav, pass -> runPushWebDav(dav, pass) },
                        syncState = appState.syncState,
                        onSyncNow = { dav, pass, reset -> runSyncNow(dav, pass, reset) },
                        onDismissSyncConflict = { idx -> dismissSyncConflict(idx) },
                        onExportSyncPackage = { pass ->
                            pendingSyncPackagePassphrase = pass
                            exportSyncPackageLauncher.launch(
                                "musemux-sync-${System.currentTimeMillis() / 1000}.musesync"
                            )
                        },
                        onImportSyncPackage = { pass ->
                            pendingSyncPackagePassphrase = pass
                            importSyncPackageLauncher.launch(arrayOf("*/*"))
                        },
                        onPickImportBackup = { importBackupLauncher.launch(arrayOf("*/*")) },
                        onPickExportBackup = {
                            exportBackupLauncher.launch("musemux-android-${System.currentTimeMillis() / 1000}.musebackup")
                        },
                        onCheckUpdate = { runCheckUpdate(silent = false) },
                        onInstallUpdate = { info -> runInstallUpdate(info) },
                        onOpenUrl = { url -> openExternalTrustedUrl(url) },
                        syncedLogins = appState.syncedLogins,
                        loginSyncAudit = appState.loginSyncAudit,
                        onReceiveLoginSync = { receiveLoginSync() },
                        onClearSyncedLogin = { accountId ->
                            clearSyncedLogin(accountId)
                        },
                        onOpenKeepAliveGuide = {
                            // Reopen the guide from settings: clear dismissal
                            // and jump to the remote page guide card.
                            persist(
                                appState.copy(
                                    keepAliveGuideDismissed = false,
                                    keepAliveGuideSnoozedUntilMs = 0L,
                                ),
                            )
                            showSettings = false
                            showRemote = true
                        },
                    )
                } else if (!localMode) {
                    RemoteHomeScreen(
                        imeVisible = imeVisible,
                        snackbarHostState = snackbarHostState,
                        controller = remoteController,
                        pairing = appState.remotePairing,
                        isEn = english,
                        onOpenRemoteSettings = { focus ->
                            focusApprovals = focus
                            showRemote = true
                        },
                        onOpenApprovals = {
                            approvalFocusCardId = null
                            showApprovals = true
                        },
                        onOpenSettings = { showSettings = true },
                        onOpenLocalMode = { localMode = true },
                        onShowMessage = { showMessage(it) },
                    )
                } else {
                    MainScreen(
                        drawerState = drawerState,
                        snackbarHostState = snackbarHostState,
                        accounts = appState.accounts,
                        syncedLoginAccountIds = appState.syncedLogins
                            .map { it.accountId }.toSet(),
                        activeAccountId = appState.activeAccountId,
                        pageProgress = pageProgress,
                        multiProfileSupported = webViewPool.isMultiProfileSupported,
                        systemWebViewVersion = webViewPool.systemWebViewVersion,
                        isEn = english,
                        updateInfo = updateInfo,
                        webViewContainer = webViewPool.containerView(),
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onSelectAccount = { acc ->
                            selectAccount(acc)
                            scope.launch { drawerState.close() }
                        },
                        onAddAccount = {
                            editingAccount = null
                            showAccountEditor = true
                            scope.launch { drawerState.close() }
                        },
                        onEditAccount = { acc ->
                            editingAccount = acc
                            showAccountEditor = true
                            scope.launch { drawerState.close() }
                        },
                        onTogglePin = { acc ->
                            mutateAccount(acc.id) { it.copy(pinned = !it.pinned) }
                        },
                        onDeleteAccount = { acc ->
                            pendingDeleteAccount = acc
                        },
                        onSwitchBestQuota = { runSwitchBestQuota() },
                        onContinueHandoff = { runContinueHandoff() },
                        onOpenQuickPrompts = { showQuickPrompts = true },
                        onOpenUpdateDialog = {
                            scope.launch { drawerState.close() }
                            showUpdateDialog = true
                        },
                        onReload = { webViewPool.reloadActive() },
                        onGoHome = { webViewPool.goHomeActive() },
                        onNewChat = {
                            webViewPool.newChatActive { ok ->
                                showMessage(
                                    if (ok) {
                                        AppLang.bi(
                                            english, "已新建会话", "New chat started",
                                        )
                                    } else {
                                        AppLang.bi(
                                            english,
                                            "没找到新建会话入口，页面可能还没加载完，稍后重试",
                                            "New-chat control not found yet; retry after the page loads",
                                        )
                                    },
                                )
                            }
                        },
                        onOpenSettings = {
                            showSettings = true
                            scope.launch { drawerState.close() }
                        },
                        onQuickImportBackup = {
                            scope.launch { drawerState.close() }
                            importBackupLauncher.launch(arrayOf("*/*"))
                        },
                        onProtocolSelfTest = { runProtocolSelfTest() },
                        onOpenGroups = {
                            scope.launch { drawerState.close() }
                            showGroups = true
                        },
                        onOpenDirect = {
                            scope.launch { drawerState.close() }
                            showDirect = true
                        },
                        onOpenQuota = {
                            scope.launch { drawerState.close() }
                            showQuota = true
                        },
                        onOpenMemoryBackup = {
                            scope.launch { drawerState.close() }
                            showMemoryBackup = true
                        },
                        onOpenRemote = {
                            scope.launch { drawerState.close() }
                            localMode = false
                        },
                    )
                }

                if (showAccountEditor) {
                    AccountEditorSheet(
                        editing = editingAccount,
                        defaultAlias = AppLang.bi(
                            english,
                            "Muse 账号 ${appState.accounts.size + 1}",
                            "Muse Account ${appState.accounts.size + 1}",
                        ),
                        isEn = english,
                        onDismiss = { showAccountEditor = false },
                        onSave = { alias, note, tz, cookieText ->
                            if (saveAccount(editingAccount, alias, note, tz, cookieText)) {
                                showAccountEditor = false
                            }
                        },
                    )
                }

                if (showQuickPrompts) {
                    QuickPromptsSheet(
                        prompts = appState.settings.quickPrompts,
                        isEn = english,
                        onDismiss = { showQuickPrompts = false },
                        onInsertPrompt = { prompt ->
                            showQuickPrompts = false
                            insertQuickPrompt(prompt)
                        },
                        onSavePrompts = { nextList ->
                            updateSettings(appState.settings.copy(quickPrompts = nextList))
                        },
                    )
                }

                val pendingUpdate = updateInfo
                if (showUpdateDialog && pendingUpdate != null && pendingUpdate.hasUpdate) {
                    UpdateAvailableDialog(
                        info = pendingUpdate,
                        downloadProgress = updateDownloadProgress,
                        isEn = english,
                        onDismiss = { showUpdateDialog = false },
                        onInstallNow = { runInstallUpdate(pendingUpdate) },
                        onOpenInBrowser = {
                            showUpdateDialog = false
                            openExternalTrustedUrl(pendingUpdate.htmlUrl)
                        },
                    )
                }

                val toDelete = pendingDeleteAccount
                if (toDelete != null) {
                    AlertDialog(
                        onDismissRequest = { pendingDeleteAccount = null },
                        title = { Text(AppLang.bi(english, "删除账号容器", "Delete Account Container")) },
                        text = {
                            Text(
                                AppLang.bi(
                                    english,
                                    "确认删除「${toDelete.alias}」及其独立 WebView 登录数据？此操作不可撤销。",
                                    "Delete \"${toDelete.alias}\" and its isolated WebView session? This cannot be undone.",
                                )
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingDeleteAccount = null
                                deleteAccount(toDelete)
                            }) { Text(AppLang.bi(english, "确认删除", "Delete")) }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingDeleteAccount = null }) {
                                Text(AppLang.bi(english, "取消", "Cancel"))
                            }
                        },
                    )
                }

                val protoText = protocolTestText
                if (protoText != null) {
                    AlertDialog(
                        onDismissRequest = { if (!protocolTestRunning) protocolTestText = null },
                        title = {
                            Text(
                                AppLang.bi(
                                    english,
                                    if (protocolTestRunning) "协议群聊自测进行中…" else "协议群聊自测结果",
                                    if (protocolTestRunning) "Protocol self-test running…" else "Protocol self-test result",
                                )
                            )
                        },
                        text = {
                            Text(
                                protoText,
                                modifier = Modifier
                                    .heightIn(max = 420.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("protocol-self-test", protoText))
                                    showMessage(AppLang.bi(english, "已复制自测结果", "Result copied"))
                                }
                            ) { Text(AppLang.bi(english, "复制", "Copy")) }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = { protocolTestText = null },
                                enabled = !protocolTestRunning,
                            ) { Text(AppLang.bi(english, "关闭", "Close")) }
                        },
                    )
                }

                val impUri = pendingImportUri
                if (impUri != null) {
                    PassphraseDialog(
                        title = AppLang.bi(english, "解密并导入 .musebackup", "Import .musebackup"),
                        subtitle = AppLang.bi(
                            english,
                            "输入导出备份时设置的口令，所有账号、登录态和快捷指令将自动导入。",
                            "Enter the backup passphrase to restore accounts, sessions, and quick prompts.",
                        ),
                        confirmLabel = AppLang.bi(english, "解密导入", "Import"),
                        isEn = english,
                        onDismiss = { pendingImportUri = null },
                        onConfirm = { pass ->
                            pendingImportUri = null
                            importBackupFromUri(impUri, pass)
                        },
                    )
                }

                val expUri = pendingExportUri
                if (expUri != null) {
                    PassphraseDialog(
                        title = AppLang.bi(english, "加密导出 .musebackup", "Export .musebackup"),
                        subtitle = AppLang.bi(
                            english,
                            "使用 AES-256-GCM 加密打包全部账号与 Cookie，可直接导入 macOS / Windows 桌面端。",
                            "Encrypts all accounts and cookies with AES-256-GCM for macOS / Windows sync.",
                        ),
                        confirmLabel = AppLang.bi(english, "加密导出", "Export"),
                        isEn = english,
                        onDismiss = { pendingExportUri = null },
                        onConfirm = { pass ->
                            pendingExportUri = null
                            exportBackupToUri(expUri, pass)
                        },
                    )
                }
                } // imePadding Box
            }
        }
    }

    override fun onStart() {
        super.onStart()
        isAppForeground = true
        if (::remoteController.isInitialized) {
            // Remote-host home is the default screen: connect on
            // foreground whenever paired (no-op when unpaired).
            remoteController.ensureConnected()
        }
    }

    override fun onResume() {
        super.onResume()
        hasNotificationPerm = MuseNotificationHelper.hasNotificationPermission(this)
        val apk = pendingInstallApk
        if (apk != null && apk.exists() && isAppForeground) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingInstallApk = null
                promptedUnknownSourcesForPending = false
                try {
                    UpdateInstaller.launchApkInstaller(this, apk)
                    showUpdateDialog = false
                } catch (e: Exception) {
                    showMessage(e.message ?: AppLang.bi(isEn(), "拉起安装器失败", "Failed to launch installer"))
                }
            } else if (!promptedUnknownSourcesForPending) {
                promptedUnknownSourcesForPending = true
                showMessage(
                    AppLang.bi(
                        isEn(),
                        "请先允许安装未知来源应用，授权后将自动安装更新",
                        "Allow installing unknown apps to finish the update",
                    )
                )
                try {
                    unknownSourcesLauncher.launch(UpdateInstaller.createUnknownSourcesIntent(this))
                } catch (_: Exception) {
                    pendingInstallApk = null
                    promptedUnknownSourcesForPending = false
                }
            }
        }
    }

    override fun onStop() {
        isAppForeground = false
        if (::remoteController.isInitialized) {
            remoteController.onAppBackground()
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(MuseNotificationHelper.EXTRA_OPEN_UPDATE, false)) {
            showSettings = true
            UpdateCheckCache.load(applicationContext)?.info?.let { cachedInfo ->
                updateInfo = cachedInfo
                if (cachedInfo.hasUpdate) showUpdateDialog = true
            }
            return
        }
        if (handleRemoteIntent(intent)) return
        val targetId = intent.getStringExtra(MuseNotificationHelper.EXTRA_ACCOUNT_ID) ?: return
        val acc = appState.accounts.firstOrNull { it.id == targetId } ?: return
        showSettings = false
        selectAccount(acc)
    }

    override fun onDestroy() {
        webViewPool.destroyAll()
        super.onDestroy()
    }

    /**
     * Remote entry points: musemux://pair deep link and the keep-alive
     * notification. Returns true when the intent was consumed here.
     */
    private fun handleRemoteIntent(intent: Intent?): Boolean {
        if (intent == null || !::remoteController.isInitialized) return false
        val data = intent.data
        if (data != null && ((data.scheme == "musemux" && data.host == "pair") ||
                data.toString().contains("pair="))
        ) {
            localMode = false
            showRemote = false
            when (val result = RemotePairing.parseScannedPairing(data.toString())) {
                is ScannedPairing.Relay -> remoteController.startPairing(result.payload)
                is ScannedPairing.Lan -> {
                    showMessage("已识别局域网配对链接，正在直连 ${result.payload.hostUrl} …")
                    remoteController.startLanPairing(result.payload)
                }
                is ScannedPairing.Error -> showMessage(result.message)
            }
            return true
        }
        if (intent.getBooleanExtra(RemoteKeepAliveService.EXTRA_OPEN_REMOTE, false)) {
            localMode = false
            val openApprovals = intent.getBooleanExtra(
                RemoteKeepAliveService.EXTRA_OPEN_APPROVALS, false,
            )
            if (openApprovals) {
                // Approval notification: straight to the approval page,
                // focused on that card (1.13.1).
                showRemote = false
                focusApprovals = false
                approvalFocusCardId = intent.getStringExtra(
                    RemoteKeepAliveService.EXTRA_APPROVAL_CARD_ID,
                )
                showApprovals = true
            } else {
                showApprovals = false
                showRemote = true
                focusApprovals = false
            }
            remoteController.ensureConnected()
            // Re-pull pending cards right away (notification tap path).
            lifecycleScope.launch { remoteController.refreshConfirmations() }
            return true
        }
        return false
    }

    /**
     * New confirmation cards: post a system notification per card
     * (capped), unless the user is already looking at the remote page.
     * Tapping opens the approval list. If the app was killed with
     * keep-alive off this never runs — opening the app re-pulls.
     */
    private fun notifyRemoteConfirmations(
        cards: List<org.museswitcher.android.data.remote.RemoteConfirmation>,
    ) {
        // Approval alerts have their own switch; the task-completion
        // switch must not silence confirmation cards (batch A 7+8).
        if (!appState.settings.approvalNotificationsEnabled) return
        if (isAppForeground && (showApprovals || showRemote || !localMode)) return
        if (!MuseNotificationHelper.hasNotificationPermission(this)) return
        cards.take(3).forEach { card ->
            MuseNotificationHelper.notifyRemoteConfirmation(
                context = applicationContext,
                card = card,
                isEn = isEn(),
            )
        }
    }

    private fun handleAccountStatusUpdate(accId: String, authState: String, botState: String) {
        val prev = appState.accounts.firstOrNull { it.id == accId }
        mutateAccount(accId) { it.copy(authState = authState, botState = botState) }
        if (accId != appState.activeAccountId && botState == "idle") {
            webViewPool.pauseIfBackgroundIdle(accId)
        }
        if (prev == null) return
        val shouldNotifyBackground = !isAppForeground || accId != appState.activeAccountId
        if (!shouldNotifyBackground) return

        if (prev.botState != "needs_auth" && botState == "needs_auth" &&
            appState.settings.approvalNotificationsEnabled
        ) {
            MuseNotificationHelper.notifyAccountEvent(
                context = applicationContext,
                accountId = accId,
                alias = prev.alias,
                isApproval = true,
                isEn = isEn(),
            )
        } else if (prev.botState == "working" && botState == "idle" &&
            appState.settings.notificationsEnabled
        ) {
            MuseNotificationHelper.notifyAccountEvent(
                context = applicationContext,
                accountId = accId,
                alias = prev.alias,
                isApproval = false,
                isEn = isEn(),
            )
        }
    }

    private fun handleToggleNotifications(enabled: Boolean) {
        if (!enabled) {
            updateSettings(appState.settings.copy(notificationsEnabled = false))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !MuseNotificationHelper.hasNotificationPermission(this)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            MuseNotificationHelper.ensureChannel(applicationContext, isEn())
            updateSettings(appState.settings.copy(notificationsEnabled = true))
        }
    }

    private fun handleToggleApprovalNotifications(enabled: Boolean) {
        if (!enabled) {
            updateSettings(
                appState.settings.copy(approvalNotificationsEnabled = false),
            )
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !MuseNotificationHelper.hasNotificationPermission(this)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            MuseNotificationHelper.ensureApprovalChannel(applicationContext, isEn())
            updateSettings(
                appState.settings.copy(approvalNotificationsEnabled = true),
            )
        }
    }

    private fun runSwitchBestQuota() {
        val best = AccountRouting.pickBestQuotaAccount(appState.accounts, excludeId = null)
        if (best == null) {
            showMessage(AppLang.bi(isEn(), "暂无可切换的健康账号", "No available account to switch to"))
            return
        }
        if (best.id == appState.activeAccountId) {
            showMessage(AppLang.bi(isEn(), "当前「${best.alias}」已是额度最充裕账号", "\"${best.alias}\" already has the best quota"))
            return
        }
        selectAccount(best)
        val rem = AccountRouting.remainingQuotaPercent(best)
        val suffix = rem?.let { AppLang.bi(isEn(), "（剩余 $it%）", " ($it% left)") } ?: ""
        showMessage(AppLang.bi(isEn(), "已切至最充裕号「${best.alias}」$suffix", "Switched to \"${best.alias}\"$suffix"))
    }

    private fun runContinueHandoff() {
        val current = appState.accounts.firstOrNull { it.id == appState.activeAccountId } ?: return
        val target = AccountRouting.pickBestQuotaAccount(appState.accounts, excludeId = current.id)
        if (target == null) {
            showMessage(AppLang.bi(isEn(), "没有其他可用账号可接力续聊", "No other healthy account available for handoff"))
            return
        }
        showMessage(AppLang.bi(isEn(), "正在提取上下文并切往「${target.alias}」…", "Extracting context for \"${target.alias}\"…"))
        webViewPool.extractActiveTranscript { transcript ->
            val prompt = AccountRouting.buildContinueHandoffPrompt(
                rawTranscript = transcript,
                sourceAlias = current.alias,
                isEn = isEn(),
            )
            selectAccount(target)
            webViewPool.injectTextToAccount(target, prompt) { ok ->
                if (ok) {
                    showMessage(
                        AppLang.bi(
                            isEn(),
                            "已将上下文填入「${target.alias}」输入框，点击发送即可续聊",
                            "Context filled into \"${target.alias}\" composer — tap Send to continue",
                        )
                    )
                } else {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Muse Handoff", prompt))
                    showMessage(
                        AppLang.bi(
                            isEn(),
                            "已切到「${target.alias}」并将续聊上下文复制到剪贴板，页面加载后粘贴即可",
                            "Switched to \"${target.alias}\" and copied context to clipboard — paste once loaded",
                        )
                    )
                }
            }
        }
    }

    private fun insertQuickPrompt(prompt: QuickPromptRecord) {
        val current = appState.accounts.firstOrNull { it.id == appState.activeAccountId } ?: return
        webViewPool.injectTextToAccount(current, prompt.content) { ok ->
            if (ok) {
                showMessage(AppLang.bi(isEn(), "已填入：${prompt.label}", "Inserted: ${prompt.label}"))
            } else {
                showMessage(AppLang.bi(isEn(), "未找到页面输入框，请进入对话页后再试", "Composer not found — open a chat first"))
            }
        }
    }

    private fun persist(next: PersistedAppState) {
        synchronized(stateLock) {
            appState = next
            store.save(next)
        }
    }

    private fun createGroup(name: String, members: List<MemberKey>, workflowMode: String) {
        val group = GroupChatRecord(
            id = UUID.randomUUID().toString().lowercase(),
            name = name,
            members = members,
            createdAtMs = System.currentTimeMillis(),
            workflowMode = workflowMode,
        )
        persist(
            appState.copy(
                groupChats = appState.groupChats + group,
                activeGroupId = group.id,
            ),
        )
    }

    private fun runGroupSend(
        groupId: String,
        content: String,
        attachments: List<GroupChatAttachment>,
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            val err = runCatching {
                groupDispatcher.sendGroupMessage(groupId, content, attachments)
            }.getOrElse { it.message ?: "群聊派活失败" }
            if (err != null) showMessage(err)
        }
    }

    /**
     * DOM channel (milestone B fallback): fill the account composer via
     * the existing injectTextToAccount, click send via the bridge, then
     * poll the transcript for the reply. Serialized globally because the
     * WebView pool has a single visible container / inject generation.
     * Attachments cannot ride this channel: with images present the
     * composer is filled and the user attaches + sends manually, so a
     * turn never silently runs without its image.
     */
    private fun domChannel(): DomChannel = object : DomChannel {
        override suspend fun domTurn(
            account: AccountRecord,
            prompt: String,
            attachments: List<GroupChatAttachment>,
            onPartial: (String) -> Unit,
        ): String = domMutex.withLock {
            val prevActiveId = appState.activeAccountId
            try {
                val before = extractTranscript(account)
                val filled = suspendCancellableCoroutine { cont ->
                    webViewPool.injectTextToAccount(account, prompt) { ok ->
                        if (cont.isActive) cont.resume(ok)
                    }
                }
                if (!filled) {
                    throw DomException(
                        "error",
                        "DOM 通道未能填入输入框（页面未就绪或未登录），消息未发送",
                    )
                }
                if (attachments.isNotEmpty()) {
                    throw DomException(
                        "filled_only",
                        "已填入「${account.alias}」输入框：图片无法随 DOM 通道发送，" +
                            "请打开该账号页手动附图后发送",
                    )
                }
                delay(450)
                val clicked = suspendCancellableCoroutine { cont ->
                    webViewPool.clickSendInAccount(account) { ok ->
                        if (cont.isActive) cont.resume(ok)
                    }
                }
                if (!clicked) {
                    throw DomException(
                        "filled_only",
                        "已填入「${account.alias}」输入框但未找到发送按钮，请打开该账号页手动发送",
                    )
                }
                // Poll for the reply: new transcript blocks beyond the
                // pre-send snapshot, stable across two polls while idle.
                val beforeBlocks = transcriptBlocks(before)
                var candidate = ""
                var stablePolls = 0
                val deadline = System.currentTimeMillis() + 240_000
                while (System.currentTimeMillis() < deadline) {
                    delay(3_000)
                    val blocks = transcriptBlocks(extractTranscript(account))
                    val fresh = blocks.drop(beforeBlocks.size)
                        .filter { it.isNotBlank() }
                        .filterNot { block ->
                            prompt.take(40).isNotBlank() &&
                                block.contains(prompt.take(40))
                        }
                    val last = fresh.lastOrNull().orEmpty()
                    if (last.isNotBlank() && last != candidate) {
                        candidate = last
                        stablePolls = 0
                        onPartial(candidate)
                    } else if (last.isNotBlank()) {
                        stablePolls += 1
                        val botState = appState.accounts
                            .firstOrNull { it.id == account.id }?.botState
                        if (stablePolls >= 2 && botState != "working") {
                            return@withLock candidate
                        }
                    }
                }
                if (candidate.isNotBlank()) return@withLock candidate
                throw DomException(
                    "error",
                    "已通过 DOM 发送，回复未确认（未自动重发以防重复），请到该账号页查看",
                )
            } finally {
                // injectTextToAccount switches the visible account; restore.
                if (prevActiveId != null && prevActiveId != account.id) {
                    appState.accounts.firstOrNull { it.id == prevActiveId }?.let { prev ->
                        selectAccount(prev)
                    }
                }
            }
        }
    }

    private suspend fun extractTranscript(account: AccountRecord): String =
        suspendCancellableCoroutine { cont ->
            webViewPool.extractTranscriptFromAccount(account) { text ->
                if (cont.isActive) cont.resume(text)
            }
        }

    private fun transcriptBlocks(transcript: String): List<String> =
        transcript.split("\n\n---\n\n").map { it.trim() }.filter { it.isNotEmpty() }


    /**
     * Milestone-A protocol self-test on the active account: cookie probe,
     * ensure-session, 5 send/reply rounds, interrupt reconciliation.
     * Cookies stay in memory (stdin to the sidecar); the dialog shows
     * counts/session/kind/reply previews only.
     */
    private fun runProtocolSelfTest() {
        if (protocolTestRunning) return
        val account = appState.accounts.firstOrNull { it.id == appState.activeAccountId }
        if (account == null) {
            showMessage(AppLang.bi(isEn(), "请先选择一个账号", "Select an account first"))
            return
        }
        protocolTestRunning = true
        protocolTestText = "账号「${account.alias}」· 会话「${ProtocolSelfTest.TEST_TITLE}」\n开始自测…"
        lifecycleScope.launch {
            try {
                val channel = ProtocolChannel(applicationContext) { acc ->
                    webViewPool.exportCookiesFromProfile(acc)
                }
                val report = withContext(Dispatchers.IO) {
                    ProtocolSelfTest.run(channel, account) { stage ->
                        runOnUiThread {
                            protocolTestText = (protocolTestText ?: "") + "\n" + stage
                        }
                    }
                }
                protocolTestText = report.summary
            } catch (e: Exception) {
                protocolTestText = (protocolTestText ?: "") +
                    "\n✗ 自测异常：${e.javaClass.simpleName}: ${e.message}"
            } finally {
                protocolTestRunning = false
            }
        }
    }

    private fun showMessage(msg: String) {
        toastMessage = msg
    }

    private fun updateSettings(next: AppSettings) {
        if (!next.autoSyncEnabled) autoSyncPassphraseInMemory = null
        persist(appState.copy(settings = next))
        webViewPool.updateSettings(next)
    }

    /** Milestone D: dismiss one conflict copy (index) or all (-1). */
    private fun dismissSyncConflict(index: Int) {
        val conflicts = appState.syncState.conflicts
        val next = when {
            index == -1 -> emptyList()
            index in conflicts.indices -> conflicts.filterIndexed { i, _ -> i != index }
            else -> return
        }
        persist(appState.copy(syncState = appState.syncState.copy(conflicts = next)))
        showMessage(
            AppLang.bi(
                isEn(),
                if (index == -1) "已清空全部冲突副本" else "已清除该冲突副本",
                if (index == -1) "All conflict copies cleared" else "Conflict copy dismissed",
            )
        )
    }

    // ---- 1.13.7 login-state sync (receive / clear / Mac logout) ----------

    private fun loginSyncAudit(action: String, alias: String, source: String) {
        persist(
            appState.copy(
                loginSyncAudit = (appState.loginSyncAudit + LoginSyncAuditRecord(
                    atMs = System.currentTimeMillis(),
                    action = action, alias = alias, source = source,
                )).takeLast(100),
            ),
        )
    }

    /** Receive button in settings: LAN E2E pull, inject, wrap-store. */
    private fun receiveLoginSync() {
        lifecycleScope.launch {
            try {
                showMessage(
                    AppLang.bi(
                        isEn(),
                        "正在经局域网加密通道接收登录态…",
                        "Receiving login state over the LAN encrypted channel…",
                    ),
                )
                val data = remoteController.pullLoginSync()
                val received = LoginSync.parsePullResponse(data)
                val hostName = data["hostName"]?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                } ?: ""
                withContext(Dispatchers.Main) {
                    var accounts = appState.accounts
                    var synced = appState.syncedLogins
                    val aliases = mutableListOf<String>()
                    for (rec in received) {
                        val existing = LoginSync.matchLocalAccount(rec, accounts)
                        val local = existing ?: AccountRecord(
                            id = rec.macAccountId,
                            alias = rec.alias,
                            email = rec.email,
                            avatarColor = AVATAR_PALETTE[
                                accounts.size % AVATAR_PALETTE.size
                            ],
                            authState = "authenticated",
                        ).also { accounts = accounts + it }
                        if (existing != null && existing.authState == "logged_out") {
                            accounts = accounts.map {
                                if (it.id == local.id) {
                                    it.copy(authState = "authenticated")
                                } else {
                                    it
                                }
                            }
                        }
                        webViewPool.importCookiesToProfile(local, rec.cookies)
                        val (wrapIv, wrapped) = LoginSync.wrapCookies(rec.cookies)
                        synced = synced.filterNot {
                            it.macAccountId == rec.macAccountId
                        } + SyncedLoginRecord(
                            accountId = local.id,
                            macAccountId = rec.macAccountId,
                            alias = rec.alias,
                            syncedAtMs = System.currentTimeMillis(),
                            cookieCount = rec.cookies.size,
                            wrappedCookies = wrapped,
                            wrapIv = wrapIv,
                            hostName = hostName,
                        )
                        aliases.add(rec.alias)
                    }
                    val firstLocal = accounts.firstOrNull {
                        it.id in synced.map { r -> r.accountId }
                    }
                    persist(
                        appState.copy(
                            accounts = accounts, syncedLogins = synced,
                            activeAccountId = appState.activeAccountId
                                ?: firstLocal?.id,
                        ),
                    )
                    if (appState.activeAccountId == firstLocal?.id &&
                        firstLocal != null
                    ) {
                        webViewPool.showAccount(firstLocal)
                    }
                    aliases.forEach { loginSyncAudit("received", it, "mac-lan") }
                    showMessage(
                        AppLang.bi(
                            isEn(),
                            "已接收 ${aliases.size} 个账号登录态（${aliases.joinToString("、")}），" +
                                "切到本机模式即可免重登；若打开仍要登录，说明同步已过期，请手动登录或重新同步",
                            "Received login state for ${aliases.size} account(s); " +
                                "open local mode to use them. If asked to sign in, it expired — sign in manually or re-sync",
                        ),
                    )
                }
            } catch (e: Exception) {
                showMessage(
                    e.message ?: AppLang.bi(
                        isEn(),
                        "接收登录态失败，请确认 Mac 已勾选确认且手机与 Mac 同一局域网，或手动登录",
                        "Receive failed; confirm the Mac offer and same LAN, or sign in manually",
                    ),
                )
            }
        }
    }

    /** Clear one synced login locally (settings button). */
    private fun clearSyncedLogin(localAccountId: String) {
        val record = appState.syncedLogins
            .firstOrNull { it.accountId == localAccountId } ?: return
        val account = appState.accounts.firstOrNull { it.id == localAccountId }
        if (account != null) {
            val cookies = LoginSync.unwrapCookies(record.wrapIv, record.wrappedCookies)
            if (cookies != null) {
                webViewPool.clearSyncedCookies(account, cookies)
            } else {
                webViewPool.clearAccountSession(account)
            }
        }
        persist(
            appState.copy(
                syncedLogins = appState.syncedLogins
                    .filterNot { it.accountId == localAccountId },
            ),
        )
        loginSyncAudit("cleared_local", record.alias, "phone-settings")
        showMessage(
            AppLang.bi(
                isEn(),
                "已清除「${record.alias}」的同步登录态",
                "Cleared synced login for ${record.alias}",
            ),
        )
    }

    /**
     * Execute a verified Mac phone-logout command: clear the synced
     * cookies AND the account's WebView session, drop the record,
     * audit, and if the user is currently in that account, tell them
     * and leave local mode. Returns true so the ack is sent even if
     * the account is not present locally (goal state already met).
     */
    private suspend fun executePhoneLogout(
        macAccountId: String,
        alias: String,
    ): Boolean = withContext(Dispatchers.Main) {
        val record = appState.syncedLogins
            .firstOrNull { it.macAccountId == macAccountId }
        val localId = record?.accountId ?: macAccountId
        val account = appState.accounts.firstOrNull { it.id == localId }
        if (account != null) {
            webViewPool.clearAccountSession(account)
            if (account.authState != "logged_out") {
                mutateAccount(account.id) { it.copy(authState = "logged_out") }
            }
        }
        if (record != null) {
            persist(
                appState.copy(
                    syncedLogins = appState.syncedLogins
                        .filterNot { it.macAccountId == macAccountId },
                ),
            )
        }
        val label = record?.alias ?: alias.ifBlank { account?.alias ?: macAccountId }
        loginSyncAudit("logout_by_mac", label, "mac-command")
        if (appState.activeAccountId == localId && localMode) {
            localMode = false
            showSettings = false
            showMessage(
                AppLang.bi(
                    isEn(),
                    "「$label」已被 Mac 登出，手机登录态已清除，已回到账号列表",
                    "$label was signed out by the Mac; local login cleared",
                ),
            )
        } else {
            showMessage(
                AppLang.bi(
                    isEn(),
                    "「$label」已被 Mac 登出，手机登录态已清除",
                    "$label was signed out by the Mac; local login cleared",
                ),
            )
        }
        true
    }

    private fun selectAccount(account: AccountRecord) {
        if (appState.activeAccountId != account.id) {
            persist(appState.copy(activeAccountId = account.id))
        }
        webViewPool.showAccount(account)
    }

    private fun mutateAccount(accountId: String, transform: (AccountRecord) -> AccountRecord) {
        val updated = appState.accounts.map { if (it.id == accountId) transform(it) else it }
        persist(appState.copy(accounts = updated))
    }

    private fun saveAccount(
        existing: AccountRecord?,
        alias: String,
        note: String,
        timezone: String?,
        cookieText: String,
    ): Boolean {
        val parsedCookies = if (cookieText.isNotBlank()) {
            try {
                CookieParser.parseCookieInput(cookieText)
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "Cookie 格式无效", "Invalid cookie format"))
                return false
            }
        } else {
            emptyList()
        }
        val emailHint = CookieParser.extractEmailHint(parsedCookies)
        val expiryMs = CookieParser.summarizeExpiryMs(parsedCookies)

        val target: AccountRecord
        if (existing == null) {
            val id = UUID.randomUUID().toString()
            val color = AVATAR_PALETTE[appState.accounts.size % AVATAR_PALETTE.size]
            target = AccountRecord(
                id = id,
                alias = alias,
                email = emailHint,
                note = note,
                timezone = timezone,
                avatarColor = color,
                cookieExpiryMs = expiryMs,
            )
            persist(
                appState.copy(
                    accounts = appState.accounts + target,
                    activeAccountId = target.id,
                )
            )
        } else {
            target = existing.copy(
                alias = alias,
                note = note,
                timezone = timezone,
                email = emailHint ?: existing.email,
                cookieExpiryMs = expiryMs ?: existing.cookieExpiryMs,
            )
            mutateAccount(existing.id) { target }
        }

        if (parsedCookies.isNotEmpty()) {
            val count = webViewPool.importCookiesToProfile(target, parsedCookies)
            showMessage(
                AppLang.bi(
                    isEn(),
                    "已写入 $count 条 Cookie 至「${target.alias}」",
                    "Imported $count cookies into \"${target.alias}\"",
                )
            )
        }
        selectAccount(target)
        return true
    }

    private fun deleteAccount(account: AccountRecord) {
        webViewPool.deleteAccountProfile(account)
        val remaining = appState.accounts.filterNot { it.id == account.id }
        val nextActive = if (appState.activeAccountId == account.id) {
            remaining.firstOrNull()?.id
        } else {
            appState.activeAccountId
        }
        persist(
            appState.copy(
                accounts = remaining,
                activeAccountId = nextActive,
                groupChats = appState.groupChats.map { g ->
                    g.copy(members = g.members.filterNot {
                        it.kind == "muse" && it.id == account.id
                    })
                },
            ),
        )
        remaining.firstOrNull { it.id == nextActive }?.let { webViewPool.showAccount(it) }
        showMessage(
            AppLang.bi(
                isEn(),
                "已删除账号「${account.alias}」及其独立容器",
                "Deleted \"${account.alias}\" and its container",
            )
        )
    }

    private fun buildBackupPayload(): BackupPayload {
        val cookiesMap = LinkedHashMap<String, List<CookieSpec>>()
        for (acc in appState.accounts) {
            val list = webViewPool.exportCookiesFromProfile(acc)
            if (list.isNotEmpty()) cookiesMap[acc.id] = list
        }
        val dc = appState.desktopCollections
        return BackupPayload(
            version = 1,
            exportedAtMs = System.currentTimeMillis(),
            accounts = appState.accounts.map {
                BackupAccountDto(
                    id = it.id,
                    alias = it.alias,
                    email = it.email,
                    note = it.note,
                    tags = it.tags,
                    pinned = it.pinned,
                    timezone = it.timezone,
                    proxyUrl = it.proxyUrl,
                    createdAtMs = it.createdAtMs,
                    authState = if (it.authState == "ok") "authenticated" else it.authState,
                )
            },
            accountCookies = cookiesMap,
            quickPrompts = appState.settings.quickPrompts,
            // Typed groups are the source of truth (milestone B); fall
            // back to preserved raw desktop groups when none exist yet.
            groupChats = if (appState.groupChats.isNotEmpty()) {
                appState.groupChats.map {
                    MuseJson.encodeToJsonElement(GroupChatRecord.serializer(), it)
                }
            } else {
                dc.groupChats
            },
            // Typed external agents are the source of truth (P1);
            // encrypted backup only, never incremental sync.
            externalAgents = if (appState.externalAgents.isNotEmpty()) {
                appState.externalAgents.map {
                    MuseJson.encodeToJsonElement(ExternalAgentRecord.serializer(), it)
                }
            } else {
                dc.externalAgents
            },
            directChats = appState.directChats.map {
                MuseJson.encodeToJsonElement(DirectChatRecord.serializer(), it)
            },
            museCodeProviders = dc.museCodeProviders,
            skills = dc.skills,
            plugins = dc.plugins,
            siteAdapterOverrides = dc.siteAdapterOverrides,
        )
    }

    private fun mergeImportedPayload(payload: BackupPayload): String {
        val byId = appState.accounts.associateBy { it.id }.toMutableMap()
        var added = 0
        var updated = 0
        var cookieAccounts = 0

        for (dto in payload.accounts) {
            val normAuth = when (dto.authState) {
                "ok", "authenticated" -> "authenticated"
                "logged_out" -> "logged_out"
                else -> "unknown"
            }
            val existing = byId[dto.id]
            val merged = if (existing == null) {
                added += 1
                AccountRecord(
                    id = dto.id,
                    alias = dto.alias,
                    email = dto.email,
                    note = dto.note,
                    tags = dto.tags,
                    pinned = dto.pinned,
                    timezone = dto.timezone,
                    proxyUrl = dto.proxyUrl,
                    avatarColor = AVATAR_PALETTE[(byId.size) % AVATAR_PALETTE.size],
                    createdAtMs = dto.createdAtMs,
                    authState = normAuth,
                )
            } else {
                updated += 1
                existing.copy(
                    alias = dto.alias,
                    email = dto.email ?: existing.email,
                    note = dto.note.ifBlank { existing.note },
                    tags = dto.tags.ifEmpty { existing.tags },
                    pinned = dto.pinned,
                    timezone = dto.timezone ?: existing.timezone,
                    proxyUrl = dto.proxyUrl ?: existing.proxyUrl,
                    authState = if (normAuth != "unknown") normAuth else existing.authState,
                )
            }
            byId[merged.id] = merged

            val cookies = payload.accountCookies[dto.id].orEmpty()
            if (cookies.isNotEmpty()) {
                val n = webViewPool.importCookiesToProfile(merged, cookies)
                if (n > 0) cookieAccounts += 1
            }
        }

        val mergedPrompts = if (payload.quickPrompts.isNotEmpty()) {
            val map = LinkedHashMap<String, QuickPromptRecord>()
            appState.settings.quickPrompts.forEach { map[it.id] = it }
            payload.quickPrompts.forEach { map[it.id] = it }
            map.values.toList()
        } else {
            appState.settings.quickPrompts
        }

        // Merge typed group chats by id (milestone B): incoming wins
        // only when it carries at least as many messages, so a stale
        // backup never truncates local history.
        val incomingGroups = payload.groupChats.mapNotNull { el ->
            runCatching {
                MuseJson.decodeFromJsonElement(GroupChatRecord.serializer(), el)
            }.getOrNull()
        }
        val mergedGroupsById = appState.groupChats.associateBy { it.id }.toMutableMap()
        for (incoming in incomingGroups) {
            val existing = mergedGroupsById[incoming.id]
            if (existing == null || incoming.messages.size >= existing.messages.size) {
                mergedGroupsById[incoming.id] = incoming
            }
        }
        val mergedGroups = mergedGroupsById.values.toList()

        // P1: merge typed external agents + direct chats by id.
        val incomingAgents = payload.externalAgents.mapNotNull { el ->
            runCatching {
                MuseJson.decodeFromJsonElement(ExternalAgentRecord.serializer(), el)
            }.getOrNull()
        }
        val mergedAgentsById = appState.externalAgents.associateBy { it.id }.toMutableMap()
        for (incoming in incomingAgents) {
            mergedAgentsById[incoming.id] = incoming
        }
        val mergedAgents = mergedAgentsById.values.toList()
        val incomingDirect = payload.directChats.mapNotNull { el ->
            runCatching {
                MuseJson.decodeFromJsonElement(DirectChatRecord.serializer(), el)
            }.getOrNull()
        }
        val mergedDirectById = appState.directChats.associateBy { it.id }.toMutableMap()
        for (incoming in incomingDirect) {
            val existing = mergedDirectById[incoming.id]
            if (existing == null || incoming.messages.size >= existing.messages.size) {
                mergedDirectById[incoming.id] = incoming
            }
        }
        val mergedDirect = mergedDirectById.values.toList()

        val prevDc = appState.desktopCollections
        val nextDc = DesktopBackupCollections(
            groupChats = if (mergedGroups.isNotEmpty()) {
                mergedGroups.map {
                    MuseJson.encodeToJsonElement(GroupChatRecord.serializer(), it)
                }
            } else {
                payload.groupChats.ifEmpty { prevDc.groupChats }
            },
            externalAgents = if (mergedAgents.isNotEmpty()) {
                mergedAgents.map {
                    MuseJson.encodeToJsonElement(ExternalAgentRecord.serializer(), it)
                }
            } else {
                payload.externalAgents.ifEmpty { prevDc.externalAgents }
            },
            museCodeProviders = payload.museCodeProviders.ifEmpty { prevDc.museCodeProviders },
            skills = payload.skills.ifEmpty { prevDc.skills },
            plugins = payload.plugins.ifEmpty { prevDc.plugins },
            siteAdapterOverrides = payload.siteAdapterOverrides.ifEmpty { prevDc.siteAdapterOverrides },
        )

        val finalList = byId.values.toList()
        val nextActiveId = appState.activeAccountId?.takeIf { id -> finalList.any { it.id == id } }
            ?: finalList.firstOrNull()?.id
        persist(
            appState.copy(
                accounts = finalList,
                activeAccountId = nextActiveId,
                settings = appState.settings.copy(quickPrompts = mergedPrompts),
                desktopCollections = nextDc,
                groupChats = mergedGroups,
                externalAgents = mergedAgents,
                directChats = mergedDirect,
                activeDirectChatId = appState.activeDirectChatId
                    ?.takeIf { id -> mergedDirect.any { it.id == id } },
            )
        )
        finalList.firstOrNull { it.id == nextActiveId }?.let { webViewPool.showAccount(it) }
        return AppLang.bi(
            isEn(),
            "导入完成：新增 $added、更新 $updated 个账号，恢复 $cookieAccounts 个登录态",
            "Imported: +$added new, $updated updated, $cookieAccounts sessions restored",
        )
    }

    private fun importBackupFromUri(uri: Uri, passphrase: String) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在解密备份…", "Decrypting backup…")
            try {
                val raw = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { WebDavSync.readBoundedBytes(it) }
                        ?: throw IllegalStateException(AppLang.bi(isEn(), "无法读取所选文件", "Cannot read selected file"))
                }
                val payload = withContext(Dispatchers.Default) {
                    BackupCrypto.decryptEnvelopeBytes(raw, passphrase)
                }
                showMessage(mergeImportedPayload(payload))
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "导入失败", "Import failed"))
            } finally {
                busyStatus = null
            }
        }
    }

    private fun exportBackupToUri(uri: Uri, passphrase: String) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在加密导出…", "Encrypting backup…")
            try {
                val payload = buildBackupPayload()
                val json = withContext(Dispatchers.Default) {
                    BackupCrypto.encryptToJson(payload, passphrase)
                }
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException(AppLang.bi(isEn(), "无法写入目标文件", "Cannot write target file"))
                }
                showMessage(
                    AppLang.bi(
                        isEn(),
                        "已加密导出 ${payload.accounts.size} 个账号",
                        "Exported ${payload.accounts.size} encrypted accounts",
                    )
                )
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "导出失败", "Export failed"))
            } finally {
                busyStatus = null
            }
        }
    }

    private fun runTestWebDav(cfg: WebDavConfig) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在测试 WebDAV 连接…", "Testing WebDAV connection…")
            try {
                showMessage(WebDavSync.testConnection(cfg))
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "连接失败", "Connection failed"))
            } finally {
                busyStatus = null
            }
        }
    }

    private fun runPullWebDav(cfg: WebDavConfig, passphrase: String) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在从 WebDAV 拉取并解密…", "Pulling & decrypting from WebDAV…")
            try {
                val bytes = WebDavSync.pullBackupBytes(cfg)
                val payload = withContext(Dispatchers.Default) {
                    BackupCrypto.decryptEnvelopeBytes(bytes, passphrase)
                }
                showMessage(mergeImportedPayload(payload))
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "拉取失败", "Pull failed"))
            } finally {
                busyStatus = null
            }
        }
    }

    private fun runPushWebDav(cfg: WebDavConfig, passphrase: String) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在加密上传到 WebDAV…", "Encrypting & pushing to WebDAV…")
            try {
                val payload = buildBackupPayload()
                val json = withContext(Dispatchers.Default) {
                    BackupCrypto.encryptToJson(payload, passphrase)
                }
                showMessage(WebDavSync.pushBackup(cfg, json))
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "上传失败", "Push failed"))
            } finally {
                busyStatus = null
            }
        }
    }

    private fun runSyncNow(
        cfg: WebDavConfig,
        passphrase: String,
        forceReset: Boolean,
        silent: Boolean = false,
    ) {
        if (incrementalSyncInFlight) {
            if (!silent) showMessage(AppLang.bi(isEn(), "增量同步正在进行中，请稍候", "Sync already in progress"))
            return
        }
        incrementalSyncInFlight = true
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在增量同步…", "Incremental sync…")
            try {
                val result = withContext(Dispatchers.IO) {
                    SyncEngine.syncViaWebDav(
                        state = appState, cfg = cfg, passphrase = passphrase,
                        filesDir = filesDir, forceReset = forceReset,
                    ) { next ->
                        synchronized(stateLock) {
                            appState = next
                            store.save(next)
                        }
                    }
                }
                // Arm auto-sync for this session only when opted in.
                if (appState.settings.autoSyncEnabled && passphrase.length >= 12) {
                    autoSyncPassphraseInMemory = passphrase
                }
                // Same passphrase encrypts memory backups: arm it too.
                if (passphrase.length >= 12) {
                    memoryPassphraseInMemory = passphrase
                    memoryPassphraseArmed = true
                }
                if (!silent) showMessage(result.summary)
            } catch (e: Exception) {
                val msg = e.message ?: AppLang.bi(isEn(), "同步失败", "Sync failed")
                // Record the failure for the settings status line; local
                // account/group data is untouched on failure.
                persist(
                    appState.copy(
                        syncState = appState.syncState.copy(
                            lastStatus = "error", lastError = msg,
                        )
                    )
                )
                if (!silent) showMessage(msg)
            } finally {
                busyStatus = null
                incrementalSyncInFlight = false
            }
        }
    }

    private fun exportSyncPackageToUri(uri: Uri, passphrase: String) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在加密导出同步包…", "Encrypting sync package…")
            try {
                val bytes = withContext(Dispatchers.Default) {
                    SyncEngine.exportPackage(appState, passphrase, filesDir)
                }
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("无法写入目标文件")
                }
                showMessage(AppLang.bi(isEn(), "已导出增量同步包（不含 Cookie/登录态）", "Sync package exported (no cookies)"))
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "导出失败", "Export failed"))
            } finally {
                busyStatus = null
            }
        }
    }

    private fun importSyncPackageFromUri(uri: Uri, passphrase: String) {
        lifecycleScope.launch {
            busyStatus = AppLang.bi(isEn(), "正在解密同步包…", "Decrypting sync package…")
            try {
                val raw = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { WebDavSync.readBoundedBytes(it) }
                        ?: throw IllegalStateException("无法读取所选文件")
                }
                val (next, result) = withContext(Dispatchers.Default) {
                    SyncEngine.importPackage(appState, raw, passphrase, filesDir)
                }
                persist(next)
                showMessage(result.summary)
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "导入失败（本地未改动）", "Import failed (local unchanged)"))
            } finally {
                busyStatus = null
            }
        }
    }

    /**
     * Update check (1.13.2; 1.13.12 fallback + 6h cache): automatic
     * (silent) checks use the 6h cache — a fresh cached result only
     * refreshes the settings card. Manual checks always hit the
     * network. The GitHub API failing (403 rate limit on shared
     * proxy exits etc.) degrades to the releases/latest redirect
     * inside WebDavSync. A newly discovered version posts one
     * low-importance「版本更新」notification (its own channel, never
     * the approval channel); nothing downloads or installs without
     * the user's tap + system install confirmation. Failures are
     * persisted and shown durably on the settings card (manual ones
     * also toast); automatic failures never disturb, never refresh
     * the success timestamp, and retry on the next launch.
     */
    private fun runCheckUpdate(silent: Boolean) {
        lifecycleScope.launch {
            val cached = UpdateCheckCache.load(applicationContext)
            if (silent && UpdateCheckCache.isFresh(cached, System.currentTimeMillis())) {
                // Recompute hasUpdate against the installed version in
                // case the app was upgraded since the cache was saved.
                val info = cached!!.info.copy(
                    hasUpdate = WebDavSync.compareSemver(
                        cached.info.version, BuildConfig.VERSION_NAME,
                    ) > 0,
                )
                updateInfo = info
                return@launch
            }
            if (!silent) {
                busyStatus = AppLang.bi(isEn(), "正在检查 GitHub 最新版本…", "Checking GitHub releases…")
            }
            try {
                val info = WebDavSync.fetchLatestRelease(BuildConfig.VERSION_NAME)
                updateInfo = info
                updateCheckError = null
                var notifiedVersion = cached?.notifiedVersion
                if (info.hasUpdate && notifiedVersion != info.version) {
                    val summary = info.notesFor(isEn()).lineSequence()
                        .map { it.trim().trimStart('-', '*', ' ') }
                        .firstOrNull { it.isNotBlank() }
                        ?.take(120) ?: ""
                    MuseNotificationHelper.notifyUpdateAvailable(
                        applicationContext, info.tagName, summary, isEn(),
                    )
                    notifiedVersion = info.version
                }
                UpdateCheckCache.save(applicationContext, info, notifiedVersion)
                if (info.hasUpdate) {
                    showUpdateDialog = true
                } else if (!silent) {
                    showMessage(info.statusMessage(BuildConfig.VERSION_NAME, isEn()))
                }
            } catch (e: Exception) {
                val lastError = UpdateCheckCache.LastError(
                    kind = (e as? WebDavSync.UpdateCheckException)?.kind ?: "network",
                    message = e.message
                        ?: AppLang.bi(isEn(), "检查更新失败", "Update check failed"),
                    atMs = System.currentTimeMillis(),
                )
                updateCheckError = lastError
                UpdateCheckCache.saveError(applicationContext, lastError)
                if (!silent) {
                    showMessage(lastError.message)
                }
            } finally {
                if (!silent) busyStatus = null
            }
        }
    }

    private fun runInstallUpdate(info: ReleaseUpdateInfo) {
        if (updateDownloadProgress != null) return
        lifecycleScope.launch {
            updateDownloadProgress = 0.02f
            try {
                val apkFile = UpdateInstaller.downloadAndVerifyApk(
                    context = applicationContext,
                    info = info,
                    onProgress = { pct ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            updateDownloadProgress = pct
                        }
                    },
                )
                if (!isAppForeground) {
                    promptedUnknownSourcesForPending = false
                    pendingInstallApk = apkFile
                    showMessage(
                        AppLang.bi(
                            isEn(),
                            "SHA-256 校验通过，新版 APK 已就绪，回到应用将打开系统安装确认",
                            "Verified APK ready — return to app to install",
                        )
                    )
                } else {
                    val outcome = UpdateInstaller.launchApkInstaller(this@MainActivity, apkFile)
                    if (outcome == UpdateInstaller.InstallOutcome.PERMISSION_REQUIRED) {
                        promptedUnknownSourcesForPending = true
                        pendingInstallApk = apkFile
                        showMessage(
                            AppLang.bi(
                                isEn(),
                                "请开启「允许来自此来源的应用」，返回后将自动继续安装",
                                "Enable 'Install unknown apps' — returning will resume installation",
                            )
                        )
                        unknownSourcesLauncher.launch(UpdateInstaller.createUnknownSourcesIntent(this@MainActivity))
                    } else {
                        showUpdateDialog = false
                    }
                }
            } catch (e: Exception) {
                showMessage(e.message ?: AppLang.bi(isEn(), "应用内更新失败", "In-app update failed"))
            } finally {
                updateDownloadProgress = null
            }
        }
    }

    // ------------------------------------------------------ memory backup

    private fun armMemoryPassphrase(pass: String) {
        if (pass.trim().length < 12) {
            showMessage(
                AppLang.bi(
                    isEn(),
                    "同步/备份口令至少 12 位（与增量同步同一口令，双端一致）",
                    "Passphrase must be at least 12 chars (same as sync, both devices)",
                ),
            )
            return
        }
        memoryPassphraseInMemory = pass.trim()
        memoryPassphraseArmed = true
        showMessage(
            AppLang.bi(
                isEn(),
                "口令已设置（仅存内存，重启后需重新输入）",
                "Passphrase armed (memory only)",
            ),
        )
        runDueMemoryBackups()
    }

    /** Scheduled + launch catch-up backups; foreground + passphrase only. */
    private fun runDueMemoryBackups() {
        if (!isAppForeground) return
        if (memoryPassphraseInMemory == null) return
        val due = MemoryBackupEngine.dueAccounts(
            appState, System.currentTimeMillis(), memoryRunningAccounts,
        )
        due.forEach { runMemoryBackup(it.id) }
    }

    private fun runMemoryBackup(accountId: String) {
        val pass = memoryPassphraseInMemory
        if (pass == null) {
            showMessage(
                AppLang.bi(
                    isEn(),
                    "请先设置同步/备份口令（至少 12 位）再备份",
                    "Set the sync/backup passphrase first (min 12)",
                ),
            )
            return
        }
        if (accountId in memoryRunningAccounts) return
        memoryRunningAccounts = memoryRunningAccounts + accountId
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Concurrency cap 2; same account serial via the running set.
                val msg = memoryBackupSemaphore.withPermit {
                    runCatching {
                        memoryBackupRunner.backupAccount(accountId, pass)
                    }.getOrElse { it.message ?: "记忆备份失败" }
                }
                showMessage(msg)
            } finally {
                memoryRunningAccounts = memoryRunningAccounts - accountId
            }
        }
    }

    private fun runMemoryRestore(backupId: String, targetId: String, mode: String) {
        val pass = memoryPassphraseInMemory
        if (pass == null) {
            showMessage(
                AppLang.bi(
                    isEn(),
                    "请先设置同步/备份口令（至少 12 位）再恢复",
                    "Set the sync/backup passphrase first (min 12)",
                ),
            )
            return
        }
        if (targetId in memoryRunningAccounts) {
            showMessage(AppLang.bi(isEn(), "该账号正在备份/恢复中", "Account busy"))
            return
        }
        memoryRunningAccounts = memoryRunningAccounts + targetId
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val msg = memoryBackupSemaphore.withPermit {
                    runCatching {
                        memoryBackupRunner.restoreBackup(backupId, targetId, mode, pass)
                    }.getOrElse { it.message ?: "记忆恢复失败" }
                }
                showMessage(msg)
            } finally {
                memoryRunningAccounts = memoryRunningAccounts - targetId
            }
        }
    }

    private fun decideMemoryApproval(jobId: String, decision: String) {
        val job = appState.memoryBackupPendingJobs.firstOrNull { it.jobId == jobId }
        lifecycleScope.launch(Dispatchers.IO) {
            val msg = runCatching {
                memoryBackupRunner.decidePending(
                    jobId, decision, memoryPassphraseInMemory,
                )
            }.getOrElse { it.message ?: "确认处理失败" }
            showMessage(msg)
            if (job != null) {
                memoryRunningAccounts = memoryRunningAccounts - job.accountId
            }
        }
    }

    private fun previewMemoryBackup(backupId: String) {
        val pass = memoryPassphraseInMemory ?: return
        val record = appState.memoryBackups.firstOrNull { it.id == backupId } ?: return
        lifecycleScope.launch {
            try {
                val sections = withContext(Dispatchers.Default) {
                    MemorySnapshot.parse(
                        MemoryBackupCrypto.decryptSnapshot(record, pass),
                    ).preview()
                }
                memoryPreview = backupId to sections
            } catch (e: Exception) {
                showMessage(e.message ?: "预览失败")
            }
        }
    }

    private fun exportMemoryBackupToUri(uri: Uri, backupId: String) {
        val pass = memoryPassphraseInMemory
        val record = appState.memoryBackups.firstOrNull { it.id == backupId }
        if (pass == null || record == null) {
            showMessage(AppLang.bi(isEn(), "口令未设置或备份不存在", "No passphrase or backup"))
            return
        }
        lifecycleScope.launch {
            try {
                val text = withContext(Dispatchers.Default) {
                    MemoryBackupCrypto.decryptSnapshot(record, pass)
                }
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("无法写入目标文件")
                }
                showMessage(
                    AppLang.bi(
                        isEn(),
                        "已导出明文快照，请妥善保管",
                        "Plaintext snapshot exported — keep it safe",
                    ),
                )
            } catch (e: Exception) {
                showMessage(e.message ?: "导出失败")
            }
        }
    }

    private fun openExternalTrustedUrl(url: String) {
        if (!WebDavSync.isTrustedUrl(url)) {
            showMessage(AppLang.bi(isEn(), "已拦截不受信任的更新链接", "Blocked untrusted update URL"))
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            showMessage(AppLang.bi(isEn(), "未找到可用浏览器打开链接", "No browser app found to open link"))
        }
    }
}
