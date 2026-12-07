package guru.liquid.embysonic.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import guru.liquid.embysonic.BuildConfig
import guru.liquid.embysonic.data.coordinator.CoordinatorApi
import guru.liquid.embysonic.data.coordinator.dto.SonicStatus
import guru.liquid.embysonic.data.settings.SettingsRepository
import guru.liquid.embysonic.data.settings.ThemeChoice
import guru.liquid.embysonic.domain.AuthRepository
import guru.liquid.embysonic.playback.DiagnosticsReport
import guru.liquid.embysonic.playback.PlaybackController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface AnalysisStatusUiState {
    data object Loading : AnalysisStatusUiState
    data class Ready(val status: SonicStatus) : AnalysisStatusUiState
    data class Error(val message: String) : AnalysisStatusUiState
}

data class SettingsUiState(
    val serverUrl: String = "",
    val coordinatorUrl: String = "",
    val castServerUrl: String = "",
    val userName: String = "",
    val appVersion: String = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
    val savedMessage: String? = null,
    val loggedOut: Boolean = false,
    val analysisStatus: AnalysisStatusUiState = AnalysisStatusUiState.Loading,
    val crossfadeEnabled: Boolean = false,
    val crossfadeSeconds: Int = 6,
    val crossfadeTrimEdges: Boolean = true,
    val volumeNormalizationEnabled: Boolean = true,
    val prefetchAheadCount: Int = 3,
    val skipBackSeconds: Int = 15,
    val skipForwardSeconds: Int = 30,
    val generatedMixTracks: Int = 25,
    val themeChoice: ThemeChoice = ThemeChoice.DEFAULT,
    val isCasting: Boolean = false,
    val castDeviceName: String? = null,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val coordinatorApi: CoordinatorApi,
    private val settings: SettingsRepository,
    private val authRepository: AuthRepository,
    private val playback: PlaybackController,
    private val diagnostics: DiagnosticsReport,
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        val snap = settings.snapshot()
        _state.update {
            it.copy(
                serverUrl = snap.serverUrl.orEmpty(),
                coordinatorUrl = snap.coordinatorUrl.orEmpty(),
                castServerUrl = snap.castServerUrl.orEmpty(),
                userName = snap.userName.orEmpty(),
                crossfadeEnabled = snap.crossfadeEnabled,
                crossfadeTrimEdges = snap.crossfadeTrimEdges,
                crossfadeSeconds = snap.crossfadeDurationMs / 1000,
                volumeNormalizationEnabled = snap.volumeNormalizationEnabled,
                prefetchAheadCount = snap.prefetchAheadCount,
                skipBackSeconds = snap.skipBackSeconds,
                skipForwardSeconds = snap.skipForwardSeconds,
                generatedMixTracks = snap.generatedMixTracks,
                themeChoice = snap.themeChoice,
            )
        }
        viewModelScope.launch {
            playback.state.collect { playbackState ->
                _state.update {
                    it.copy(
                        isCasting = playbackState.isCasting,
                        castDeviceName = playbackState.castVolume.deviceName,
                    )
                }
            }
        }
        refreshAnalysisStatus()
    }

    fun setCrossfadeEnabled(value: Boolean) {
        _state.update { it.copy(crossfadeEnabled = value) }
        viewModelScope.launch { settings.setCrossfadeEnabled(value) }
    }

    fun setCrossfadeTrimEdges(value: Boolean) {
        _state.update { it.copy(crossfadeTrimEdges = value) }
        viewModelScope.launch { settings.setCrossfadeTrimEdges(value) }
    }

    fun setCrossfadeSeconds(seconds: Int) {
        _state.update { it.copy(crossfadeSeconds = seconds) }
        viewModelScope.launch { settings.setCrossfadeDurationMs(seconds * 1000) }
    }

    fun setVolumeNormalizationEnabled(value: Boolean) {
        _state.update { it.copy(volumeNormalizationEnabled = value) }
        viewModelScope.launch { settings.setVolumeNormalizationEnabled(value) }
    }

    fun setPrefetchAheadCount(value: Int) {
        _state.update { it.copy(prefetchAheadCount = value) }
        viewModelScope.launch { settings.setPrefetchAheadCount(value) }
    }

    fun setSkipBackSeconds(value: Int) {
        _state.update { it.copy(skipBackSeconds = value) }
        viewModelScope.launch { settings.setSkipBackSeconds(value) }
    }

    fun setSkipForwardSeconds(value: Int) {
        _state.update { it.copy(skipForwardSeconds = value) }
        viewModelScope.launch { settings.setSkipForwardSeconds(value) }
    }

    fun setGeneratedMixTracks(count: Int) {
        _state.update { it.copy(generatedMixTracks = count) }
        viewModelScope.launch { settings.setGeneratedMixTracks(count) }
    }

    fun setThemeChoice(choice: ThemeChoice) {
        _state.update { it.copy(themeChoice = choice) }
        viewModelScope.launch { settings.setThemeChoice(choice) }
    }

    fun onCoordinatorUrlChange(value: String) =
        _state.update { it.copy(coordinatorUrl = value, savedMessage = null) }

    fun onCastServerUrlChange(value: String) =
        _state.update { it.copy(castServerUrl = value, savedMessage = null) }

    fun saveCastServerUrl() {
        val url = _state.value.castServerUrl.trim().trimEnd('/')
        viewModelScope.launch {
            settings.setCastServerUrl(url)
            _state.update { it.copy(castServerUrl = url, savedMessage = "Saved") }
        }
    }

    fun saveCoordinatorUrl() {
        val url = _state.value.coordinatorUrl.trim().trimEnd('/')
        if (url.isBlank()) return
        viewModelScope.launch {
            settings.saveCoordinatorUrl(url)
            _state.update { it.copy(coordinatorUrl = url, savedMessage = "Saved") }
            refreshAnalysisStatus()
        }
    }

    fun refreshAnalysisStatus() {
        _state.update { it.copy(analysisStatus = AnalysisStatusUiState.Loading) }
        viewModelScope.launch {
            runCatching { coordinatorApi.status() }.fold(
                onSuccess = { status ->
                    _state.update { it.copy(analysisStatus = AnalysisStatusUiState.Ready(status)) }
                },
                onFailure = { error ->
                    _state.update {
                        it.copy(
                            analysisStatus = AnalysisStatusUiState.Error(
                                error.message ?: "Could not reach coordinator",
                            ),
                        )
                    }
                },
            )
        }
    }

    /** Writes the diagnostics report and returns a Uri for the share sheet, or null on failure. */
    fun diagnosticsUri(includeAddress: Boolean): android.net.Uri? =
        runCatching { diagnostics.write(includeAddress) }.getOrNull()

    fun logout() {
        viewModelScope.launch {
            // Another account must not be offered this one's queue.
            playback.stopPlayback()
            playback.forgetSession()
            authRepository.logout()
            _state.update { it.copy(loggedOut = true) }
        }
    }
}
