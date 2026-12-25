package au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm

object LfmLabel {
    fun parse(label: String): Pair<String, String> {
        val separator = label.indexOf(':')
        require(separator >= 0) { "invalid label $label" }
        val tool = label.substring(0, separator)
        val action = label.substring(separator + 1)
        return tool to action
    }
}

object LfmTokenSpan {
    fun lastUserTokenSpan(promptTokenIds: IntArray, userTokenIds: IntArray): Pair<Int, Int> {
        require(promptTokenIds.isNotEmpty()) { "prompt must not be empty" }
        require(userTokenIds.isNotEmpty()) { "user utterance must not be empty" }
        var start = -1
        val userList = userTokenIds.toList()
        if (promptTokenIds.size >= userTokenIds.size) {
            for (index in 0..promptTokenIds.size - userTokenIds.size) {
                val slice = promptTokenIds.sliceArray(index until index + userTokenIds.size).toList()
                if (slice == userList) {
                    start = index
                }
            }
        }
        if (start >= 0) {
            return start to start + userTokenIds.size - 1
        }
        // BPE can merge across the user/transcript boundary. Prefer a trailing
        // window sized to the utterance so dialog history does not dominate.
        val window = maxOf(userTokenIds.size, 32).coerceAtMost(promptTokenIds.size)
        val fallbackStart = promptTokenIds.size - window
        return fallbackStart to promptTokenIds.lastIndex
    }
}
