package com.lostf1sh.pixelplayeross.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lostf1sh.pixelplayeross.data.deezload.BotButton
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadQuality
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadQueueItem
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadSearchKind
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadZipNaming
import com.lostf1sh.pixelplayeross.data.deezload.DeezerCatalogItem
import com.lostf1sh.pixelplayeross.data.deezload.DeezerPublicSearchClient
import com.lostf1sh.pixelplayeross.data.deezload.TelegramAuthState
import com.lostf1sh.pixelplayeross.data.deezload.TelegramDeezLoadManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DeezLoadCatalogUiState(
    val searchKind: DeezLoadSearchKind = DeezLoadSearchKind.TRACK,
    val results: List<DeezerCatalogItem> = emptyList(),
    val isSearching: Boolean = false,
    val error: String? = null,
    val selectedIds: Set<String> = emptySet(),
    val lastQuery: String = ""
)

@HiltViewModel
class DeezLoadViewModel @Inject constructor(
    private val manager: TelegramDeezLoadManager,
    private val searchClient: DeezerPublicSearchClient
) : ViewModel() {

    val authState: StateFlow<TelegramAuthState> = manager.authState
    val authError: StateFlow<String?> = manager.authError
    val quality: StateFlow<DeezLoadQuality> = manager.quality
    val zipNaming: StateFlow<DeezLoadZipNaming> = manager.zipNaming
    val isSyncingBotSettings: StateFlow<Boolean> = manager.isSyncingBotSettings
    val queue: StateFlow<List<DeezLoadQueueItem>> = manager.queue

    private val _catalogState = MutableStateFlow(DeezLoadCatalogUiState())
    val catalogState: StateFlow<DeezLoadCatalogUiState> = _catalogState.asStateFlow()

    private var searchJob: Job? = null

    fun hasBuiltInApiCredentials(): Boolean = manager.hasBuiltInApiCredentials()

    fun onQueryChanged(query: String) {
        val trimmed = query.trim()
        if (trimmed == _catalogState.value.lastQuery) return
        searchJob?.cancel()
        if (trimmed.isBlank()) {
            _catalogState.update {
                it.copy(
                    lastQuery = "",
                    results = emptyList(),
                    isSearching = false,
                    error = null,
                    selectedIds = emptySet()
                )
            }
            return
        }
        if (searchClient.looksLikeSupportedMusicUrl(trimmed)) {
            _catalogState.update {
                it.copy(lastQuery = trimmed, results = emptyList(), isSearching = false, error = null)
            }
            return
        }
        searchJob = viewModelScope.launch {
            delay(320L)
            executeSearch(trimmed, _catalogState.value.searchKind)
        }
    }

    fun selectSearchKind(kind: DeezLoadSearchKind) {
        if (_catalogState.value.searchKind == kind) return
        val currentQuery = _catalogState.value.lastQuery
        _catalogState.update { it.copy(searchKind = kind, selectedIds = emptySet()) }
        if (currentQuery.isNotBlank() && !searchClient.looksLikeSupportedMusicUrl(currentQuery)) {
            searchJob?.cancel()
            searchJob = viewModelScope.launch {
                executeSearch(currentQuery, kind)
            }
        }
    }

    fun submitSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        if (searchClient.looksLikeSupportedMusicUrl(trimmed)) {
            manager.enqueueBulkText(trimmed)
            return
        }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            executeSearch(trimmed, _catalogState.value.searchKind)
        }
    }

    private suspend fun executeSearch(query: String, kind: DeezLoadSearchKind) {
        _catalogState.update { it.copy(lastQuery = query, isSearching = true, error = null, selectedIds = emptySet()) }
        val result = searchClient.search(query, kind)
        _catalogState.update { state ->
            result.fold(
                onSuccess = { items ->
                    state.copy(results = items, isSearching = false, error = null)
                },
                onFailure = { err ->
                    state.copy(results = emptyList(), isSearching = false, error = err.message ?: "Search error")
                }
            )
        }
    }

    fun toggleCatalogSelection(itemId: String) {
        _catalogState.update { state ->
            val next = state.selectedIds.toMutableSet()
            if (!next.add(itemId)) next.remove(itemId)
            state.copy(selectedIds = next)
        }
    }

    fun selectAllCatalogResults() {
        _catalogState.update { state ->
            state.copy(selectedIds = state.results.map { it.id }.toSet())
        }
    }

    fun clearCatalogSelection() {
        _catalogState.update { it.copy(selectedIds = emptySet()) }
    }

    fun downloadCatalogItem(item: DeezerCatalogItem) {
        manager.enqueueCatalogItems(listOf(item))
    }

    fun downloadSelectedCatalogItems(): Int {
        val state = _catalogState.value
        val selected = state.results.filter { it.id in state.selectedIds }
        if (selected.isEmpty()) return 0
        manager.enqueueCatalogItems(selected)
        _catalogState.update { it.copy(selectedIds = emptySet()) }
        return selected.size
    }

    fun enqueueBulkText(rawText: String): Int = manager.enqueueBulkText(rawText)

    fun looksLikeSupportedMusicUrl(text: String): Boolean = searchClient.looksLikeSupportedMusicUrl(text)

    fun submitCredentials(apiIdText: String, apiHash: String) {
        val apiId = apiIdText.trim().toIntOrNull() ?: 0
        manager.submitCredentials(apiId, apiHash)
    }

    fun submitPhoneNumber(phone: String) = manager.submitPhoneNumber(phone)

    fun submitCode(code: String) = manager.submitCode(code)

    fun submitPassword(password: String) = manager.submitPassword(password)

    fun applyBotSettings(quality: DeezLoadQuality? = null, naming: DeezLoadZipNaming? = null) {
        manager.syncAndApplyBotSettings(targetQuality = quality, targetNaming = naming)
    }

    fun refreshBotSettings() {
        manager.syncAndApplyBotSettings()
    }

    fun cancelTask(taskId: String) = manager.cancelTask(taskId)

    fun retryTask(taskId: String) = manager.retryTask(taskId)

    fun clickPromptButton(taskId: String, button: BotButton.CallbackButton) =
        manager.clickPromptButton(taskId, button)

    fun clearCompletedTasks() = manager.clearCompleted()

    fun logoutTelegram() = manager.logout()

    fun resetTelegramCredentials() = manager.resetCredentials()
}
