package net.venipa.stashling.feature.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import net.venipa.stashling.AppContainer
import net.venipa.stashling.LocalAppContainer
import net.venipa.stashling.core.data.Backend

/** The downloads server in use; Whisparr while none is connected (screens that need a name before a connect). */
@Composable
fun activeBackend(): Backend = LocalAppContainer.current.secrets.whisparr.collectAsState().value?.kind ?: Backend.WHISPARR

val AppContainer.backend: Backend get() = secrets.whisparr.value?.kind ?: Backend.WHISPARR
