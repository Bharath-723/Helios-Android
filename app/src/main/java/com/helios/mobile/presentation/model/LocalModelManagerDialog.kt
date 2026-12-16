package com.helios.mobile.presentation.model

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.helios.mobile.domain.llm.ChecksumStatus
import com.helios.mobile.domain.llm.LocalExecutionBackend
import com.helios.mobile.domain.llm.LocalInferenceMetrics
import com.helios.mobile.domain.llm.LocalModelStatus
import com.helios.mobile.domain.llm.LocalRuntimeState
import com.helios.mobile.domain.llm.formatByteCount
import java.util.Locale

/**
 * Compact header pill surfacing local file installation and CPU runtime readiness.
 */
@Composable
fun LocalModelStatusChip(
    status: LocalModelStatus,
    runtimeState: LocalRuntimeState = LocalRuntimeState.Unloaded,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when (runtimeState) {
        is LocalRuntimeState.Loading -> when (runtimeState.backend) {
            LocalExecutionBackend.CPU -> "Model: Loading CPU..."
            LocalExecutionBackend.GPU -> "Model: Loading GPU (Exp)..."
        }
        is LocalRuntimeState.Ready -> when (runtimeState.backend) {
            LocalExecutionBackend.CPU -> "Model: CPU Ready"
            LocalExecutionBackend.GPU -> "Model: GPU Ready (Exp)"
        }
        is LocalRuntimeState.LoadFailed -> when (runtimeState.backend) {
            LocalExecutionBackend.GPU -> "Model: GPU failed"
            LocalExecutionBackend.CPU, null -> "Model: Load failed"
        }
        LocalRuntimeState.Unloaded -> when (status) {
            LocalModelStatus.Checking -> "Model: Checking..."
            is LocalModelStatus.NotInstalled -> "Model: Not installed"
            is LocalModelStatus.Importing -> {
                val pct = status.totalBytes?.takeIf { it > 0L }?.let { total ->
                    " ${(status.bytesCopied * 100L / total).coerceIn(0L, 100L)}%"
                } ?: ""
                "Model: Importing$pct"
            }
            is LocalModelStatus.Ready -> when (status.model.checksumStatus) {
                ChecksumStatus.MATCHED_EXPECTED -> "Model: Verified"
                ChecksumStatus.RECORDED_UNPINNED -> "Model: Installed"
            }
            is LocalModelStatus.Failed -> "Model: Check failed"
        }
    }

    AssistChip(
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
            )
        },
        modifier = modifier,
    )
}

/**
 * Modal dialog allowing users to inspect storage capacity, import `.litertlm` weights via SAF,
 * verify SHA-256 checksums, and explicitly load or unload the CPU LiteRT-LM runtime.
 */
@Composable
fun LocalModelManagerDialog(
    uiState: LocalModelUiState,
    onDismiss: () -> Unit,
    onExpectedSha256Change: (String) -> Unit,
    onPickModelFile: () -> Unit,
    onCancelImport: () -> Unit,
    onVerifyInstalled: () -> Unit,
    onRemoveModel: () -> Unit,
    onDismissFailure: () -> Unit,
    onRefresh: () -> Unit,
    onLoadCpuModel: () -> Unit = {},
    onLoadGpuModel: () -> Unit = {},
    onUnloadModel: () -> Unit = {},
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Local Model Storage",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }

                ModelSpecCard(uiState = uiState)
                ModelStatusCard(
                    status = uiState.status,
                    onCancelImport = onCancelImport,
                    onDismissFailure = onDismissFailure,
                )
                RuntimeBackendCard(
                    modelInstalled = uiState.status is LocalModelStatus.Ready,
                    isFileBusy = uiState.status is LocalModelStatus.Checking ||
                        uiState.status is LocalModelStatus.Importing,
                    runtimeState = uiState.runtimeState,
                    lastMetrics = uiState.lastMetrics,
                    onLoadCpuModel = onLoadCpuModel,
                    onLoadGpuModel = onLoadGpuModel,
                    onUnloadModel = onUnloadModel,
                )

                OutlinedTextField(
                    value = uiState.expectedSha256Input,
                    onValueChange = onExpectedSha256Change,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !uiState.isBusy && !uiState.isModelLoadedInRuntime,
                    label = { Text("Expected SHA-256 (optional)") },
                    placeholder = { Text("64 lowercase/uppercase hex characters") },
                    singleLine = true,
                    isError = uiState.validationError != null,
                    supportingText = {
                        Text(
                            text = uiState.validationError
                                ?: if (uiState.isModelLoadedInRuntime) {
                                    "Unload the CPU model before replacing or re-verifying files."
                                } else {
                                    "Leave blank to record local SHA-256 baseline, or paste Hugging Face LFS sha256 to pin."
                                },
                        )
                    },
                )

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onPickModelFile,
                        enabled = !uiState.isBusy && !uiState.isModelLoadedInRuntime,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Import .litertlm")
                    }

                    OutlinedButton(
                        onClick = onVerifyInstalled,
                        enabled = !uiState.isBusy &&
                            !uiState.isModelLoadedInRuntime &&
                            (uiState.status is LocalModelStatus.Ready || uiState.status is LocalModelStatus.Failed),
                    ) {
                        Text("Verify")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        onClick = onRefresh,
                        enabled = !uiState.isBusy && !uiState.isModelLoadedInRuntime,
                    ) {
                        Text("Refresh")
                    }

                    val canRemove = !uiState.isBusy &&
                        !uiState.isModelLoadedInRuntime &&
                        (uiState.status is LocalModelStatus.Ready || uiState.status is LocalModelStatus.Failed)
                    TextButton(
                        onClick = onRemoveModel,
                        enabled = canRemove,
                    ) {
                        Text("Remove Model")
                    }
                }
            }
        }
    }
}

@Composable
private fun RuntimeBackendCard(
    modelInstalled: Boolean,
    isFileBusy: Boolean,
    runtimeState: LocalRuntimeState,
    lastMetrics: LocalInferenceMetrics?,
    onLoadCpuModel: () -> Unit,
    onLoadGpuModel: () -> Unit,
    onUnloadModel: () -> Unit,
) {
    val containerColor = when (runtimeState) {
        is LocalRuntimeState.Ready -> MaterialTheme.colorScheme.primaryContainer
        is LocalRuntimeState.LoadFailed -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = when (runtimeState) {
        is LocalRuntimeState.Ready -> MaterialTheme.colorScheme.onPrimaryContainer
        is LocalRuntimeState.LoadFailed -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val currentBackendLabel = when (runtimeState) {
        LocalRuntimeState.Unloaded -> "None (Unloaded • Default: CPU)"
        is LocalRuntimeState.Loading -> runtimeState.backend.displayName
        is LocalRuntimeState.Ready -> runtimeState.backend.displayName
        is LocalRuntimeState.LoadFailed -> runtimeState.backend?.displayName ?: "Unavailable"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "On-Device Inference Runtime (LiteRT-LM 0.16.1)",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = "Current backend: $currentBackendLabel",
                style = MaterialTheme.typography.labelMedium,
            )

            when (runtimeState) {
                LocalRuntimeState.Unloaded -> {
                    Text(
                        text = if (modelInstalled) {
                            "Status: Unloaded. CPU is the default; GPU (Experimental) is isolated and never silently falls back to CPU."
                        } else {
                            "Status: Import a verified .litertlm model before loading CPU or GPU (Experimental)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                is LocalRuntimeState.Loading -> {
                    Text(
                        text = "Status: Initializing ${runtimeState.backend.displayName} Engine on background I/O thread...",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                is LocalRuntimeState.Ready -> {
                    Text(
                        text = "Status: Ready • Last init duration: ${runtimeState.initDurationMs} ms",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (runtimeState.backend.isExperimental) {
                        Text(
                            text = "Experimental GPU mode active: CPU is unloaded and silent CPU fallback is disabled.",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    lastMetrics?.let { metrics ->
                        val ttft = metrics.timeToFirstTokenMs?.let { "${it}ms" } ?: "-"
                        val tokenizerSummary = if (metrics.tokenizerDecodeTokens != null) {
                            val tokSec = metrics.tokenizerDecodeTokensPerSecond?.let {
                                String.format(Locale.US, "%.2f", it)
                            } ?: "-"
                            "${metrics.tokenizerDecodeTokens} tok ($tokSec tok/s)"
                        } else {
                            val chunkSec = metrics.streamedChunksPerSecond?.let {
                                String.format(Locale.US, "%.2f", it)
                            } ?: "-"
                            "${metrics.streamedChunkCount} chunks ($chunkSec chunks/s)"
                        }
                        Text(
                            text = "Last generation (${metrics.backend.displayName}): ${metrics.totalResponseTimeMs}ms total • first text $ttft • $tokenizerSummary",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }

                is LocalRuntimeState.LoadFailed -> {
                    val failedTarget = runtimeState.backend?.displayName ?: "Runtime"
                    Text(
                        text = "Status: $failedTarget failed — ${runtimeState.reason}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (runtimeState.backend == LocalExecutionBackend.GPU) {
                        Text(
                            text = "GPU marked unavailable (no silent CPU fallback). Imported weights remain intact; tap Load CPU Model to recover.",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            val isLoading = runtimeState is LocalRuntimeState.Loading
            val readyBackend = (runtimeState as? LocalRuntimeState.Ready)?.backend
            val canLoadCpu = modelInstalled && !isFileBusy && !isLoading && readyBackend != LocalExecutionBackend.CPU
            val canLoadGpu = modelInstalled && !isFileBusy && !isLoading && readyBackend != LocalExecutionBackend.GPU
            val canUnload = runtimeState is LocalRuntimeState.Ready || runtimeState is LocalRuntimeState.Loading

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onLoadCpuModel,
                    enabled = canLoadCpu,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Load CPU Model")
                }

                OutlinedButton(
                    onClick = onUnloadModel,
                    enabled = canUnload,
                ) {
                    Text("Unload Model")
                }
            }

            OutlinedButton(
                onClick = onLoadGpuModel,
                enabled = canLoadGpu,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Load GPU Model (Experimental)")
            }
        }
    }
}

@Composable
private fun ModelSpecCard(uiState: LocalModelUiState) {
    val storage = uiState.storageAvailability
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = uiState.spec.displayName,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "Target file: ${uiState.spec.fileName} (~${formatByteCount(uiState.spec.approximateBytes)})",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "Context budget: ${uiState.spec.minContextTokens} tokens • Private app storage (outside APK)",
                style = MaterialTheme.typography.bodySmall,
            )
            if (storage != null) {
                val spaceNote = if (storage.hasSufficientSpace) "Sufficient" else "Insufficient"
                Text(
                    text = "Internal storage: ${formatByteCount(storage.availableBytes)} free " +
                        "(${formatByteCount(storage.requiredBytes)} needed incl. safety margin) • $spaceNote",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ModelStatusCard(
    status: LocalModelStatus,
    onCancelImport: () -> Unit,
    onDismissFailure: () -> Unit,
) {
    when (status) {
        LocalModelStatus.Checking -> {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Checking private model storage...", style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        is LocalModelStatus.NotInstalled -> {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Model not installed", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = status.reason
                            ?: "Select a downloaded .litertlm file using Android's system file picker.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        is LocalModelStatus.Importing -> {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(status.phaseLabel, style = MaterialTheme.typography.titleSmall)
                    val total = status.totalBytes?.takeIf { it > 0L }
                    if (total != null) {
                        val progress = (status.bytesCopied.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "${formatByteCount(status.bytesCopied)} / ${formatByteCount(total)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = "${formatByteCount(status.bytesCopied)} copied",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onCancelImport) {
                            Text("Cancel Import")
                        }
                    }
                }
            }
        }

        is LocalModelStatus.Ready -> {
            val model = status.model
            val integrityLabel = when (model.checksumStatus) {
                ChecksumStatus.MATCHED_EXPECTED -> "Verified against expected SHA-256"
                ChecksumStatus.RECORDED_UNPINNED -> "SHA-256 recorded locally (unpinned — paste expected hash to verify source)"
            }
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("Installed in private storage", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "Size: ${formatByteCount(model.fileSizeBytes)} • $integrityLabel",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "SHA-256:",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    SelectionContainer {
                        Text(
                            text = model.sha256,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
        }

        is LocalModelStatus.Failed -> {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Verification / Import Failed", style = MaterialTheme.typography.titleSmall)
                    Text(status.message, style = MaterialTheme.typography.bodySmall)
                    status.expectedSha256?.let { expected ->
                        Text(
                            text = "Expected: $expected",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                    status.actualSha256?.let { actual ->
                        Text(
                            text = "Actual:   $actual",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onDismissFailure) {
                            Text(
                                if (status.previousModel != null) "Keep Previous Model" else "Dismiss"
                            )
                        }
                    }
                }
            }
        }
    }
}
