package com.baestheorem.inbox

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.baestheorem.inbox.auth.AuthStore
import com.baestheorem.inbox.auth.AuthSession
import com.baestheorem.inbox.auth.ReauthPolicy
import com.baestheorem.inbox.data.Connectivity
import com.baestheorem.inbox.data.MailStore
import com.baestheorem.inbox.data.Prefs
import com.baestheorem.inbox.data.SnoozeStore
import com.baestheorem.inbox.gmail.MailtoDraft
import com.baestheorem.inbox.gmail.parseMailto
import com.baestheorem.inbox.gmail.withExtras
import com.baestheorem.inbox.ui.RootScreen
import com.baestheorem.inbox.ui.SetupWizard
import com.baestheorem.inbox.ui.Theme
import com.baestheorem.inbox.work.NewMailWorker
import com.baestheorem.inbox.work.MailWork
import kotlinx.coroutines.launch
import java.io.IOException

class MainActivity : ComponentActivity() {
    private var pendingThreadId: String? = null
    private var pendingDraft: MailtoDraft? = null
    // The intent's mailto: link has gone to the store, which saves it as a draft. Kept in
    // the saved state: a recreated activity (rotation, a restart after the process died)
    // still holds the intent, and opening it again would save a second draft.
    private var mailtoHandled = false
    private var store: MailStore? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        pendingThreadId = threadIdFrom(intent)
        mailtoHandled = savedInstanceState?.getBoolean(MAILTO_HANDLED) == true
        // Reopening the app from Recents delivers the link that started the task again.
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (!mailtoHandled && !fromHistory) pendingDraft = draftFrom(intent)
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Theme.pageBg)) {
                    App(
                        onStoreReady = { s ->
                            store = s
                            pendingThreadId?.let {
                                s.deepLinkThreadId.value = it
                                pendingThreadId = null
                            }
                            pendingDraft?.let {
                                s.composeDraft.value = it
                                pendingDraft = null
                                mailtoHandled = true
                            }
                        },
                        onSignedIn = { askForNotifications() },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(MAILTO_HANDLED, mailtoHandled)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        draftFrom(intent)?.let { d ->
            val s = store
            if (s != null) s.composeDraft.value = d else pendingDraft = d
            mailtoHandled = s != null
            return
        }
        val tid = threadIdFrom(intent) ?: return
        val s = store
        if (s != null) s.deepLinkThreadId.value = tid else pendingThreadId = tid
    }

    override fun onStart() {
        super.onStart()
        AppOpens.onStart()
    }

    override fun onStop() {
        AppOpens.onStop(isChangingConfigurations)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (!AuthStore.isSignedIn) return
        lifecycleScope.launch {
            val s = store ?: return@launch
            MailWork.sync(this@MainActivity)
            MailWork.send(this@MainActivity)
            if (s.canAccessGmail()) {
                try {
                    if (SnoozeStore.processDue() > 0) s.refresh()
                } catch (e: IOException) {
                    // A reconnect or a later background run will try again.
                }
            }
        }
    }

    /** inboxclone://thread/<id> reopens the exact thread; a bare link just raises the app. */
    private fun threadIdFrom(intent: Intent?): String? {
        val data = intent?.data ?: return null
        if (data.scheme != "inboxclone" || data.host != "thread") return null
        return data.pathSegments.firstOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** mailto: VIEW and SENDTO intents, with any EXTRA_* fields the sender added. */
    private fun draftFrom(intent: Intent?): MailtoDraft? {
        if (intent?.action != Intent.ACTION_VIEW && intent?.action != Intent.ACTION_SENDTO) return null
        val draft = parseMailto(intent.dataString) ?: return null
        return draft.withExtras(
            intent.getStringArrayExtra(Intent.EXTRA_EMAIL),
            intent.getStringArrayExtra(Intent.EXTRA_CC),
            intent.getStringArrayExtra(Intent.EXTRA_BCC),
            intent.getStringExtra(Intent.EXTRA_SUBJECT),
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
        )
    }

    private companion object {
        const val MAILTO_HANDLED = "mailtoHandled"
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

@Composable
private fun App(onStoreReady: (MailStore) -> Unit, onSignedIn: () -> Unit) {
    var signedIn by remember { mutableStateOf(AuthStore.isSignedIn) }
    var reauthorize by rememberSaveable { mutableStateOf(false) }
    val store: MailStore = viewModel()
    val context = androidx.compose.ui.platform.LocalContext.current
    if (!signedIn) {
        SetupWizard(onDone = { signedIn = AuthStore.isSignedIn })
        return
    }
    val expired by store.authExpired.collectAsState()
    val online by Connectivity.online.collectAsState()
    val open by AppOpens.opens.collectAsState()

    // Like other apps: a dead Google session puts sign-in up when the app opens. Once per
    // open, so backing out leaves the banner and the downloaded mail.
    LaunchedEffect(expired, online, open, reauthorize) {
        if (ReauthPolicy.shouldPrompt(
                expired, online, open, AppOpens.promptedOpen,
                sinceOpen = System.currentTimeMillis() - AppOpens.openedAt,
                showing = reauthorize, inFlight = AuthSession.inFlight,
            )) {
            AppOpens.promptedOpen = open
            AuthSession.consume()
            reauthorize = true
        }
    }

    LaunchedEffect(Unit) {
        onStoreReady(store)
        onSignedIn()
        if (Prefs.notifyNewMail) NewMailWorker.schedule(context)
        store.bootstrap()
    }

    RootScreen(
        store = store,
        onSignedOut = {
            store.clearForSignOut()
            signedIn = false
            reauthorize = false
            AuthSession.cancel()
        },
        onReauthorize = {
            AppOpens.promptedOpen = AppOpens.opens.value
            AuthSession.consume()
            reauthorize = true
        },
    )
    if (reauthorize) {
        // Keep the reader/editor alive beneath sign-in, so token expiry does
        // not take away downloaded mail or a reply the user is writing.
        val dismiss = {
            AuthSession.cancel()
            AppOpens.promptedOpen = AppOpens.opens.value
            reauthorize = false
        }
        SetupWizard(
            reauth = true,
            onDone = {
                AppOpens.promptedOpen = AppOpens.opens.value
                reauthorize = false
                store.bootstrap()
                MailWork.schedule(context)
            },
            onCancel = dismiss,
        )
        BackHandler { dismiss() }
    }
}
