package app.eddy.browser.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.eddy.browser.R
import app.eddy.browser.browser.BrowserViewModel
import app.eddy.browser.data.database.HostMapping
import app.eddy.browser.network.SecureDns
import app.eddy.browser.network.cleanHost
import app.eddy.browser.network.isDomainPattern
import app.eddy.browser.network.isIpLiteral
import app.eddy.browser.ui.components.CheckRow
import app.eddy.browser.ui.components.EddyIconButton
import app.eddy.browser.ui.components.EmptyState
import app.eddy.browser.util.str

/**
 * Hosts-file style mappings: a domain is sent to a fixed IP instead of whatever DNS answers, which is how a
 * private deployment on an intranet is reached by name. The list edits straight into the database, so a reload
 * of the page is all it takes to apply a change; the relay itself is wired up by [SecureDns].
 */
@Composable
fun HostMappingsSettings(vm: BrowserViewModel) {
    val mappings by remember { vm.hosts.rows() }.collectAsStateWithLifecycle(emptyList())
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<HostMapping?>(null) }

    if (mappings.isEmpty()) {
        EmptyState(Icons.Rounded.Dns, str(R.string.no_host_mappings), str(R.string.host_mappings_empty_hint))
    } else {
        SettingsGroup(str(R.string.host_mappings)) {
            mappings.forEachIndexed { i, mapping ->
                if (i > 0) GroupDivider()
                HostMappingRow(mapping, { editing = mapping }, { vm.hosts.setEnabled(mapping, it) }, { vm.hosts.remove(mapping) })
            }
        }
    }
    SettingsGroup {
        ActionRow(str(R.string.add_host_mapping), { adding = true }, str(R.string.add_host_mapping_hint), Icons.Rounded.Add)
    }
    SettingsFootnote(if (SecureDns.supported) str(R.string.host_mappings_footnote) else str(R.string.host_mappings_unsupported))

    // Adding starts from an empty row; a mapping with an id is edited in place.
    val editingMapping = editing ?: if (adding) HostMapping(host = "", ip = "") else null
    if (editingMapping != null) {
        HostMappingDialog(
            initial = editingMapping,
            onDismiss = { editing = null; adding = false },
            onSave = { vm.hosts.save(it); editing = null; adding = false },
        )
    }
}

@Composable
private fun HostMappingRow(mapping: HostMapping, onEdit: () -> Unit, onEnabled: (Boolean) -> Unit, onDelete: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 20.dp)
            .clickable(role = Role.Button, onClick = onEdit),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(mapping.host, style = MaterialTheme.typography.bodyLarge)
            Text(
                // Only a mapping limited to one port shows it; every other one answers on all ports.
                if (mapping.port == 0) "→ ${mapping.ip}" else "→ ${mapping.ip}:${mapping.port}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(mapping.enabled, onEnabled)
        EddyIconButton(Icons.Rounded.Delete, str(R.string.remove, mapping.host), onDelete)
    }
}

@Composable
private fun HostMappingDialog(initial: HostMapping, onDismiss: () -> Unit, onSave: (HostMapping) -> Unit) {
    var host by remember { mutableStateOf(initial.host) }
    var ip by remember { mutableStateOf(initial.ip) }
    var port by remember { mutableStateOf(if (initial.port == 0) "" else initial.port.toString()) }
    var enabled by remember { mutableStateOf(initial.enabled) }
    val hostOk = isDomainPattern(host)
    val ipOk = isIpLiteral(ip)
    val portOk = port.isBlank() || port.toIntOrNull()?.let { it in 1..65535 } == true

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(str(if (initial.id == 0L) R.string.add_host_mapping else R.string.edit_host_mapping)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    host, { host = it }, Modifier.fillMaxWidth(),
                    label = { Text(str(R.string.domain)) },
                    singleLine = true,
                    isError = host.isNotEmpty() && !hostOk,
                    supportingText = { Text(str(R.string.domain_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    ip, { ip = it }, Modifier.fillMaxWidth(),
                    label = { Text(str(R.string.target_ip)) },
                    singleLine = true,
                    isError = ip.isNotEmpty() && !ipOk,
                    supportingText = { Text(str(R.string.target_ip_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    // Digits only: an empty field means every port.
                    port, { port = it.filter(Char::isDigit) }, Modifier.fillMaxWidth(),
                    label = { Text(str(R.string.port_optional)) },
                    singleLine = true,
                    isError = !portOk,
                    supportingText = { Text(str(R.string.port_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                CheckRow(str(R.string.host_mapping_enabled), enabled) { enabled = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = hostOk && ipOk && portOk,
                onClick = {
                    onSave(
                        initial.copy(
                            host = cleanHost(host),
                            ip = ip.trim(),
                            port = port.toIntOrNull() ?: 0,
                            enabled = enabled,
                        ),
                    )
                },
            ) { Text(str(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.cancel)) } },
    )
}
