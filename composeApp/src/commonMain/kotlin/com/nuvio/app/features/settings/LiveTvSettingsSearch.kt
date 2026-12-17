package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.isIos
import com.nuvio.app.features.livetv.data.LiveTvDns
import com.nuvio.app.features.livetv.record.NetworkLibraryPlatform
import com.nuvio.app.features.livetv.record.RecordingPlatform
import com.nuvio.app.features.livetv.sports.SportsRepository
import com.nuvio.app.features.livetv.sports.probe.sportsProbeSupported
import com.nuvio.app.features.livetv.sync.LiveTvDriveSync
import com.nuvio.app.features.livetv.ui.CrashReportPlatform
import com.nuvio.app.features.livetv.record.RecordingCommercialPlatform
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun liveTvSettingsSearchEntries(): List<SettingsSearchEntry> {
    val page = SettingsPage.LiveTv
    val pageTitle = stringResource(page.titleRes)
    val sharingTitle = stringResource(SettingsPage.Sharing.titleRes)
    var targetPage = page
    val sports by SportsRepository.settings.collectAsStateWithLifecycle()
    val drive by LiveTvDriveSync.state.collectAsStateWithLifecycle()
    val entries = mutableListOf<SettingsSearchEntry>()
    entries.add(SettingsSearchEntry("live-tv", pageTitle, "", pageTitle, "", "", page.icon, SettingsSearchTarget.Page(page)))
    var section: StringResource = Res.string.livetv_section_playlists

    @Composable
    fun row(name: StringResource, summary: StringResource? = null) {
        val title = stringResource(name)
        entries.add(
            SettingsSearchEntry(
                key = "live-tv-" + title,
                title = title,
                description = summary?.let { stringResource(it) }.orEmpty(),
                page = if (targetPage == page) pageTitle else sharingTitle,
                section = stringResource(section),
                category = "",
                icon = targetPage.icon,
                target = SettingsSearchTarget.Row(targetPage, title),
            ),
        )
    }

    section = Res.string.livetv_section_playlists
    row(Res.string.livetv_add_m3u, Res.string.livetv_add_m3u_description)
    row(Res.string.livetv_add_xtream, Res.string.livetv_add_xtream_description)
    row(Res.string.livetv_add_stalker, Res.string.livetv_add_stalker_description)
    row(Res.string.livetv_addon_add, Res.string.livetv_addon_add_description)

    section = Res.string.livetv_section_guides
    row(Res.string.livetv_add_epg, Res.string.livetv_add_epg_description)
    row(Res.string.livetv_days_ahead, Res.string.livetv_days_ahead_description)
    row(Res.string.livetv_hours_back, Res.string.livetv_hours_back_description)

    section = Res.string.livetv_section_general
    row(Res.string.livetv_update_all)
    row(Res.string.livetv_playlist_refresh, Res.string.livetv_playlist_refresh_description)
    row(Res.string.livetv_epg_refresh, Res.string.livetv_epg_refresh_description)
    row(Res.string.livetv_show_tab, Res.string.livetv_show_tab_description)
    row(Res.string.livetv_show_update_banners, Res.string.livetv_show_update_banners_description)
    if (LiveTvDns.supported) row(Res.string.livetv_dns, Res.string.livetv_dns_description)

    section = Res.string.livetv_section_channel_display
    row(Res.string.livetv_phone_logos, Res.string.livetv_phone_logos_description)
    row(Res.string.livetv_phone_names, Res.string.livetv_phone_names_description)
    row(Res.string.livetv_phone_numbers, Res.string.livetv_phone_numbers_description)
    row(Res.string.livetv_now_line, Res.string.livetv_now_line_description)
    row(Res.string.livetv_24_hour_clock, Res.string.livetv_24_hour_clock_description)
    row(Res.string.livetv_clean_group_names, Res.string.livetv_clean_group_names_description)
    row(Res.string.livetv_group_duplicate_channels, Res.string.livetv_group_duplicate_channels_description)
    row(Res.string.livetv_clean_vod_group_names, Res.string.livetv_clean_vod_group_names_description)
    row(Res.string.livetv_hide_stray_entries, Res.string.livetv_hide_stray_entries_description)

    section = Res.string.livetv_section_watching
    row(Res.string.livetv_search_options, Res.string.livetv_search_options_description)
    row(Res.string.livetv_subtitle_size, Res.string.livetv_subtitle_size_description)
    row(Res.string.livetv_subtitle_position, Res.string.livetv_subtitle_position_description)
    row(Res.string.livetv_audio_sync_settings, Res.string.livetv_audio_sync_settings_hint)
    if (!isIos) row(Res.string.livetv_captions_by_default, Res.string.livetv_captions_by_default_description)
    if (!isIos) row(Res.string.livetv_adaptive_buffer, Res.string.livetv_adaptive_buffer_description)
    if (!isIos) row(Res.string.livetv_pause_rewind, Res.string.livetv_pause_rewind_description)
    if (!isIos) row(Res.string.livetv_rewind_anytime, Res.string.livetv_rewind_anytime_description)
    if (!isIos) row(Res.string.livetv_rewind_minutes, Res.string.livetv_rewind_minutes_description)
    if (!isIos) row(Res.string.livetv_catchup_cache_local, Res.string.livetv_catchup_cache_local_description)
    row(Res.string.livetv_stream_format, Res.string.livetv_stream_format_description)
    row(Res.string.livetv_reconnect_automatically, Res.string.livetv_reconnect_automatically_description)
    row(Res.string.livetv_switch_backup, Res.string.livetv_switch_backup_description)
    row(Res.string.livetv_backup_order_title, Res.string.livetv_backup_order_row_subtitle)
    row(Res.string.livetv_remember_audio, Res.string.livetv_remember_audio_description)

    section = Res.string.livetv_section_catchup
    row(Res.string.livetv_catchup_prefer_hls, Res.string.livetv_catchup_prefer_hls_description)

    section = Res.string.livetv_section_on_demand
    row(Res.string.livetv_vod_options, Res.string.livetv_vod_search_sources)
    row(Res.string.livetv_vod_update_now)
    row(Res.string.livetv_vod_default_sort, Res.string.livetv_vod_default_sort_description)
    row(Res.string.livetv_vod_merge_duplicates, Res.string.livetv_vod_merge_duplicates_description)
    row(Res.string.livetv_vod_hide_non_english, Res.string.livetv_vod_hide_non_english_description)
    row(Res.string.livetv_vod_in_streams, Res.string.livetv_vod_in_streams_description)
    row(Res.string.livetv_vod_tab_position, Res.string.livetv_vod_tab_position_description)
    row(Res.string.livetv_vod_autoplay, Res.string.livetv_vod_autoplay_description)

    section = Res.string.livetv_sports
    row(Res.string.livetv_game_alerts, Res.string.livetv_game_alerts_description)
    row(Res.string.livetv_sports_preferred_groups)
    row(Res.string.livetv_sports_show, Res.string.livetv_sports_show_description)
    row(Res.string.livetv_sports_best_channel_first, Res.string.livetv_sports_best_channel_first_description)
    row(Res.string.livetv_sports_autoplay, Res.string.livetv_sports_autoplay_hint)
    if (sports.gameAutoplay == com.nuvio.app.features.livetv.sports.SportsAutoplayMode.CHECK) row(Res.string.livetv_sports_autoplay_limit, Res.string.livetv_sports_autoplay_limit_hint)
    if (sportsProbeSupported) row(Res.string.sports_channel_checks, Res.string.sports_channel_checks_description)
    row(Res.string.livetv_sports_hide_scores, Res.string.livetv_sports_hide_scores_description)
    if (!sports.hideScores) row(Res.string.livetv_sports_score_delay, Res.string.livetv_sports_score_delay_description)
    row(Res.string.livetv_sports_score_chip, Res.string.livetv_sports_score_chip_description)
    if (!sports.hideScores) row(Res.string.livetv_goal_popups, Res.string.livetv_goal_popups_description)
    row(Res.string.livetv_sports_show_highlights, Res.string.livetv_sports_show_highlights_description)
    row(Res.string.livetv_sports_show_condensed, Res.string.livetv_sports_show_condensed_description)

    section = Res.string.livetv_parental
    row(Res.string.livetv_parental_pin, Res.string.livetv_parental_pin_description)
    row(Res.string.livetv_parental_lock_adult, Res.string.livetv_parental_lock_adult_description)
    row(Res.string.livetv_parental_lock_logins, Res.string.livetv_parental_lock_logins_description)
    row(Res.string.livetv_parental_locked_groups, Res.string.livetv_parental_locked_groups_description)

    section = Res.string.livetv_ui_calendar
    row(Res.string.livetv_calendar_country, Res.string.livetv_calendar_country_description)
    row(Res.string.livetv_ui_cal_upcoming_row, Res.string.livetv_ui_cal_upcoming_row_desc)
    row(Res.string.livetv_ui_cal_new_cards, Res.string.livetv_ui_cal_new_cards_desc)
    row(Res.string.livetv_ui_cal_hide_spoilers, Res.string.livetv_ui_cal_hide_spoilers_desc)
    row(Res.string.livetv_ui_cal_games, Res.string.livetv_ui_cal_games_desc)

    section = Res.string.livetv_section_reminders
    row(Res.string.livetv_reminders_list, Res.string.livetv_reminders_list_description)
    row(Res.string.livetv_reminder_lead, Res.string.livetv_reminder_lead_description)

    section = Res.string.livetv_section_recordings
    row(Res.string.livetv_rec_storage_title)
    row(Res.string.livetv_rec_optimization)
    if (RecordingCommercialPlatform.available()) row(Res.string.livetv_recording_commercial_show_title, Res.string.livetv_recording_commercial_show_description)
    if (RecordingCommercialPlatform.available()) row(Res.string.livetv_recording_commercial_auto_title, Res.string.livetv_recording_commercial_auto_description)
    if (RecordingCommercialPlatform.available()) row(Res.string.livetv_recording_commercial_detect_title, Res.string.livetv_recording_commercial_detect_description)
    row(Res.string.livetv_rec_delete_after, Res.string.livetv_rec_delete_after_description)
    row(Res.string.livetv_rec_padding_pre, Res.string.livetv_rec_padding_pre_description)
    row(Res.string.livetv_rec_padding_post, Res.string.livetv_rec_padding_post_description)
    row(Res.string.livetv_rec_series_keep, Res.string.livetv_rec_series_keep_description)
    if (NetworkLibraryPlatform.available) row(Res.string.livetv_rec_network_folder, Res.string.livetv_rec_network_folder_description)
    row(Res.string.livetv_rec_space_rule, Res.string.livetv_rec_space_rule_description)
    if (!RecordingPlatform.canScheduleExact()) row(Res.string.livetv_rec_exact_alarms, Res.string.livetv_rec_exact_alarms_description)
    if (!RecordingPlatform.notificationsAllowed()) row(Res.string.livetv_rec_notifications, Res.string.livetv_rec_notifications_description)

    section = Res.string.livetv_section_backup
    // Where Profiles & Sync exists, sync and backups live there.
    val sharing = com.nuvio.app.features.sharing.SharingPlatform.available
    if (sharing) {
        targetPage = SettingsPage.Sharing
        section = Res.string.sharing_section_backups
    }
    row(Res.string.livetv_import_file, Res.string.livetv_import_file_description)
    row(Res.string.livetv_export_file, Res.string.livetv_export_file_description)
    if (sharing) section = Res.string.sharing_group_sync
    if (drive.available && !drive.connected && !sharing) row(Res.string.livetv_drive_sign_in, Res.string.livetv_drive_sign_in_description)
    if (drive.available && drive.connected) row(Res.string.livetv_drive_account)
    if (drive.available && drive.connected) row(Res.string.livetv_drive_auto_sync, Res.string.livetv_drive_auto_sync_description)
    if (drive.available && drive.connected) row(Res.string.livetv_backup_now, Res.string.livetv_backup_now_description)
    if (drive.available && drive.connected) row(Res.string.livetv_restore, Res.string.livetv_restore_description)
    if (drive.available && drive.connected) row(Res.string.livetv_drive_sign_out, Res.string.livetv_drive_sign_out_description)
    if (sharing) {
        row(Res.string.livetv_ui_sync_turn_on)
        row(Res.string.livetv_ui_sync_now, Res.string.livetv_ui_sync_now_desc)
    }
    targetPage = SettingsPage.LiveTv

    section = Res.string.livetv_section_help
    row(Res.string.livetv_report_title, Res.string.livetv_report_description)
    if (CrashReportPlatform.supported) row(Res.string.livetv_crash_report_title, Res.string.livetv_crash_report_description)
    return entries
}
