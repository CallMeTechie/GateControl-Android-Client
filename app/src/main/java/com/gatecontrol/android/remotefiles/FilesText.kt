package com.gatecontrol.android.remotefiles

import android.content.res.Resources
import androidx.annotation.StringRes
import com.gatecontrol.android.R
import java.util.Locale

/** The sentences for the codes of the file area; an unknown one gets the general sentence. */
object FilesText {
    @StringRes
    fun error(code: String): Int = when (code) {
        "exists", "is_folder" -> R.string.files_err_exists
        "too_large" -> R.string.files_err_too_large
        "payload_too_large" -> R.string.files_err_payload_too_large
        "not_found" -> R.string.files_err_not_found
        "not_file" -> R.string.files_err_not_file
        "no_place" -> R.string.files_err_no_place
        "is_link" -> R.string.files_err_is_link
        "no_rights" -> R.string.files_err_no_rights
        "partly" -> R.string.files_err_partly
        "no_text" -> R.string.files_err_no_text
        "zip_slow" -> R.string.files_err_zip_slow
        "zip_large" -> R.string.files_err_zip_large
        "keeps_owner" -> R.string.files_err_keeps_owner
        "stale" -> R.string.files_err_stale
        "into_itself" -> R.string.files_err_into_itself
        "same_place" -> R.string.files_err_same_place
        "too_many" -> R.string.files_err_too_many
        "changed" -> R.string.files_err_changed
        "denied" -> R.string.files_err_denied
        "read_only" -> R.string.files_err_read_only
        "system" -> R.string.files_err_system
        "in_trash" -> R.string.files_err_in_trash
        "mounted" -> R.string.files_err_mounted
        "moved" -> R.string.files_err_moved
        "idle" -> R.string.files_err_idle
        "no_trash", "no_own_trash" -> R.string.files_err_no_trash
        "no_space" -> R.string.files_err_no_space
        "busy" -> R.string.files_err_busy
        "no_sftp" -> R.string.files_err_no_sftp
        "exec_refused" -> R.string.files_err_exec_refused
        "exec_failed" -> R.string.files_err_exec_failed
        "ended" -> R.string.files_err_ended
        "timeout" -> R.string.files_err_timeout
        "closed", "protocol", "short" -> R.string.files_err_closed
        "auth_failed", "key_unreadable", "credential_unreadable", "credential_not_found", "credential_required" -> R.string.files_err_auth_failed
        "unreachable" -> R.string.files_err_unreachable
        "host_key_mismatch" -> R.string.files_err_host_key_mismatch
        "host_key_unpinned" -> R.string.files_err_host_key_unpinned
        "invalid" -> R.string.files_err_invalid
        "offline" -> R.string.files_err_offline
        "areas" -> R.string.files_err_areas
        "sudo_off" -> R.string.files_err_sudo_off
        "sudo_wait" -> R.string.files_err_sudo_wait
        "second_factor" -> R.string.files_err_second_factor
        "account_locked" -> R.string.files_err_account_locked
        "no_sudo" -> R.string.files_err_no_sudo
        "sudo_limited" -> R.string.files_err_sudo_limited
        "sudo_tty" -> R.string.files_err_sudo_tty
        "sudo_missing" -> R.string.files_err_sudo_missing
        "sudo_failed" -> R.string.files_err_sudo_failed
        // the channel with the rights of an account (as administrator another sentence: FilesCore.why)
        "account_lost" -> R.string.files_err_account_lost
        "account_unclear" -> R.string.files_err_account_unclear
        "account_trash" -> R.string.files_err_account_trash
        // the server goes on as root then and does not say it; should it ever: the general sentence
        "account_none" -> R.string.files_err_other
        "root_over" -> R.string.files_err_root_over
        "root_away" -> R.string.files_err_root_away
        // the phone's own
        "phone_space" -> R.string.files_err_phone_space
        "phone_write" -> R.string.files_err_phone_write
        "phone_read" -> R.string.files_err_phone_read
        "phone_changed" -> R.string.files_err_phone_changed
        "phone_name" -> R.string.files_err_phone_name
        "phone_many" -> R.string.files_err_phone_many
        "phone_folder" -> R.string.files_err_phone_folder
        // the end of the area
        "device_disabled" -> R.string.files_end_device_disabled
        "account_disabled" -> R.string.files_end_account_disabled
        "unauthorized" -> R.string.files_end_unauthorized
        "not_allowed" -> R.string.files_end_not_allowed
        "unavailable" -> R.string.files_end_unavailable
        else -> R.string.files_err_other
    }

    /** Why the plugin gives no ticket (contract §3). */
    @StringRes
    fun ticket(code: String): Int = when (code) {
        "files_off", "invalid", "invalid_answer", "http_404" -> R.string.files_plug_files_off
        "no_right", "forbidden" -> R.string.files_plug_no_right
        "code_required" -> R.string.files_plug_code
        "disabled" -> R.string.files_plug_disabled
        "maintenance" -> R.string.files_plug_maintenance
        "credential_unreadable", "credential_required", "credential_missing" -> R.string.files_plug_credential
        "ssh_off" -> R.string.files_plug_ssh_off
        "not_allowed" -> R.string.files_plug_changed
        // 429: too many open areas, or too many tickets nobody opened yet
        "limit", "limit_reached", "busy", "areas", "rate_limited", "http_429" -> R.string.files_err_areas
        "offline", "vpn_down", "unreachable" -> R.string.files_plug_offline
        "network", "http_502", "http_503", "http_504" -> R.string.files_err_offline
        "http_401" -> R.string.files_end_unauthorized
        "device_disabled" -> R.string.files_end_device_disabled
        "account_disabled" -> R.string.files_end_account_disabled
        else -> R.string.files_err_other
    }

    @StringRes
    fun name(f: NameFault): Int = when (f) {
        NameFault.EMPTY -> R.string.files_name_empty
        NameFault.SLASH -> R.string.files_name_slash
        NameFault.DOTS -> R.string.files_name_dots
        NameFault.LONG -> R.string.files_name_long
    }
}

/** [Words] in the language of these resources. */
fun Resources.text(w: Words): String {
    val locale: Locale = configuration.locales[0] ?: Locale.getDefault()
    fun args(l: List<Any>): Array<Any> = l.map { if (it is Words) text(it) else FilesKit.shown(it.toString()) }.toTypedArray()
    return when (w) {
        is Words.Plain -> FilesKit.shown(w.text)
        is Words.Text -> if (w.args.isEmpty()) getString(w.id) else getString(w.id, *args(w.args))
        is Words.Count -> getQuantityString(w.id, w.n, FilesKit.count(w.n, locale), *args(w.args))
        is Words.Join -> w.parts.joinToString(w.by) { text(it) }
    }
}
