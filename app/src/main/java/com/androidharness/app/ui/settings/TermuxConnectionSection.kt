package com.androidharness.app.ui.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.androidharness.app.tools.TermuxRunCommand
import kotlinx.coroutines.launch

private const val TERMUX_PACKAGE_NAME = "com.termux"

/** Live diagnostics for the native Termux shell transport. The command test is user-triggered only. */
@Composable
internal fun TermuxConnectionSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshKey by remember { mutableStateOf(0) }
    var testing by remember { mutableStateOf(false) }
    var testOutput by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf<Boolean?>(null) }

    val installed = remember(refreshKey) {
        runCatching {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE_NAME, 0)
            true
        }.getOrDefault(false)
    }
    val permissionGranted = remember(refreshKey) {
        context.checkSelfPermission("com.termux.permission.RUN_COMMAND") == PackageManager.PERMISSION_GRANTED
    }

    SettingsHeader("Termux connection")
    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(Icons.Rounded.Terminal, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Existing Termux app", style = MaterialTheme.typography.titleMedium)
                    Text("Local agent shell · RUN_COMMAND", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                StatusText(
                    when {
                        !installed -> "Not installed"
                        testOk == true -> "Connected"
                        else -> "Not verified"
                    },
                    ok = testOk == true,
                )
            }

            TermuxDiagnosticRow("Termux package", if (installed) "Installed" else "Not found", installed)
            TermuxDiagnosticRow("RUN_COMMAND permission", if (permissionGranted) "Granted" else "Needs permission", permissionGranted)
            TermuxDiagnosticRow("External-app setting", "Verified by connection test", testOk == true)
            TermuxDiagnosticRow("Shared workspace", "Choose a folder accessible to both apps", null)

            testOutput?.let {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.medium) {
                    Text(it, Modifier.fillMaxWidth().padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (testOk == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = installed && permissionGranted && !testing,
                    onClick = {
                        testing = true
                        testOutput = null
                        testOk = null
                        scope.launch {
                            try {
                                val result = TermuxRunCommand(context).run(
                                    command = "printf 'ANDROIDHARNESS_TERMUX_OK\\n'; pwd",
                                    workingDirectory = "/data/data/com.termux/files/home",
                                    timeoutMs = 15_000,
                                    maxOutput = 2_000,
                                )
                                testOk = result.exitCode == 0
                                testOutput = buildString {
                                    append(if (result.exitCode == 0) "Test passed" else "Test failed (exit ${result.exitCode})")
                                    if (result.rawOutput.isNotBlank()) append("\\n").append(result.rawOutput.trim())
                                    if (result.rawStderr.isNotBlank()) append("\\n").append(result.rawStderr.trim())
                                }
                            } catch (error: Exception) {
                                testOk = false
                                testOutput = error.message ?: "Termux connection test failed."
                            } finally {
                                testing = false
                            }
                        }
                    },
                ) {
                    androidx.compose.material3.Icon(Icons.Rounded.Terminal, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (testing) "Testing…" else "Test connection")
                }
                OutlinedButton(onClick = { refreshKey++; testOutput = null; testOk = null }) {
                    androidx.compose.material3.Icon(Icons.Rounded.Refresh, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Refresh")
                }
            }
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")))
                },
            ) { Text("Open AndroidHarness app permissions") }
            Text(
                "If the test fails, enable allow-external-apps=true in Termux's termux.properties. " +
                    "The test checks the Termux service; the selected project folder must separately be shared with Termux.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TermuxDiagnosticRow(label: String, value: String, ok: Boolean?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.labelMedium,
            color = when (ok) {
                true -> MaterialTheme.colorScheme.primary
                false -> MaterialTheme.colorScheme.error
                null -> MaterialTheme.colorScheme.onSurfaceVariant
            })
    }
}
