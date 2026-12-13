package net.venipa.stashling.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import net.venipa.stashling.R
import net.venipa.stashling.core.data.Backend
import net.venipa.stashling.ds.GroupRow
import net.venipa.stashling.ds.StashlingIcons
import net.venipa.stashling.ds.TonalGroup

/** Step 2: which downloads server (or none). The Skip row is today's skip: on to the end, or out of a re-run. */
@Composable
internal fun ChoiceStep(
    rerun: Boolean,
    onPick: (Backend) -> Unit,
    onSkip: () -> Unit,
) = StepScaffold(stringResource(R.string.onboarding_choice_title), stringResource(R.string.onboarding_choice_body), actions = {}) {
    TonalGroup {
        GroupRow(Backend.WHISPARR.label, supporting = stringResource(R.string.onboarding_choice_whisparr_body), icon = StashlingIcons.Download, onClick = { onPick(Backend.WHISPARR) })
        GroupRow(Backend.WHISP.label, supporting = stringResource(R.string.onboarding_choice_whisp_body), icon = StashlingIcons.Download, onClick = { onPick(Backend.WHISP) })
        GroupRow(
            stringResource(if (rerun) R.string.onboarding_cancel else R.string.onboarding_skip),
            supporting = if (rerun) null else stringResource(R.string.onboarding_choice_skip_body),
            icon = StashlingIcons.Close,
            onClick = onSkip,
        )
    }
}
