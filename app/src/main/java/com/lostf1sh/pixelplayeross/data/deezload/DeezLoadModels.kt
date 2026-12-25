package com.lostf1sh.pixelplayeross.data.deezload

enum class DeezLoadQuality(
    val displayName: String,
    val botButtonPrefix: String,
    val badgeText: String
) {
    FLAC(
        displayName = "FLAC (Lossless 16-bit)",
        botButtonPrefix = "FLAC",
        badgeText = "FLAC"
    ),
    MP3_320(
        displayName = "MP3 320 kbps",
        botButtonPrefix = "MP3 320",
        badgeText = "320"
    ),
    MP3_128(
        displayName = "MP3 128 kbps",
        botButtonPrefix = "MP3 128",
        badgeText = "128"
    );

    companion object {
        fun fromBotLabel(label: String): DeezLoadQuality? {
            val clean = label.replace("✅", "").trim()
            return entries.firstOrNull { clean.startsWith(it.botButtonPrefix, ignoreCase = true) }
        }
    }
}

enum class DeezLoadZipNaming(
    val displayName: String,
    val botButtonPrefix: String
) {
    NUM_ARTIST_TITLE("01. Artist - Title.mp3", "01. Artist - Title"),
    NUM_ARTIST_TITLE_ALBUM("01. Artist - Title (Album).mp3", "01. Artist - Title (Album)"),
    NUM_TITLE("01. Title.mp3", "01. Title."),
    NUM_TITLE_ARTIST_PAREN("01. Title (Artist).mp3", "01. Title (Artist)"),
    NUM_TITLE_DASH_ARTIST("01. Title - Artist.mp3", "01. Title - Artist"),
    ARTIST_TITLE("Artist - Title.mp3", "Artist - Title."),
    ARTIST_TITLE_NUM("Artist - Title (01).mp3", "Artist - Title (01)"),
    TITLE_ARTIST("Title - Artist.mp3", "Title - Artist"),
    TITLE_NUM("Title (01).mp3", "Title (01)");

    companion object {
        fun fromBotLabel(label: String): DeezLoadZipNaming? {
            val clean = label.replace("✅", "").trim()
            // Match exact first because "01. Artist - Title" is a prefix of "(Album)".
            val withoutExt = clean.removeSuffix(".mp3").removeSuffix(".flac").trim()
            return entries.firstOrNull {
                it.displayName.removeSuffix(".mp3").equals(withoutExt, ignoreCase = true)
            } ?: entries.firstOrNull { clean.startsWith(it.botButtonPrefix, ignoreCase = true) }
        }
    }
}

enum class DeezLoadSearchKind(val apiSegment: String) {
    TRACK("track"),
    ALBUM("album"),
    PLAYLIST("playlist"),
    ARTIST("artist")
}

data class DeezerCatalogItem(
    val id: String,
    val kind: DeezLoadSearchKind,
    val title: String,
    val subtitle: String,
    val artworkUrl: String?,
    val deezerUrl: String,
    val durationSec: Int = 0,
    val trackCount: Int = 0
)

sealed interface TelegramAuthState {
    data object NeedsCredentials : TelegramAuthState
    data object Connecting : TelegramAuthState
    data object WaitPhoneNumber : TelegramAuthState
    data class WaitCode(val codeLength: Int? = null) : TelegramAuthState
    data class WaitPassword(val hint: String? = null) : TelegramAuthState
    data object Ready : TelegramAuthState
    data class Error(val message: String) : TelegramAuthState
}

sealed interface BotButton {
    val text: String

    data class UrlButton(
        override val text: String,
        val url: String
    ) : BotButton

    data class CallbackButton(
        override val text: String,
        val chatId: Long,
        val messageId: Long,
        val data: ByteArray
    ) : BotButton
}

data class BotPromptAction(
    val messageText: String,
    val buttons: List<BotButton>,
    val imagePath: String? = null
)

enum class DeezLoadTaskStatus {
    QUEUED,
    RESOLVING,
    SENDING,
    WAITING_BOT,
    DOWNLOADING_FILE,
    EXTRACTING,
    COMPLETED,
    ACTION_REQUIRED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

data class DeezLoadQueueItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val requestInput: String,
    val artworkUrl: String? = null,
    val status: DeezLoadTaskStatus = DeezLoadTaskStatus.QUEUED,
    val progressPercent: Int = 0,
    val statusDetail: String? = null,
    val savedFileNames: List<String> = emptyList(),
    val error: String? = null,
    val botPrompt: BotPromptAction? = null
)

internal object DeezLoadFormats {
    val AUDIO_EXTENSIONS = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "alac", "aiff"
    )
}
