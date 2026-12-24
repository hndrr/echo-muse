package dev.hndr.echomuse.audio

// Keep attachment locations out of the chat UI.
private val voiceLink = Regex(
    """!?\[(?:voice|audio|音声|ボイス)]\s*\(\s*<?(?:sandbox:|https?://)[^\r\n)]*\)""", RegexOption.IGNORE_CASE,
)
private val sandboxFile = Regex("""!?\[[^\]\n]*]\s*\(\s*<?sandbox:[^\r\n)]*\)|<?sandbox:/[^\s<>。、！？]+>?""", RegexOption.IGNORE_CASE)
internal fun visibleReply(text: String): String =
    text.replace(voiceLink, "").replace(sandboxFile, "").trim()
