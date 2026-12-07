package cc.linebreak.feature.settings

import cc.linebreak.core.R as CoreR
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.TranscriptVerbosity
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.observe
import cc.linebreak.server.ServerSharedKeys
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Settings › Sessions: Composer (Return Key Sends, Agent Selection, Dictation), Transcript (Verbosity, Show Thinking) and
 * the default agent, and Session List (Group By, Open Sessions) and Show Sessions From (a switch per saved
 * server, the first five until Show All) while Session List Options is on. Replaces Settings › Composer.
 */
@Composable
fun SessionsSettingsView(store: SettingsStore) {
    val returnKeySends by remember { shared(SharedKeys.returnKeySends).flow }.collectAsState()
    val agentSelection by remember { shared(SharedKeys.agentSelection).flow }.collectAsState()
    val dictation by remember { shared(SharedKeys.dictation).flow }.collectAsState()
    val showThinking by remember { shared(SharedKeys.showThinking).flow }.collectAsState()
    val verbosity by remember { shared(SharedKeys.transcriptVerbosity).flow }.collectAsState()
    val defaultAgent by remember { shared(SharedKeys.defaultAgentID).flow }.collectAsState()
    val agents by remember { shared(ServerSharedKeys.knownPrimaryAgents).flow }.collectAsState()
    val send = { action: HomeSettingsFeature.Action -> store.send(SettingsFeature.Action.Settings(action)) }
    val composerHeader = stringResource(R.string.settings_sessions_composer_header)
    val transcriptHeader = stringResource(R.string.settings_sessions_transcript_header)
    val newSessionsHeader = stringResource(R.string.settings_sessions_new_sessions_header)
    val serverDefault = stringResource(R.string.settings_sessions_server_default)
    val currentServerID by store.observe { it.server?.persistenceID }
    var showsAllServers by rememberSaveable { mutableStateOf(false) }

    SettingsPageScaffold(title = stringResource(R.string.settings_sessions_title), store = store) {
        settingsSection(key = "return", header = composerHeader) {
            SettingsToggleRow(
                stringResource(R.string.settings_sessions_return_key_sends),
                checked = returnKeySends,
                onCheckedChange = { send(HomeSettingsFeature.Action.ReturnKeySendsChanged(it)) },
            )
            SettingsToggleRow(
                stringResource(CoreR.string.core_agent_selection_title),
                checked = agentSelection,
                onCheckedChange = { send(HomeSettingsFeature.Action.AgentSelectionChanged(it)) },
            )
            SettingsToggleRow(
                stringResource(R.string.settings_sessions_dictation),
                checked = dictation,
                onCheckedChange = { send(HomeSettingsFeature.Action.DictationChanged(it)) },
            )
        }
        settingsSection(key = "transcript", header = transcriptHeader) {
            VerbosityRow(verbosity) { send(HomeSettingsFeature.Action.TranscriptVerbosityChanged(it)) }
            SettingsDivider()
            SettingsToggleRow(
                stringResource(R.string.settings_sessions_show_thinking),
                checked = showThinking,
                onCheckedChange = { send(HomeSettingsFeature.Action.ShowThinkingChanged(it)) },
            )
        }

    }
}

@Composable
private fun VerbosityRow(verbosity: TranscriptVerbosity, onSelect: (TranscriptVerbosity) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsRowText(stringResource(R.string.settings_sessions_verbosity), null)
        val low = stringResource(R.string.settings_sessions_verbosity_low)
        val medium = stringResource(R.string.settings_sessions_verbosity_medium)
        val high = stringResource(R.string.settings_sessions_verbosity_high)
        SettingsSegmentedControl(
            options = TranscriptVerbosity.entries,
            selected = verbosity,
            title = {
                when (it) {
                    TranscriptVerbosity.Low -> low
                    TranscriptVerbosity.Medium -> medium
                    TranscriptVerbosity.High -> high
                }
            },
            onSelect = onSelect,
        )
        SettingsFooterText(
            when (verbosity) {
                TranscriptVerbosity.Low -> stringResource(R.string.settings_sessions_verbosity_low_summary)
                TranscriptVerbosity.Medium -> stringResource(R.string.settings_sessions_verbosity_medium_summary)
                TranscriptVerbosity.High -> stringResource(R.string.settings_sessions_verbosity_high_summary)
            },
        )
    }
}
