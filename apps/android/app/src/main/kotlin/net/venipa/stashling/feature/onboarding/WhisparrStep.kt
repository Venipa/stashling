package net.venipa.stashling.feature.onboarding

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import net.venipa.stashling.LocalAppContainer
import net.venipa.stashling.R
import net.venipa.stashling.core.data.Backend
import net.venipa.stashling.core.data.Settings
import net.venipa.stashling.core.data.WhisparrAccount
import net.venipa.stashling.core.data.WhisparrDefaults
import net.venipa.stashling.core.downloads.DownloaderLists
import net.venipa.stashling.core.downloads.Downloaders
import net.venipa.stashling.core.downloads.fittedTo
import net.venipa.stashling.core.downloads.switchedTo
import net.venipa.stashling.core.whisp.WhispLogin
import net.venipa.stashling.core.whisp.WhispProbe
import net.venipa.stashling.core.whisparr.WhisparrError
import net.venipa.stashling.core.whisparr.WhisparrLogin
import net.venipa.stashling.core.whisparr.normalizeWhisparrUrl
import net.venipa.stashling.ds.ActionButton
import net.venipa.stashling.ds.CardTone
import net.venipa.stashling.ds.ConfirmSheet
import net.venipa.stashling.ds.StashSegmented
import net.venipa.stashling.ds.TonalCard
import net.venipa.stashling.feature.common.LOCAL_NETWORK_PERMISSION
import net.venipa.stashling.feature.common.LocalNetworkNotice
import net.venipa.stashling.feature.common.localNetworkMissing
import net.venipa.stashling.feature.settings.WhisparrDefaultsEditor

/**
 * Step 3, after the server choice. One form: address, then credentials (Whisparr: only when it asks, initialize.json is tried
 * first; Whisp: always, Sign in first, which makes a key of its own), with "Ignore certificate errors" under Advanced.
 * A probe guards the choice: a Whisp address under Whisparr offers a one-tap switch, a non-Whisp one under Whisp is refused.
 * After a verified connection the defaults are editable rows.
 */
@Composable
internal fun WhisparrStep(
    state: OnboardingState,
    finishLabel: String?,
    onNext: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val container = LocalAppContainer.current
    val settings = container.settings
    val kind = state.kind ?: Backend.WHISPARR
    var url by rememberSaveable { mutableStateOf("") }
    var needCreds by rememberSaveable { mutableStateOf(false) }
    // Index into the shown toggle: Whisp [Sign in, API key], Whisparr [API key, Sign in].
    var mode by rememberSaveable { mutableStateOf(0) }
    var username by rememberSaveable { mutableStateOf("") }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var ignoreCert by rememberSaveable { mutableStateOf(false) }
    // Secrets: plain remember, never saved state.
    var apiKey by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var setLater by remember { mutableStateOf(false) }
    var isWhisp by remember { mutableStateOf(false) }
    // A backend switch whose old lists were unreadable waits here for "Switch anyway".
    var pendingSwitch by remember { mutableStateOf<(() -> Unit)?>(null) }
    val account = state.whisparr
    val badUrl = stringResource(R.string.onboarding_err_whisparr_url)
    val tooOld = stringResource(R.string.onboarding_err_whisparr_version)
    val whisp = kind == Backend.WHISP
    val creds = whisp || needCreds
    val login = if (whisp) mode == 0 else mode == 1

    var denied by remember { mutableStateOf(false) }
    var connectAfterAsk by remember { mutableStateOf<() -> Unit>({}) }
    val askLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (granted) connectAfterAsk()
    }

    fun clearError() {
        error = null
        errorRes = null
        isWhisp = false
    }

    fun connect(permissionAsked: Boolean = false) {
        val base =
            try {
                normalizeWhisparrUrl(url)
            } catch (e: IllegalArgumentException) {
                error = badUrl
                errorRes = null
                return
            }
        if (creds && !login && apiKey.isBlank()) {
            return run {
                errorRes = R.string.onboarding_err_key_empty
                error = null
            }
        }
        if (creds && login && (username.isBlank() || password.isEmpty())) {
            return run {
                errorRes = R.string.onboarding_err_login_empty
                error = null
            }
        }
        if (!permissionAsked && context.localNetworkMissing()) {
            connectAfterAsk = { connect(true) }
            askLocalNetwork.launch(LOCAL_NETWORK_PERMISSION)
            return
        }
        busy = true
        clearError()
        scope.launch {
            try {
                // The guard behind the pick; unreachable (null) falls through to the normal errors below.
                when (WhispProbe.isWhisp(base, ignoreCert)) {
                    false -> if (whisp) return@launch run { errorRes = R.string.onboarding_err_not_whisp }

                    true -> if (!whisp) {
                        return@launch run {
                            errorRes = R.string.onboarding_err_is_whisp
                            isWhisp = true
                        }
                    }

                    null -> {}
                }
                val key =
                    when {
                        whisp && login -> WhispLogin.createKey(base, username.trim(), password, Build.MODEL, ignoreCert)
                        creds && !login -> apiKey.trim()
                        creds -> WhisparrLogin.fetchApiKey(base, username.trim(), password, ignoreCert)
                        else -> WhisparrLogin.fetchApiKey(base, null, null, ignoreCert)
                    }
                password = ""
                val acc = WhisparrAccount(base, key, ignoreCert, kind)
                val api = Downloaders.create(acc, settings)
                val status = api.status()
                if (!whisp && (status.version.substringBefore('.').toIntOrNull() ?: 0) < 3) {
                    error = tooOld
                    return@launch
                }
                // Defaults are a convenience: if either list fails the step still connects and the defaults are set later.
                val lists = api.lists()
                setLater = lists.roots == null || lists.profiles == null
                state.roots = lists.roots.orEmpty()
                state.profiles = lists.profiles.orEmpty()
                state.defaults = if (whisp) WhisparrDefaults(null, null, libraryId = lists.roots?.firstOrNull()?.id) else WhisparrDefaults(lists.roots?.firstOrNull()?.path, lists.profiles?.firstOrNull()?.id)
                // A switch to the other server keeps the presets and defaults, matched by name (misses ask again).
                val current = container.secrets.whisparr.value
                val oldLists = if (current != null && current.kind != kind) container.downloader.value?.lists() else null
                if (current != null && current.kind != kind) {
                    val carry = { s: Settings -> s.switchedTo(kind, oldLists ?: DownloaderLists(null, null, null), lists) }
                    val before = settings.settings.first()
                    val apply = {
                        state.carry = carry
                        state.defaults = carry(before).whisparr
                        state.whisparr = acc
                    }
                    val unreadable = oldLists == null || oldLists.roots == null || oldLists.profiles == null || oldLists.tags == null
                    val hasSetup = before.presets.isNotEmpty() || before.whisparr != WhisparrDefaults(null, null)
                    if (unreadable && hasSetup) pendingSwitch = apply else apply()
                    return@launch
                }
                state.carry = null
                // Same kind again (Reconnect): the user's Default survives, only what the new server lacks is refilled.
                if (current != null) state.defaults = settings.settings.first().whisparr.fittedTo(kind, lists)
                state.whisparr = acc
            } catch (e: CancellationException) {
                throw e
            } catch (e: WhisparrError.LoginRequired) {
                needCreds = true
                errorRes = R.string.onboarding_err_whisparr_login_required
            } catch (e: Exception) {
                errorRes = whisparrErrorText(e, kind)
            } finally {
                busy = false
            }
        }
    }

    pendingSwitch?.let { apply ->
        ConfirmSheet(
            title = stringResource(R.string.onboarding_switch_unreachable_title, (if (whisp) Backend.WHISPARR else Backend.WHISP).label),
            body = stringResource(R.string.onboarding_switch_unreachable_body),
            confirmLabel = stringResource(R.string.onboarding_switch_anyway),
            onConfirm = {
                pendingSwitch = null
                apply()
            },
            onDismiss = { pendingSwitch = null },
            destructive = false,
        )
    }

    StepScaffold(
        stringResource(if (whisp) R.string.onboarding_whisp_title else R.string.onboarding_whisparr_title),
        stringResource(
            when {
                account != null -> if (whisp) R.string.onboarding_whisp_defaults_body else R.string.onboarding_whisparr_defaults_body
                whisp -> R.string.onboarding_whisp_body
                else -> R.string.onboarding_whisparr_body
            },
        ),
        actions = {
            if (account == null) {
                ActionButton(stringResource(R.string.onboarding_connect), { connect() }, enabled = url.isNotBlank(), loading = busy, loadingText = stringResource(R.string.onboarding_connecting))
            } else {
                ActionButton(finishLabel ?: stringResource(R.string.onboarding_continue), onNext)
            }
        },
    ) {
        if (account == null) {
            CredentialField(url, {
                url = it
                clearError()
            }, stringResource(if (whisp) R.string.onboarding_whisp_url else R.string.onboarding_whisparr_url), keyboardType = KeyboardType.Uri, isError = error != null)
            if (creds) {
                StashSegmented(
                    listOf(stringResource(R.string.onboarding_mode_key), stringResource(R.string.onboarding_mode_signin)).let { if (whisp) it.reversed() else it },
                    mode,
                    {
                        mode = it
                        clearError()
                    },
                )
                if (!login) {
                    CredentialField(apiKey, { apiKey = it }, stringResource(R.string.onboarding_api_key), secret = true, paste = true)
                    if (whisp) Text(stringResource(R.string.onboarding_whisp_key_note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    CredentialField(username, { username = it }, stringResource(R.string.onboarding_username))
                    CredentialField(password, { password = it }, stringResource(R.string.onboarding_password), secret = true)
                    if (whisp) Text(stringResource(R.string.onboarding_whisp_login_note, Build.MODEL), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton({ advanced = !advanced }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.onboarding_advanced)) }
            if (advanced) {
                Row(Modifier.fillMaxWidth().clickable { ignoreCert = !ignoreCert }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(ignoreCert, { ignoreCert = it })
                    Text(stringResource(R.string.onboarding_ignore_cert), style = MaterialTheme.typography.bodyLarge)
                }
                if (ignoreCert) {
                    TonalCard(tone = CardTone.Error) { Text(stringResource(R.string.onboarding_ignore_cert_warning), style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (denied || (errorRes == R.string.onboarding_err_unreachable && context.localNetworkMissing())) LocalNetworkNotice() else (error ?: errorRes?.let { stringResource(it, kind.label) })?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            if (isWhisp) {
                TextButton({
                    state.kind = Backend.WHISP
                    mode = 0
                    clearError()
                }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.onboarding_switch_to_whisp)) }
            }
        } else {
            Text(stringResource(R.string.onboarding_connected_to, account.baseUrl), style = MaterialTheme.typography.titleMedium)
            val defaults = state.defaults ?: WhisparrDefaults(null, null)
            WhisparrDefaultsEditor(state.roots, state.profiles, defaults, kind) { state.defaults = it }
            if (setLater) Text(stringResource(R.string.onboarding_defaults_later), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
