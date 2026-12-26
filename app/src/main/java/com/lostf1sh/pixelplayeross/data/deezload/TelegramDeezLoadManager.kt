package com.lostf1sh.pixelplayeross.data.deezload

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.lostf1sh.pixelplayeross.BuildConfig
import com.lostf1sh.pixelplayeross.data.worker.SyncManager
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.tdlibandroid.ktx.TdClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import timber.log.Timber
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TelegramDeezLoadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mediaSaver: DeezLoadMediaSaver,
    private val searchClient: DeezerPublicSearchClient,
    private val syncManager: SyncManager
) {
    companion object {
        private const val TAG = "TelegramDeezLoad"
        private const val BOT_USERNAME = "deezload2bot"
        private const val PREFS_NAME = "deezload_telegram_creds"
        private const val KEY_API_ID = "api_id"
        private const val KEY_API_HASH = "api_hash"
        private const val KEY_QUALITY = "quality"
        private const val KEY_ZIP_NAMING = "zip_naming"
        private const val BOT_RESPONSE_IDLE_TIMEOUT_MS = 18_000L
        private const val MULTI_TRACK_BURST_IDLE_MS = 5_500L
        private const val FILE_DOWNLOAD_TIMEOUT_MS = 12 * 60 * 1000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientMutex = Mutex()
    private val botChatMutex = Mutex()
    private val activeTaskJobs = ConcurrentHashMap<String, Job>()
    private val prefs: SharedPreferences by lazy { createCredentialPrefs() }

    private var tdClient: TdClient? = null
    private var updatesJob: Job? = null
    private var queueJob: Job? = null

    @Volatile
    private var botChatId: Long? = null
    @Volatile
    private var pendingReloginAfterLogout: Boolean = false

    private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.NeedsCredentials)
    val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()

    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()

    private val _quality = MutableStateFlow(loadSavedQuality())
    val quality: StateFlow<DeezLoadQuality> = _quality.asStateFlow()

    private val _zipNaming = MutableStateFlow(loadSavedZipNaming())
    val zipNaming: StateFlow<DeezLoadZipNaming> = _zipNaming.asStateFlow()

    private val _isSyncingBotSettings = MutableStateFlow(false)
    val isSyncingBotSettings: StateFlow<Boolean> = _isSyncingBotSettings.asStateFlow()

    private val _queue = MutableStateFlow<List<DeezLoadQueueItem>>(emptyList())
    val queue: StateFlow<List<DeezLoadQueueItem>> = _queue.asStateFlow()

    private val botMessagesFlow = MutableSharedFlow<TdApi.Message>(extraBufferCapacity = 128)
    private val botEditedFlow = MutableSharedFlow<TdApi.UpdateMessageEdited>(extraBufferCapacity = 64)
    private val fileUpdatesFlow = MutableSharedFlow<TdApi.File>(extraBufferCapacity = 256)

    init {
        val (apiId, apiHash) = getConfiguredCredentials()
        if (apiId > 0 && apiHash.isNotBlank()) {
            ensureClientStarted(apiId, apiHash)
        } else {
            _authState.value = TelegramAuthState.NeedsCredentials
        }
    }

    fun hasBuiltInApiCredentials(): Boolean =
        BuildConfig.TELEGRAM_API_ID > 0 && BuildConfig.TELEGRAM_API_HASH.isNotBlank()

    fun getConfiguredCredentials(): Pair<Int, String> {
        val storedId = prefs.getInt(KEY_API_ID, 0)
        val storedHash = prefs.getString(KEY_API_HASH, "").orEmpty()
        return if (storedId > 0 && storedHash.isNotBlank()) {
            storedId to storedHash
        } else {
            BuildConfig.TELEGRAM_API_ID to BuildConfig.TELEGRAM_API_HASH
        }
    }

    fun submitCredentials(apiId: Int, apiHash: String) {
        val cleanHash = apiHash.trim()
        if (apiId <= 0 || cleanHash.length < 16) {
            _authState.value = TelegramAuthState.Error("Enter valid Telegram api_id and api_hash")
            return
        }
        prefs.edit()
            .putInt(KEY_API_ID, apiId)
            .putString(KEY_API_HASH, cleanHash)
            .apply()
        ensureClientStarted(apiId, cleanHash)
    }

    fun submitPhoneNumber(phone: String) {
        val client = tdClient ?: return
        val clean = phone.trim()
        if (clean.isEmpty()) return
        _authError.value = null
        scope.launch {
            runCatching {
                client.send(TdApi.SetAuthenticationPhoneNumber(clean, null))
            }.onFailure {
                _authError.value = it.message ?: "Phone submission failed"
            }
        }
    }

    fun submitCode(code: String) {
        val client = tdClient ?: return
        val clean = code.trim()
        if (clean.isEmpty()) return
        _authError.value = null
        scope.launch {
            runCatching {
                client.send(TdApi.CheckAuthenticationCode(clean))
            }.onFailure {
                _authError.value = it.message ?: "Invalid code"
            }
        }
    }

    fun submitPassword(password: String) {
        val client = tdClient ?: return
        _authError.value = null
        scope.launch {
            runCatching {
                client.send(TdApi.CheckAuthenticationPassword(password))
            }.onFailure {
                _authError.value = it.message ?: "Invalid 2FA password"
            }
        }
    }

    fun logout() {
        val client = tdClient ?: return
        pendingReloginAfterLogout = true
        _authError.value = null
        scope.launch {
            runCatching { client.send(TdApi.LogOut()) }
            botChatId = null
        }
    }

    fun resetCredentials() {
        scope.launch {
            clientMutex.withLock {
                updatesJob?.cancel()
                runCatching { tdClient?.close() }
                tdClient = null
                botChatId = null
                prefs.edit().remove(KEY_API_ID).remove(KEY_API_HASH).apply()
                File(context.filesDir, "tdlib").deleteRecursively()
                val (builtInId, builtInHash) = getConfiguredCredentials()
                if (builtInId > 0 && builtInHash.isNotBlank()) {
                    ensureClientStarted(builtInId, builtInHash)
                } else {
                    _authState.value = TelegramAuthState.NeedsCredentials
                }
            }
        }
    }

    fun enqueueCatalogItems(items: List<DeezerCatalogItem>) {
        if (items.isEmpty()) return
        val newTasks = items.map { item ->
            DeezLoadQueueItem(
                id = UUID.randomUUID().toString(),
                title = item.title,
                subtitle = item.subtitle.ifBlank { item.kind.name },
                requestInput = item.deezerUrl,
                artworkUrl = item.artworkUrl,
                status = DeezLoadTaskStatus.QUEUED
            )
        }
        _queue.update { current -> current + newTasks }
        startQueueWorkerIfNeeded()
    }

    fun enqueueBulkText(rawText: String): Int {
        val parsed = searchClient.parseBulkEntries(rawText)
        if (parsed.isEmpty()) return 0
        val newTasks = parsed.map { (input, isUrl) ->
            DeezLoadQueueItem(
                id = UUID.randomUUID().toString(),
                title = if (isUrl) input.substringAfterLast('/').ifBlank { input } else input,
                subtitle = if (isUrl) input else "Track lookup -> @deezload2bot",
                requestInput = input,
                status = DeezLoadTaskStatus.QUEUED
            )
        }
        _queue.update { it + newTasks }
        startQueueWorkerIfNeeded()
        return newTasks.size
    }

    fun cancelTask(taskId: String) {
        _queue.update { list ->
            list.map { item ->
                if (item.id == taskId && !item.status.isTerminal) {
                    item.copy(status = DeezLoadTaskStatus.CANCELLED, statusDetail = "Cancelled")
                } else {
                    item
                }
            }
        }
        activeTaskJobs.remove(taskId)?.cancel()
    }

    fun retryTask(taskId: String) {
        _queue.update { list ->
            list.map { item ->
                if (item.id == taskId) {
                    item.copy(
                        status = DeezLoadTaskStatus.QUEUED,
                        progressPercent = 0,
                        error = null,
                        botPrompt = null,
                        statusDetail = "Queued"
                    )
                } else {
                    item
                }
            }
        }
        startQueueWorkerIfNeeded()
    }

    fun clearCompleted() {
        _queue.update { list -> list.filterNot { it.status == DeezLoadTaskStatus.COMPLETED || it.status == DeezLoadTaskStatus.CANCELLED } }
    }

    fun clickPromptButton(taskId: String, button: BotButton.CallbackButton) {
        val client = tdClient ?: return
        scope.launch {
            updateTask(taskId) {
                it.copy(
                    status = DeezLoadTaskStatus.WAITING_BOT,
                    statusDetail = "Confirming with @$BOT_USERNAME...",
                    error = null
                )
            }
            val updatedMarkup = clickCallbackAndAwaitEdit(
                client = client,
                chatId = button.chatId,
                messageId = button.messageId,
                data = button.data,
                waitMs = 2_200L
            )
            // Wait briefly for the bot to either follow up with audio or post another prompt.
            delay(800L)
            val refreshedButtons = extractInlineButtons(updatedMarkup, button.chatId, button.messageId)
            if (refreshedButtons.isNotEmpty()) {
                val updatedMsg = runCatching { client.send(TdApi.GetMessage(button.chatId, button.messageId)) }.getOrNull()
                val newText = updatedMsg?.let(::extractMessageTextOrCaption)?.takeIf { it.isNotBlank() }
                if (newText != null && looksLikeCaptchaOrBlocker(newText, refreshedButtons)) {
                    updateTask(taskId) {
                        it.copy(
                            status = DeezLoadTaskStatus.ACTION_REQUIRED,
                            statusDetail = newText.take(120),
                            botPrompt = BotPromptAction(messageText = newText, buttons = refreshedButtons)
                        )
                    }
                    return@launch
                }
            }
            retryTask(taskId)
        }
    }

    /**
     * Clicks a Telegram inline callback button without failing when the bot edits the message
     * directly without sending `answerCallbackQuery` in time (`BOT_RESPONSE_TIMEOUT`).
     */
    private suspend fun clickCallbackAndAwaitEdit(
        client: TdClient,
        chatId: Long,
        messageId: Long,
        data: ByteArray,
        waitMs: Long = 2_800L
    ): TdApi.ReplyMarkup? = coroutineScope {
        val editDeferred = async {
            withTimeoutOrNull(waitMs) {
                botEditedFlow.first { it.chatId == chatId && it.messageId == messageId }.replyMarkup
            }
        }
        val callbackJob = launch {
            runCatching {
                client.send(
                    TdApi.GetCallbackQueryAnswer(
                        chatId,
                        messageId,
                        TdApi.CallbackQueryPayloadData(data)
                    )
                )
            }
        }
        val edited = editDeferred.await()
        callbackJob.cancel()
        if (edited != null) return@coroutineScope edited
        delay(250L)
        runCatching { client.send(TdApi.GetMessage(chatId, messageId)).replyMarkup }.getOrNull()
    }

    private suspend fun awaitBotReplyAfter(
        client: TdClient,
        chatId: Long,
        sentAtSec: Int,
        afterIncomingId: Long,
        timeoutMs: Long = 8_000L
    ): TdApi.Message? {
        val live = withTimeoutOrNull(timeoutMs) {
            botMessagesFlow.first { msg ->
                msg.chatId == chatId && !msg.isOutgoing && (msg.id > afterIncomingId || msg.date >= sentAtSec - 1)
            }
        }
        if (live != null) return live
        val history = runCatching { client.send(TdApi.GetChatHistory(chatId, 0L, 0, 5, false)) }.getOrNull()
        return history?.messages?.firstOrNull { msg ->
            !msg.isOutgoing && (msg.id > afterIncomingId || msg.date >= sentAtSec - 1)
        }
    }

    fun syncAndApplyBotSettings(
        targetQuality: DeezLoadQuality? = null,
        targetNaming: DeezLoadZipNaming? = null
    ) {
        if (targetQuality != null) {
            _quality.value = targetQuality
            prefs.edit().putString(KEY_QUALITY, targetQuality.name).apply()
        }
        if (targetNaming != null) {
            _zipNaming.value = targetNaming
            prefs.edit().putString(KEY_ZIP_NAMING, targetNaming.name).apply()
        }

        if (_authState.value != TelegramAuthState.Ready) return

        scope.launch {
            _isSyncingBotSettings.value = true
            try {
                botChatMutex.withLock {
                    val client = tdClient ?: return@withLock
                    val chatId = resolveBotChatId(client) ?: return@withLock
                    val prevIncomingId = latestIncomingMessageId(client, chatId)

                    val sentMsg = client.send(
                        TdApi.SendMessage(
                            chatId,
                            null,
                            null,
                            null,
                            null,
                            TdApi.InputMessageText(TdApi.FormattedText("/settings", null), null, false)
                        )
                    )

                    val menuMsg = awaitBotReplyAfter(
                        client = client,
                        chatId = chatId,
                        sentAtSec = sentMsg.date,
                        afterIncomingId = prevIncomingId,
                        timeoutMs = 8_000L
                    ) ?: return@withLock

                    var currentMarkup: TdApi.ReplyMarkup? = menuMsg.replyMarkup
                    var rootButtons = extractInlineButtons(currentMarkup, chatId, menuMsg.id)

                    if (targetQuality != null) {
                        val qualityBtn = rootButtons.filterIsInstance<BotButton.CallbackButton>()
                            .firstOrNull { it.text.contains("Audio Quality", ignoreCase = true) }
                        if (qualityBtn != null) {
                            val qualityMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, qualityBtn.data)
                            val subButtons = extractInlineButtons(qualityMarkup, chatId, menuMsg.id)
                                .filterIsInstance<BotButton.CallbackButton>()
                            val desiredBtn = subButtons.firstOrNull {
                                it.text.replace("✅", "").trim().startsWith(targetQuality.botButtonPrefix, ignoreCase = true)
                            }
                            var afterPickMarkup = qualityMarkup
                            if (desiredBtn != null) {
                                afterPickMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, desiredBtn.data)
                                    ?: afterPickMarkup
                            }
                            // Confirm synced quality from actual ✅ marker
                            extractInlineButtons(afterPickMarkup, chatId, menuMsg.id)
                                .firstOrNull { it.text.contains("✅") }
                                ?.let { DeezLoadQuality.fromBotLabel(it.text) }
                                ?.let { confirmed ->
                                    _quality.value = confirmed
                                    prefs.edit().putString(KEY_QUALITY, confirmed.name).apply()
                                }
                            val backBtn = extractInlineButtons(afterPickMarkup, chatId, menuMsg.id)
                                .filterIsInstance<BotButton.CallbackButton>()
                                .firstOrNull { it.text.contains("◀") }
                            if (backBtn != null) {
                                currentMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, backBtn.data)
                                rootButtons = extractInlineButtons(currentMarkup, chatId, menuMsg.id)
                            }
                        }
                    }

                    if (targetNaming != null) {
                        val namingBtn = rootButtons.filterIsInstance<BotButton.CallbackButton>()
                            .firstOrNull { it.text.contains("Naming Format", ignoreCase = true) }
                        if (namingBtn != null) {
                            val namingMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, namingBtn.data)
                            val subButtons = extractInlineButtons(namingMarkup, chatId, menuMsg.id)
                                .filterIsInstance<BotButton.CallbackButton>()
                            val desiredBtn = subButtons.firstOrNull {
                                DeezLoadZipNaming.fromBotLabel(it.text) == targetNaming
                            }
                            var afterPickMarkup = namingMarkup
                            if (desiredBtn != null) {
                                afterPickMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, desiredBtn.data)
                                    ?: afterPickMarkup
                            }
                            extractInlineButtons(afterPickMarkup, chatId, menuMsg.id)
                                .firstOrNull { it.text.contains("✅") }
                                ?.let { DeezLoadZipNaming.fromBotLabel(it.text) }
                                ?.let { confirmed ->
                                    _zipNaming.value = confirmed
                                    prefs.edit().putString(KEY_ZIP_NAMING, confirmed.name).apply()
                                }
                            val backBtn = extractInlineButtons(afterPickMarkup, chatId, menuMsg.id)
                                .filterIsInstance<BotButton.CallbackButton>()
                                .firstOrNull { it.text.contains("◀") }
                            if (backBtn != null) {
                                currentMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, backBtn.data)
                                rootButtons = extractInlineButtons(currentMarkup, chatId, menuMsg.id)
                            }
                        }
                    }

                    if (targetQuality == null && targetNaming == null) {
                        val qualityBtn = rootButtons.filterIsInstance<BotButton.CallbackButton>()
                            .firstOrNull { it.text.contains("Audio Quality", ignoreCase = true) }
                        if (qualityBtn != null) {
                            val qualityMarkup = clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, qualityBtn.data)
                            val subButtons = extractInlineButtons(qualityMarkup, chatId, menuMsg.id)
                            subButtons.firstOrNull { it.text.contains("✅") }
                                ?.let { DeezLoadQuality.fromBotLabel(it.text) }
                                ?.let { syncedQuality ->
                                    _quality.value = syncedQuality
                                    prefs.edit().putString(KEY_QUALITY, syncedQuality.name).apply()
                                }
                            subButtons.filterIsInstance<BotButton.CallbackButton>()
                                .firstOrNull { it.text.contains("◀") }
                                ?.let { clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, it.data) }
                        }
                    }

                    // Close menu cleanly with ❌ if present so chat doesn't accumulate open menus
                    rootButtons.filterIsInstance<BotButton.CallbackButton>()
                        .firstOrNull { it.text.contains("❌") }
                        ?.let { clickCallbackAndAwaitEdit(client, chatId, menuMsg.id, it.data, waitMs = 1_000L) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed syncing bot settings")
            } finally {
                _isSyncingBotSettings.value = false
            }
        }
    }

    private suspend fun latestIncomingMessageId(client: TdClient, chatId: Long): Long {
        val history = runCatching { client.send(TdApi.GetChatHistory(chatId, 0L, 0, 5, false)) }.getOrNull()
        return history?.messages?.firstOrNull { !it.isOutgoing }?.id ?: 0L
    }

    private fun ensureClientStarted(apiId: Int, apiHash: String) {
        scope.launch {
            clientMutex.withLock {
                if (tdClient != null) return@withLock
                _authState.value = TelegramAuthState.Connecting
                val tdlibDir = File(context.filesDir, "tdlib").apply { mkdirs() }
                val client = TdClient(
                    filesDir = tdlibDir.absolutePath,
                    verbosityLevel = 1,
                    apiId = apiId,
                    apiHash = apiHash,
                    dispatcher = Dispatchers.IO
                )
                tdClient = client
                client.init()

                updatesJob = scope.launch {
                    client.updates.collect { update ->
                        when (update) {
                            is TdApi.UpdateAuthorizationState -> handleAuthState(client, update.authorizationState)
                            is TdApi.UpdateNewMessage -> {
                                val targetChat = botChatId
                                if (targetChat == null || update.message.chatId == targetChat) {
                                    botMessagesFlow.tryEmit(update.message)
                                }
                            }
                            is TdApi.UpdateMessageEdited -> {
                                val targetChat = botChatId
                                if (targetChat == null || update.chatId == targetChat) {
                                    botEditedFlow.tryEmit(update)
                                }
                            }
                            is TdApi.UpdateFile -> {
                                fileUpdatesFlow.tryEmit(update.file)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleAuthState(client: TdClient, state: TdApi.AuthorizationState) {
        _authError.value = null
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                _authState.value = TelegramAuthState.Connecting
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                _authState.value = TelegramAuthState.WaitPhoneNumber
            }
            is TdApi.AuthorizationStateWaitCode -> {
                val len = (state.codeInfo?.type as? TdApi.AuthenticationCodeTypeTelegramMessage)?.length
                    ?: (state.codeInfo?.type as? TdApi.AuthenticationCodeTypeSms)?.length
                _authState.value = TelegramAuthState.WaitCode(len)
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                _authState.value = TelegramAuthState.WaitPassword(state.passwordHint)
            }
            is TdApi.AuthorizationStateReady -> {
                pendingReloginAfterLogout = false
                _authState.value = TelegramAuthState.Ready
                resolveBotChatId(client)
                startQueueWorkerIfNeeded()
            }
            is TdApi.AuthorizationStateLoggingOut -> {
                _authState.value = TelegramAuthState.Connecting
            }
            is TdApi.AuthorizationStateClosed -> {
                val shouldRelogin = pendingReloginAfterLogout
                pendingReloginAfterLogout = false
                clientMutex.withLock {
                    updatesJob?.cancel()
                    updatesJob = null
                    runCatching { tdClient?.close() }
                    tdClient = null
                    botChatId = null
                }
                val (id, hash) = getConfiguredCredentials()
                if (id > 0 && hash.isNotBlank() && shouldRelogin) {
                    ensureClientStarted(id, hash)
                } else if (id > 0 && hash.isNotBlank()) {
                    _authState.value = TelegramAuthState.WaitPhoneNumber
                } else {
                    _authState.value = TelegramAuthState.NeedsCredentials
                }
            }
        }
    }

    private suspend fun resolveBotChatId(client: TdClient): Long? {
        botChatId?.let { return it }
        return runCatching {
            val chat = client.send(TdApi.SearchPublicChat(BOT_USERNAME))
            botChatId = chat.id
            chat.id
        }.onFailure {
            Timber.tag(TAG).e(it, "Failed to resolve @$BOT_USERNAME")
        }.getOrNull()
    }

    private fun startQueueWorkerIfNeeded() {
        if (queueJob?.isActive == true) return
        queueJob = scope.launch {
            while (true) {
                if (_authState.value != TelegramAuthState.Ready) {
                    delay(500L)
                    continue
                }
                val next = _queue.value.firstOrNull { it.status == DeezLoadTaskStatus.QUEUED }
                    ?: break
                val taskJob = scope.launch {
                    try {
                        processQueueItem(next)
                    } catch (e: CancellationException) {
                        Timber.tag(TAG).d("Task ${next.id} cancelled")
                    } finally {
                        activeTaskJobs.remove(next.id)
                    }
                }
                activeTaskJobs[next.id] = taskJob
                taskJob.join()
            }
        }
    }

    private suspend fun processQueueItem(item: DeezLoadQueueItem) {
        val client = tdClient ?: return
        val chatId = resolveBotChatId(client) ?: run {
            updateTask(item.id) {
                it.copy(
                    status = DeezLoadTaskStatus.FAILED,
                    error = "Could not open @$BOT_USERNAME"
                )
            }
            return
        }

        val resolvedRequest: String = if (searchClient.looksLikeSupportedMusicUrl(item.requestInput)) {
            item.requestInput
        } else {
            updateTask(item.id) { it.copy(status = DeezLoadTaskStatus.RESOLVING, statusDetail = "Searching Deezer...") }
            val hit = searchClient.search(item.requestInput, DeezLoadSearchKind.TRACK, limit = 1)
                .getOrNull()
                ?.firstOrNull()
            if (hit != null) {
                updateTask(item.id) {
                    it.copy(
                        title = hit.title,
                        subtitle = hit.subtitle,
                        artworkUrl = hit.artworkUrl
                    )
                }
                hit.deezerUrl
            } else {
                item.requestInput
            }
        }

        if (isTaskCancelled(item.id)) return

        val savedFiles = mutableListOf<String>()
        var receivedArchive = false
        var waitingTimeoutMs = BOT_RESPONSE_IDLE_TIMEOUT_MS
        var lastActionableError: String? = null
        val seenMsgIds = HashSet<Long>()

        botChatMutex.withLock {
            if (isTaskCancelled(item.id)) return@withLock
            val prevIncomingId = latestIncomingMessageId(client, chatId)
            updateTask(item.id) { it.copy(status = DeezLoadTaskStatus.SENDING, statusDetail = "Sending to @$BOT_USERNAME...") }
            val sentMsg = runCatching {
                client.send(
                    TdApi.SendMessage(
                        chatId,
                        null,
                        null,
                        null,
                        null,
                        TdApi.InputMessageText(TdApi.FormattedText(resolvedRequest, null), null, false)
                    )
                )
            }.getOrElse { err ->
                updateTask(item.id) {
                    it.copy(status = DeezLoadTaskStatus.FAILED, error = err.message ?: "Failed sending request")
                }
                return
            }

            updateTask(item.id) {
                it.copy(status = DeezLoadTaskStatus.WAITING_BOT, statusDetail = "Waiting for @$BOT_USERNAME...")
            }

            while (!isTaskCancelled(item.id)) {
                val nextMsg = withTimeoutOrNull(waitingTimeoutMs) {
                    botMessagesFlow
                        .filter { msg ->
                            msg.chatId == chatId &&
                                !msg.isOutgoing &&
                                msg.id !in seenMsgIds &&
                                (msg.id > prevIncomingId || msg.date >= sentMsg.date - 1)
                        }
                        .first()
                } ?: break
                seenMsgIds.add(nextMsg.id)

                when (val content = nextMsg.content) {
                    is TdApi.MessageAudio -> {
                        val audio = content.audio
                        val file = audio.audio
                        val targetName = audio.fileName.ifBlank {
                            listOfNotNull(audio.performer.takeIf { it.isNotBlank() }, audio.title.takeIf { it.isNotBlank() })
                                .joinToString(" - ")
                                .ifBlank { "track_${file.id}.mp3" }
                        }
                        updateTask(item.id) {
                            it.copy(
                                status = DeezLoadTaskStatus.DOWNLOADING_FILE,
                                statusDetail = "Downloading $targetName..."
                            )
                        }
                        val localFile = downloadTdFile(client, file) { pct ->
                            updateTask(item.id) {
                                it.copy(progressPercent = pct, statusDetail = "Downloading $targetName ($pct%)")
                            }
                        }
                        if (localFile != null) {
                            val saved = mediaSaver.saveAudioOrArchive(localFile, targetName, item.title)
                            savedFiles.addAll(saved)
                            runCatching { client.send(TdApi.DeleteFile(file.id)) }
                        }
                        waitingTimeoutMs = MULTI_TRACK_BURST_IDLE_MS
                    }

                    is TdApi.MessageDocument -> {
                        val doc = content.document
                        val file = doc.document
                        val targetName = doc.fileName.ifBlank { "deezload_${file.id}" }
                        val isZip = targetName.endsWith(".zip", ignoreCase = true)
                        updateTask(item.id) {
                            it.copy(
                                status = DeezLoadTaskStatus.DOWNLOADING_FILE,
                                statusDetail = "Downloading $targetName..."
                            )
                        }
                        val localFile = downloadTdFile(client, file) { pct ->
                            updateTask(item.id) {
                                it.copy(progressPercent = pct, statusDetail = "Downloading $targetName ($pct%)")
                            }
                        }
                        if (localFile != null) {
                            if (isZip) {
                                updateTask(item.id) {
                                    it.copy(status = DeezLoadTaskStatus.EXTRACTING, progressPercent = 100, statusDetail = "Extracting $targetName...")
                                }
                            }
                            val saved = mediaSaver.saveAudioOrArchive(localFile, targetName, item.title)
                            savedFiles.addAll(saved)
                            runCatching { client.send(TdApi.DeleteFile(file.id)) }
                        }
                        if (isZip) {
                            receivedArchive = true
                            break
                        } else {
                            waitingTimeoutMs = MULTI_TRACK_BURST_IDLE_MS
                        }
                    }

                    else -> {
                        val text = extractMessageTextOrCaption(nextMsg)
                        val buttons = extractInlineButtons(nextMsg.replyMarkup, chatId, nextMsg.id)
                        val trackSearchBtn = buttons.filterIsInstance<BotButton.CallbackButton>()
                            .firstOrNull { it.text.contains("Search track", ignoreCase = true) }

                        if (trackSearchBtn != null) {
                            clickCallbackAndAwaitEdit(client, chatId, nextMsg.id, trackSearchBtn.data, waitMs = 1_500L)
                            continue
                        }

                        val photoFile = (content as? TdApi.MessagePhoto)?.photo?.sizes?.lastOrNull()?.photo
                        val captchaImagePath = photoFile?.let { f ->
                            downloadTdFile(client, f) { }?.absolutePath
                        }

                        if ((buttons.isNotEmpty() || captchaImagePath != null || looksLikeCaptchaOrBlocker(text, buttons)) &&
                            savedFiles.isEmpty()
                        ) {
                            val promptText = text.ifBlank { "Action required by @$BOT_USERNAME" }
                            updateTask(item.id) {
                                it.copy(
                                    status = DeezLoadTaskStatus.ACTION_REQUIRED,
                                    statusDetail = promptText.lines().firstOrNull()?.take(120) ?: promptText,
                                    botPrompt = BotPromptAction(
                                        messageText = promptText,
                                        buttons = buttons,
                                        imagePath = captchaImagePath
                                    )
                                )
                            }
                            return
                        } else if (text.isNotBlank()) {
                            lastActionableError = text
                            updateTask(item.id) {
                                it.copy(statusDetail = text.lines().firstOrNull()?.take(80))
                            }
                        }
                    }
                }

                if (receivedArchive) break
            }
        }

        if (isTaskCancelled(item.id)) return

        if (savedFiles.isNotEmpty()) {
            updateTask(item.id) {
                it.copy(
                    status = DeezLoadTaskStatus.COMPLETED,
                    progressPercent = 100,
                    statusDetail = "Saved ${savedFiles.size} track(s) to Music/DeezLoad",
                    savedFileNames = savedFiles.map { path -> File(path).name }
                )
            }
            runCatching { syncManager.incrementalSync() }
        } else {
            updateTask(item.id) {
                it.copy(
                    status = DeezLoadTaskStatus.FAILED,
                    error = lastActionableError ?: "No audio received from @$BOT_USERNAME"
                )
            }
        }
    }

    private suspend fun downloadTdFile(
        client: TdClient,
        file: TdApi.File,
        onProgress: (Int) -> Unit
    ): File? = coroutineScope {
        if (file.local?.isDownloadingCompleted == true && !file.local.path.isNullOrBlank()) {
            val f = File(file.local.path)
            if (f.exists()) return@coroutineScope f
        }

        // Subscribe BEFORE issuing DownloadFile so fast/cached completions cannot be missed.
        val completionDeferred = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(FILE_DOWNLOAD_TIMEOUT_MS) {
                fileUpdatesFlow
                    .filter { it.id == file.id }
                    .first { updated ->
                        val total = if (updated.expectedSize > 0L) updated.expectedSize else updated.size
                        if (total > 0L) {
                            val pct = ((updated.local?.downloadedSize ?: 0L) * 100L / total).toInt().coerceIn(0, 99)
                            onProgress(pct)
                        }
                        updated.local?.isDownloadingCompleted == true && !updated.local.path.isNullOrBlank()
                    }
            }
        }

        val initial = try {
            runCatching {
                client.send(TdApi.DownloadFile(file.id, 32, 0L, 0L, false))
            }.getOrNull()
        } catch (e: CancellationException) {
            completionDeferred.cancel()
            withContext(NonCancellable) {
                runCatching { client.send(TdApi.CancelDownloadFile(file.id, false)) }
            }
            throw e
        }

        if (initial == null) {
            completionDeferred.cancel()
            return@coroutineScope null
        }

        if (initial.local?.isDownloadingCompleted == true && !initial.local.path.isNullOrBlank()) {
            completionDeferred.cancel()
            val f = File(initial.local.path)
            if (f.exists()) {
                onProgress(100)
                return@coroutineScope f
            }
        }

        val completedFile = try {
            completionDeferred.await()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching { client.send(TdApi.CancelDownloadFile(file.id, false)) }
            }
            throw e
        } ?: return@coroutineScope null

        onProgress(100)
        File(completedFile.local.path).takeIf { it.exists() }
    }

    private fun extractMessageTextOrCaption(msg: TdApi.Message): String = when (val c = msg.content) {
        is TdApi.MessageText -> c.text?.text.orEmpty()
        is TdApi.MessagePhoto -> c.caption?.text.orEmpty()
        is TdApi.MessageAnimation -> c.caption?.text.orEmpty()
        is TdApi.MessageVideo -> c.caption?.text.orEmpty()
        is TdApi.MessageDocument -> c.caption?.text.orEmpty()
        else -> ""
    }

    private fun looksLikeCaptchaOrBlocker(text: String, buttons: List<BotButton>): Boolean {
        if (buttons.isNotEmpty()) return true
        return text.contains("captcha", ignoreCase = true) ||
            text.contains("robot", ignoreCase = true) ||
            text.contains("human", ignoreCase = true) ||
            text.contains("verify", ignoreCase = true) ||
            text.contains("капч", ignoreCase = true) ||
            text.contains("провер", ignoreCase = true) ||
            text.contains("subscribe", ignoreCase = true) ||
            text.contains("join", ignoreCase = true) ||
            text.contains("channel", ignoreCase = true) ||
            text.contains("подпиш", ignoreCase = true) ||
            text.contains("not found", ignoreCase = true) ||
            text.contains("limit", ignoreCase = true) ||
            text.contains("error", ignoreCase = true)
    }

    private fun extractInlineButtons(
        markup: TdApi.ReplyMarkup?,
        chatId: Long = botChatId ?: 0L,
        messageId: Long = 0L
    ): List<BotButton> {
        val inline = markup as? TdApi.ReplyMarkupInlineKeyboard ?: return emptyList()
        val out = mutableListOf<BotButton>()
        for (row in inline.rows.orEmpty()) {
            for (btn in row) {
                when (val type = btn.type) {
                    is TdApi.InlineKeyboardButtonTypeUrl ->
                        out.add(BotButton.UrlButton(btn.text.orEmpty(), type.url.orEmpty()))
                    is TdApi.InlineKeyboardButtonTypeCallback ->
                        out.add(BotButton.CallbackButton(btn.text.orEmpty(), chatId, messageId, type.data ?: ByteArray(0)))
                }
            }
        }
        return out
    }

    private fun updateTask(id: String, transform: (DeezLoadQueueItem) -> DeezLoadQueueItem) {
        _queue.update { list ->
            list.map { item -> if (item.id == id) transform(item) else item }
        }
    }

    private fun isTaskCancelled(id: String): Boolean =
        _queue.value.firstOrNull { it.id == id }?.status == DeezLoadTaskStatus.CANCELLED

    private fun loadSavedQuality(): DeezLoadQuality =
        runCatching { DeezLoadQuality.valueOf(prefs.getString(KEY_QUALITY, null).orEmpty()) }
            .getOrDefault(DeezLoadQuality.FLAC)

    private fun loadSavedZipNaming(): DeezLoadZipNaming =
        runCatching { DeezLoadZipNaming.valueOf(prefs.getString(KEY_ZIP_NAMING, null).orEmpty()) }
            .getOrDefault(DeezLoadZipNaming.NUM_ARTIST_TITLE)

    private fun createCredentialPrefs(): SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        Timber.tag(TAG).e(e, "EncryptedSharedPreferences unreadable, recreating")
        context.deleteSharedPreferences(PREFS_NAME)
        context.getSharedPreferences("${PREFS_NAME}_fallback", Context.MODE_PRIVATE)
    }
}
