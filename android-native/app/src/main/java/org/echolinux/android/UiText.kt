package org.echolinux.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

internal sealed interface UiText {
    data object Empty : UiText

    data class Resource(@param:StringRes val id: Int, val args: List<Any> = emptyList()) : UiText {
        constructor(@StringRes id: Int, vararg args: Any) : this(id, args.toList())
    }

    data class Raw(val value: String) : UiText

    fun format(res: Resources): String =
        when (this) {
            Empty -> ""
            is Raw -> value
            is Resource ->
                if (args.isEmpty()) res.getString(id) else res.getString(id, *args.toTypedArray())
        }

    fun format(ctx: Context): String = format(ctx.resources)
}

@Composable
internal fun UiText.asString(): String =
    when (this) {
        UiText.Empty -> ""
        is UiText.Raw -> value
        is UiText.Resource ->
            if (args.isEmpty()) stringResource(id) else stringResource(id, *args.toTypedArray())
    }

@Composable
internal fun ChatView.displayTitle(): String = title.ifBlank { stringResource(R.string.new_chat) }

@Composable
internal fun DeviceView.displayLabel(): String =
    label.ifBlank { stringResource(R.string.new_device) }

@Composable
internal fun Attachment.displayName(): String =
    name.ifBlank { stringResource(R.string.attachment) }

@Composable
internal fun Line.previewText(): String =
    when {
        deleted -> stringResource(R.string.message_deleted)
        poll != null -> text
        pay != null -> Content.formatEur(pay.amt)
        loc != null -> stringResource(R.string.location)
        file?.voice == true -> stringResource(R.string.voice_message)
        file != null -> file.displayName()
        else -> text
    }
