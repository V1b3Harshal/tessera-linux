// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import com.termux.view.TerminalView

/**
 * The frame around a terminal, and the soft keyboard's owner.
 *
 * TerminalView (a final class) reports TYPE_TEXT_VARIATION_VISIBLE_PASSWORD so the IME stays
 * char-based. Gboard treats a password field as one where voice typing is off, so the mic
 * disappears. This frame holds focus instead, delegates the connection to the terminal, and
 * labels the field as plain multi-line text with suggestions off: still char-based, and
 * dictation works. Touches still go to the terminal child; only focus and keys are here.
 */
class TerminalKeyboardProxy(
    context: Context,
    private val target: () -> TerminalView?,
) : FrameLayout(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = target()?.onCreateInputConnection(outAttrs)
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        return connection
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        target()?.dispatchKeyEvent(event) ?: super.dispatchKeyEvent(event)
}
