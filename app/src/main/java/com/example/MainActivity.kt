package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.FolderShared
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.signOutUser
import com.example.data.VaultLockPreferences
import com.example.data.VaultRepository
import com.example.i18n.stringsFor
import com.example.model.AppLanguage
import com.example.model.PlanTier
import com.example.ui.VaultStage
import com.example.ui.VaultViewModel
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.DocumentVaultScreen
import com.example.ui.screens.PasswordVaultScreen
import com.example.ui.screens.RecoveryKeyScreen
import com.example.ui.screens.SecurityPrivacyScreen
import com.example.ui.screens.VaultLockScreen
import com.example.ui.screens.VaultSetupScreen
import com.example.ui.theme.DocumentsPrivacyTheme
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.launch

private enum class VaultTab {
    PASSWORDS,
    DOCUMENTS,
    SECURITY
}

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Block screenshots and screen recordings across the entire privacy vault
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        enableEdgeToEdge()
        setContent {
            DocumentsPrivacyTheme {
                AppNavigation()
            }
        }
    }
}

@Composable
fun AppNavigation(auth: FirebaseAuth = Firebase.auth) {
    val context = LocalContext.current
    val lockPrefs = remember(context) { VaultLockPreferences(context.applicationContext) }
    val preAuthLang by lockPrefs.preferredLanguage.collectAsStateWithLifecycle(initialValue = AppLanguage.HINGLISH)
    val scope = rememberCoroutineScope()

    var currentUser by remember { mutableStateOf(auth.currentUser) }
    DisposableEffect(auth) {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            currentUser = firebaseAuth.currentUser
        }
        auth.addAuthStateListener(listener)
        onDispose { auth.removeAuthStateListener(listener) }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(
            strings = stringsFor(preAuthLang),
            selectedLanguage = preAuthLang,
            onLanguageSelected = { lang ->
                scope.launch { lockPrefs.setPreferredLanguage(lang) }
            },
            onAuthSuccess = {
                currentUser = auth.currentUser
            }
        )
    } else {
        val uid = user.uid
        val displayName = user.displayName ?: user.email?.substringBefore("@") ?: "Vault User"
        key(uid) {
            AuthenticatedVaultHost(
                currentUserId = uid,
                initialDisplayName = displayName,
                onSignedOut = { currentUser = null }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AuthenticatedVaultHost(
    currentUserId: String,
    initialDisplayName: String,
    onSignedOut: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val vaultViewModel: VaultViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                val repo = VaultRepository(db)
                val prefs = VaultLockPreferences(app.applicationContext)
                VaultViewModel(
                    repository = repo,
                    lockPrefs = prefs,
                    currentUserId = currentUserId,
                    initialDisplayName = initialDisplayName,
                    onClearClipboard = {
                        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            clipboard.clearPrimaryClip()
                        } else {
                            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                        }
                    }
                )
            }
        }
    )

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vaultViewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> vaultViewModel.onAppBackgrounded()
                Lifecycle.Event.ON_START -> vaultViewModel.onAppForegrounded()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val stage by vaultViewModel.vaultStage.collectAsStateWithLifecycle()
    val language by vaultViewModel.language.collectAsStateWithLifecycle()
    val strings = remember(language) { stringsFor(language) }
    val isBusy by vaultViewModel.isBusy.collectAsStateWithLifecycle()
    val unlockError by vaultViewModel.unlockError.collectAsStateWithLifecycle()
    val failedAttempts by vaultViewModel.failedAttempts.collectAsStateWithLifecycle()
    val lockoutRemaining by vaultViewModel.lockoutRemainingSeconds.collectAsStateWithLifecycle()
    val canBio by vaultViewModel.canUseBiometricUnlock.collectAsStateWithLifecycle()
    val clipboardSeconds by vaultViewModel.clipboardSecondsRemaining.collectAsStateWithLifecycle()
    val showFreeLimit by vaultViewModel.showFreeLimitDialog.collectAsStateWithLifecycle()
    val statusMessage by vaultViewModel.statusMessage.collectAsStateWithLifecycle()
    val passwords by vaultViewModel.passwords.collectAsStateWithLifecycle()
    val documents by vaultViewModel.documents.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(statusMessage) {
        val msg = statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        vaultViewModel.clearStatusMessage()
    }

    LaunchedEffect(clipboardSeconds) {
        if (clipboardSeconds == 0) {
            // Optional subtle toast when auto-clear finishes is avoided unless user copied recently
        }
    }

    fun performSignOut() {
        vaultViewModel.lockVault()
        signOutUser(credentialManager, scope) {
            onSignedOut()
        }
    }

    when (val currentStage = stage) {
        VaultStage.Loading -> {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }

        is VaultStage.Error -> {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = currentStage.message,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(16.dp))
                TextButton(onClick = { performSignOut() }) {
                    Text(strings.signOutButton)
                }
            }
        }

        VaultStage.NeedsVaultSetup -> {
            VaultSetupScreen(
                strings = strings,
                selectedLanguage = language,
                initialName = vaultViewModel.initialDisplayName,
                isBusy = isBusy,
                errorMessage = unlockError,
                onLanguageSelected = { vaultViewModel.setLanguage(it) },
                onCreateVault = { name, mobile, masterPw, pin, bio ->
                    vaultViewModel.setupNewVault(name, mobile, masterPw, pin, bio)
                },
                onSignOut = { performSignOut() }
            )
        }

        is VaultStage.ShowRecoveryKey -> {
            RecoveryKeyScreen(
                strings = strings,
                recoveryKey = currentStage.recoveryKey,
                onContinue = { vaultViewModel.acknowledgeRecoveryKeySaved() }
            )
        }

        is VaultStage.Locked -> {
            VaultLockScreen(
                strings = strings,
                profile = currentStage.profile,
                isBusy = isBusy,
                unlockError = unlockError,
                failedAttempts = failedAttempts,
                lockoutRemainingSeconds = lockoutRemaining,
                canUseBiometricUnlock = canBio,
                onUnlockSecret = { secret, isPin -> vaultViewModel.unlockWithSecret(currentStage.profile, secret, isPin) },
                onBiometricSuccess = { vaultViewModel.unlockWithBiometric(currentStage.profile) },
                onRecoverWithKey = { recKey, newMaster, newPin ->
                    vaultViewModel.recoverWithRecoveryKey(currentStage.profile, recKey, newMaster, newPin)
                },
                onSignOut = { performSignOut() }
            )
        }

        is VaultStage.Unlocked -> {
            var activeTab by rememberSaveable { mutableStateOf(VaultTab.PASSWORDS) }
            var openPasswordSignal by remember { mutableIntStateOf(0) }
            var openDocumentSignal by remember { mutableIntStateOf(0) }

            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val useNavRail = maxWidth >= 700.dp

                Scaffold(
                    contentWindowInsets = WindowInsets.safeDrawing,
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = strings.appTitle,
                                    style = MaterialTheme.typography.titleLarge
                                )
                            },
                            actions = {
                                IconButton(
                                    onClick = {
                                        vaultViewModel.lockVault()
                                        Toast.makeText(context, strings.unlockTitle, Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.testTag("lock_now_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Lock,
                                        contentDescription = strings.lockNow
                                    )
                                }
                            }
                        )
                    },
                    floatingActionButton = {
                        if (activeTab != VaultTab.SECURITY) {
                            FloatingActionButton(
                                onClick = {
                                    if (activeTab == VaultTab.PASSWORDS) {
                                        openPasswordSignal++
                                    } else {
                                        openDocumentSignal++
                                    }
                                },
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary,
                                modifier = Modifier.testTag("vault_fab_add")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Add,
                                    contentDescription = if (activeTab == VaultTab.PASSWORDS) strings.addPassword else strings.addDocument
                                )
                            }
                        }
                    },
                    bottomBar = {
                        if (!useNavRail) {
                            NavigationBar {
                                VaultTab.entries.forEach { tab ->
                                    val selected = activeTab == tab
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { activeTab = tab },
                                        icon = {
                                            Icon(
                                                imageVector = tabIcon(tab, selected),
                                                contentDescription = tabLabel(tab, strings)
                                            )
                                        },
                                        label = { Text(tabLabel(tab, strings)) },
                                        modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}")
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        if (useNavRail) {
                            NavigationRail(modifier = Modifier.fillMaxHeight()) {
                                VaultTab.entries.forEach { tab ->
                                    val selected = activeTab == tab
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = { activeTab = tab },
                                        icon = {
                                            Icon(
                                                imageVector = tabIcon(tab, selected),
                                                contentDescription = tabLabel(tab, strings)
                                            )
                                        },
                                        label = { Text(tabLabel(tab, strings)) }
                                    )
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.TopCenter
                        ) {
                            Box(
                                modifier = Modifier
                                    .widthIn(max = 680.dp)
                                    .fillMaxSize()
                            ) {
                                val planTier = PlanTier.fromRaw(currentStage.profile.planTier)
                                when (activeTab) {
                                    VaultTab.PASSWORDS -> PasswordVaultScreen(
                                        strings = strings,
                                        passwords = passwords,
                                        planTier = planTier,
                                        clipboardSecondsRemaining = clipboardSeconds,
                                        onSavePassword = { id, cat, title, user, pw, note ->
                                            vaultViewModel.savePassword(id, cat, title, user, pw, note, planTier)
                                        },
                                        onDeletePassword = { vaultViewModel.deletePassword(it) },
                                        onStartClipboardTimer = { vaultViewModel.startClipboardClearTimer() },
                                        openEditorSignal = openPasswordSignal
                                    )

                                    VaultTab.DOCUMENTS -> DocumentVaultScreen(
                                        strings = strings,
                                        documents = documents,
                                        planTier = planTier,
                                        onSaveDocument = { id, cat, title, docNo, note, bytes, exp ->
                                            vaultViewModel.saveDocument(id, cat, title, docNo, note, bytes, exp, planTier)
                                        },
                                        onDeleteDocument = { vaultViewModel.deleteDocument(it) },
                                        openEditorSignal = openDocumentSignal
                                    )

                                    VaultTab.SECURITY -> SecurityPrivacyScreen(
                                        strings = strings,
                                        profile = currentStage.profile,
                                        selectedLanguage = language,
                                        passwordCount = passwords.size,
                                        documentCount = documents.size,
                                        onSelectLanguage = { vaultViewModel.setLanguage(it) },
                                        onToggleBiometric = { enabled ->
                                            vaultViewModel.toggleBiometricSetting(currentStage.profile, enabled)
                                        },
                                        onRotateRecoveryKey = { vaultViewModel.rotateRecoveryKey(currentStage.profile) },
                                        onDeleteAllData = {
                                            vaultViewModel.deleteAllDataAndSignOut {
                                                performSignOut()
                                            }
                                        },
                                        onSignOut = { performSignOut() }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showFreeLimit) {
                AlertDialog(
                    onDismissRequest = { vaultViewModel.dismissFreeLimitDialog() },
                    title = { Text(strings.freeLimitReachedTitle) },
                    text = { Text(strings.freeLimitReachedBody) },
                    confirmButton = {
                        TextButton(onClick = { vaultViewModel.dismissFreeLimitDialog() }) {
                            Text("OK")
                        }
                    }
                )
            }
        }
    }
}

private fun tabLabel(tab: VaultTab, strings: com.example.i18n.VaultStrings): String = when (tab) {
    VaultTab.PASSWORDS -> strings.tabPasswords
    VaultTab.DOCUMENTS -> strings.tabDocuments
    VaultTab.SECURITY -> strings.tabPrivacy
}

private fun tabIcon(tab: VaultTab, selected: Boolean) = when (tab) {
    VaultTab.PASSWORDS -> if (selected) Icons.Filled.Password else Icons.Outlined.Password
    VaultTab.DOCUMENTS -> if (selected) Icons.Filled.FolderShared else Icons.Outlined.FolderShared
    VaultTab.SECURITY -> if (selected) Icons.Filled.Shield else Icons.Outlined.Shield
}
