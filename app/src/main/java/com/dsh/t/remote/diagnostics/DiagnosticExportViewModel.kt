package com.dsh.t.remote.diagnostics

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DiagnosticExportUiState(
    val inProgress: Boolean = false,
    val failed: Boolean = false,
)

@HiltViewModel
class DiagnosticExportViewModel @Inject constructor(
    private val exporter: DiagnosticBundleExporter,
    private val log: SafeDiagnosticLog,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val _uiState = MutableStateFlow(DiagnosticExportUiState())
    val uiState: StateFlow<DiagnosticExportUiState> = _uiState.asStateFlow()
    private val exported = Channel<Uri>(Channel.BUFFERED)
    val exports = exported.receiveAsFlow()

    fun export() {
        if (_uiState.value.inProgress) return
        _uiState.value = DiagnosticExportUiState(inProgress = true)
        viewModelScope.launch {
            runCatching { exporter.export() }
                .onSuccess { file ->
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.diagnostics",
                        file,
                    )
                    exported.send(uri)
                    _uiState.value = DiagnosticExportUiState()
                }
                .onFailure { error ->
                    log.record(
                        "export",
                        "diagnostic_bundle",
                        "failed",
                        errorClass = error.javaClass.simpleName,
                    )
                    _uiState.update { it.copy(inProgress = false, failed = true) }
                }
        }
    }

    fun clearFailure() {
        _uiState.update { it.copy(failed = false) }
    }
}
