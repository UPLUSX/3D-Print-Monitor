package com.printmonitor.ui.components

import androidx.annotation.StringRes
import com.printmonitor.R
import com.printmonitor.model.Brands
import com.printmonitor.model.JobState
import com.printmonitor.model.TaskOutcome
import com.printmonitor.ui.settings.SoundRepeatMode
import com.printmonitor.ui.settings.ThemeMode
import com.printmonitor.ui.viewmodel.AlertKind
import com.printmonitor.ui.viewmodel.DetailSegment

// ============================================================================
// 领域枚举 → 字符串资源映射。Compose 层用 stringResource(...) 取文案，
// 运行日志等非界面文案走 Formatting.kt 里的纯函数。
// ============================================================================

@StringRes
fun jobStateLabelRes(state: JobState): Int = when (state) {
    JobState.Idle -> R.string.state_idle
    JobState.Preparing -> R.string.state_preparing
    JobState.Printing -> R.string.state_printing
    JobState.Paused -> R.string.state_paused
    JobState.Finished -> R.string.state_finished
    JobState.Failed -> R.string.state_failed
    JobState.Cancelled -> R.string.state_cancelled
    JobState.Offline -> R.string.state_offline
    JobState.Unknown -> R.string.state_unknown
}

@StringRes
fun outcomeLabelRes(outcome: TaskOutcome): Int = when (outcome) {
    TaskOutcome.Running -> R.string.outcome_running
    TaskOutcome.Finished -> R.string.outcome_finished
    TaskOutcome.Failed -> R.string.outcome_failed
    TaskOutcome.Cancelled -> R.string.outcome_cancelled
    TaskOutcome.Interrupted -> R.string.outcome_interrupted
}

@StringRes
fun brandLabelRes(brand: String?): Int = when {
    brand.equals(Brands.BAMBU, ignoreCase = true) -> R.string.brand_bambu
    brand.equals(Brands.CREALITY, ignoreCase = true) -> R.string.brand_creality
    brand.equals(Brands.SNAPMAKER, ignoreCase = true) -> R.string.brand_snapmaker
    else -> R.string.brand_unknown
}

@StringRes
fun alertKindLabelRes(kind: AlertKind): Int = when (kind) {
    AlertKind.Offline -> R.string.alerts_state_offline
    AlertKind.Failed -> R.string.alerts_state_failed
    AlertKind.Cancelled -> R.string.alerts_state_cancelled
}

@StringRes
fun detailSegmentLabelRes(segment: DetailSegment): Int = when (segment) {
    DetailSegment.Tasks -> R.string.detail_segment_tasks
    DetailSegment.History -> R.string.detail_segment_history
    DetailSegment.Timeline -> R.string.detail_segment_timeline
}

@StringRes
fun sourceLabelRes(source: String?): Int = when (source) {
    "ssdp" -> R.string.add_source_ssdp
    "portscan" -> R.string.add_source_portscan
    "studio-config" -> R.string.add_source_studio
    else -> R.string.add_source_unknown
}

@StringRes
fun themeModeLabelRes(mode: ThemeMode): Int = when (mode) {
    ThemeMode.System -> R.string.theme_system
    ThemeMode.Light -> R.string.theme_light
    ThemeMode.Dark -> R.string.theme_dark
}

@StringRes
fun soundRepeatLabelRes(mode: SoundRepeatMode): Int = when (mode) {
    SoundRepeatMode.Once -> R.string.repeat_once
    SoundRepeatMode.ThreeTimes -> R.string.repeat_three
    SoundRepeatMode.Loop -> R.string.repeat_loop
}
