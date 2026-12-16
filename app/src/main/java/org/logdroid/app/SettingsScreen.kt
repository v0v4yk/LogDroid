package org.logdroid.app

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    preferences: ViewerPreferences,
    theme: String,
    locale: String,
    version: String,
    update: UpdateResult?,
    change: (String, String) -> Unit,
    checkUpdate: () -> Unit,
    close: () -> Unit
) {
    var automatic by remember { mutableStateOf(preferences.get("autoUpdate") == "on") }
    var scrollbar by remember { mutableStateOf(preferences.get("scrollbar")) }
    var indicator by remember { mutableStateOf(preferences.get("indicator")) }
    var minimum by remember { mutableStateOf(preferences.get("minimum")) }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.settings)) },
            navigationIcon = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } }
        )
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsHeading(R.string.settings_appearance)
            SettingChoice(R.string.settings_theme, theme, listOf("system" to stringResource(R.string.settings_system),
                "light" to stringResource(R.string.light_theme), "dark" to stringResource(R.string.dark_theme))) {
                change("theme", it)
            }
            SettingChoice(R.string.settings_language, locale, listOf("" to stringResource(R.string.settings_system),
                "ru" to "Русский", "en" to "English")) { change("locale", it) }
            SettingChoice(R.string.settings_scrollbar, scrollbar, listOf("auto" to stringResource(R.string.settings_auto),
                "always" to stringResource(R.string.settings_always), "never" to stringResource(R.string.settings_never))) {
                scrollbar = it
                change("scrollbar", it)
            }
            SettingChoice(R.string.settings_indicator, indicator, listOf("bar" to stringResource(R.string.settings_bar),
                "dot" to stringResource(R.string.settings_dot))) {
                indicator = it
                change("indicator", it)
            }
            HorizontalDivider()
            SettingsHeading(R.string.settings_logs)
            SettingChoice(R.string.settings_minimum, minimum,
                listOf("" to stringResource(R.string.filter_any)) + severityLevels.map { it to it }) {
                minimum = it
                change("minimum", it)
            }
            HorizontalDivider()
            SettingsHeading(R.string.settings_about)
            Text(stringResource(R.string.settings_version, version))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val setAutomatic: (Boolean) -> Unit = {
                    automatic = it
                    change("autoUpdate", if (it) "on" else "off")
                }
                androidx.compose.material3.Checkbox(automatic, onCheckedChange = setAutomatic)
                Text(stringResource(R.string.settings_auto_update))
            }
            Button(onClick = checkUpdate, enabled = update != UpdateResult.Checking) {
                Text(stringResource(R.string.settings_check_update))
            }
            val status = when (update) {
                UpdateResult.Checking -> R.string.settings_checking
                UpdateResult.Current -> R.string.settings_current
                UpdateResult.Failed -> R.string.settings_update_error
                is UpdateResult.Available -> R.string.update_message
                null -> null
            }
            status?.let {
                Text(if (update is UpdateResult.Available) stringResource(it, update.release.tag) else stringResource(it))
            }
        }
    }
}

@Composable
private fun SettingsHeading(@StringRes title: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun SettingChoice(@StringRes title: Int, value: String, choices: List<Pair<String, String>>, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(title), Modifier.weight(1f))
            Text(choices.firstOrNull { it.first == value }?.second ?: choices.first().second)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { (key, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = {
                    expanded = false
                    change(key)
                })
            }
        }
    }
}
