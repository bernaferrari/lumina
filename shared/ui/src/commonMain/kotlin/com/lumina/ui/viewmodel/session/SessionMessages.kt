package com.lumina.ui.viewmodel.session

import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.ui.res.*
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_connect_to_a_computer_first
import com.lumina.ui.res.msg_connection_interrupted_reconnect_to_send_the
import com.lumina.ui.res.msg_connection_interrupted_try_again_after_reconnect
import com.lumina.ui.res.msg_couldn_t_open_this_folder_try
import com.lumina.ui.res.msg_file_transfer_is_disabled
import com.lumina.ui.res.msg_no_file_selected
import com.lumina.ui.res.msg_remote_entry_is_a_folder
import com.lumina.ui.res.msg_select_a_folder
import com.lumina.ui.res.msg_select_a_folder_and_destination
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim

/** The words for a locally refused transfer. */
fun transferRefusalText(refusal: TransferRefusal): UiText = when (refusal) {
    TransferRefusal.NO_FILE_SELECTED -> uiText(Res.string.msg_no_file_selected)
    TransferRefusal.FILE_TRANSFER_DISABLED -> uiText(Res.string.msg_file_transfer_is_disabled)
    TransferRefusal.NOT_CONNECTED -> uiText(Res.string.msg_session_is_not_connected)
    TransferRefusal.CONNECTION_INTERRUPTED -> uiText(Res.string.msg_connection_interrupted_reconnect_to_send_the)
    TransferRefusal.ENTRY_IS_A_FOLDER -> uiText(Res.string.msg_remote_entry_is_a_folder)
    TransferRefusal.SELECT_A_FOLDER -> uiText(Res.string.msg_select_a_folder)
    TransferRefusal.SELECT_FOLDER_AND_DESTINATION -> uiText(Res.string.msg_select_a_folder_and_destination)
}

/** The words for a remote file browser listing error code; an unknown code is the computer's own message. */
fun finderErrorText(code: String): UiText = when (finderErrorOf(code)) {
    FinderError.FILE_TRANSFER_DISABLED -> uiText(Res.string.msg_file_transfer_is_disabled)
    FinderError.NOT_CONNECTED -> uiText(Res.string.msg_connect_to_a_computer_first)
    FinderError.CONNECTION_INTERRUPTED -> uiText(Res.string.msg_connection_interrupted_try_again_after_reconnect)
    FinderError.COULD_NOT_OPEN -> uiText(Res.string.msg_couldn_t_open_this_folder_try)
    null -> verbatim(code)
}

/** The words for a viewer-permission refusal; the domain policy's own reason is kept only when it is new to the UI. */
fun permissionDenialText(reason: String): UiText = when (reason) {
    "Input is disabled (watch only)" -> uiText(Res.string.msg_permission_input_disabled)
    "File transfer is disabled" -> uiText(Res.string.msg_file_transfer_is_disabled)
    "Clipboard sync is disabled" -> uiText(Res.string.msg_permission_clipboard_disabled)
    "Tunneling is disabled" -> uiText(Res.string.msg_permission_tunneling_disabled)
    "Chat is disabled" -> uiText(Res.string.msg_permission_chat_disabled)
    "Remote power actions are disabled" -> uiText(Res.string.msg_permission_power_disabled)
    else -> verbatim(reason)
}

/** The name of an adaptive quality rung, as the quality label shows it. */
fun adaptiveLevelName(level: AdaptiveQualityLevel): UiText = uiText(
    when (level) {
        AdaptiveQualityLevel.EXCELLENT -> Res.string.msg_quality_level_excellent
        AdaptiveQualityLevel.GOOD -> Res.string.msg_quality_level_good
        AdaptiveQualityLevel.FAIR -> Res.string.msg_quality_level_fair
        AdaptiveQualityLevel.POOR -> Res.string.msg_quality_level_poor
        AdaptiveQualityLevel.CRITICAL -> Res.string.msg_quality_level_critical
    },
)
