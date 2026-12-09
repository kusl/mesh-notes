package com.github.kusl.meshnotes.share

import com.github.kusl.meshnotes.core.SharedText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * Text shared to Mesh Notes from another app, waiting for the composer to pick it up.
 * It lives in the app container, so it survives the activity being recreated before the
 * New note screen has taken it.
 */
class ShareInbox {
    private val _pending = MutableStateFlow<String?>(null)

    val pending: StateFlow<String?> = _pending.asStateFlow()

    fun offer(text: String) {
        _pending.update { old -> if (old == null) text else SharedText.append(old, text) }
    }

    /** Hands the waiting text to exactly one caller. */
    fun take(): String? = _pending.getAndUpdate { null }
}
