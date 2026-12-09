package com.github.kusl.meshnotes.core

/** Turns what another app shared (a link, a title, some text) into the start of a note. */
object SharedText {
    /**
     * Joins [subject] and [text] the way a person would write them: the subject (a video or page
     * title, say) on its own line above the text, unless the text already contains it.
     * Returns null when there is nothing to put in a note.
     */
    fun draft(subject: CharSequence?, text: CharSequence?): String? {
        val s = subject?.toString()?.trim().orEmpty()
        val t = text?.toString()?.trim().orEmpty()
        val joined = when {
            s.isEmpty() -> t
            t.isEmpty() -> s
            t.contains(s) -> t
            else -> "$s\n$t"
        }
        return joined.takeIf { it.isNotEmpty() }?.take(Records.MAX_TEXT_LENGTH)
    }

    /** Adds [shared] to what is already in the composer, on a new line, so nothing typed is lost. */
    fun append(current: String, shared: String): String {
        val joined = if (current.isBlank()) shared else current.trimEnd() + "\n" + shared
        return joined.take(Records.MAX_TEXT_LENGTH)
    }
}
