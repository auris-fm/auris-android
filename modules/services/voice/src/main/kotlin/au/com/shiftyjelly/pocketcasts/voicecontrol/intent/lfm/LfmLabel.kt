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
        // No span when the prompt does not contain the utterance's tokens: Python's
        // last_user_token_span raises and training never sees such a sample, so the
        // router defers rather than pooling over a window nobody trained on.
        require(start >= 0) { "user utterance tokens not found in the prompt" }
        return start to start + userTokenIds.size - 1
    }
}
