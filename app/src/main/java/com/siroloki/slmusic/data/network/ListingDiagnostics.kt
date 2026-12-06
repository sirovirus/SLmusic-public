package com.siroloki.slmusic.data.network

import com.siroloki.slmusic.data.log.AppLog
import com.siroloki.slmusic.data.model.MediaItem

/** 2026-11-01: describe playback filtering separately from items retained for browsing. */
internal object ListingDiagnostics {
    fun items(protocol: String, path: String, items: List<MediaItem>) {
        AppLog.i(protocol, "목록 경로=$path 항목=${items.size} 폴더=${items.count { it.isDirectory }} 음악=${items.count { it.isAudio }}")
        items.forEach { item ->
            val reason = when {
                item.isDirectory -> "폴더 (탐색 허용)"
                item.isAudio -> "음원 허용 확장자=${MediaItem.extension(item.name)}"
                item.isZip -> "재생 필터 제외: ZIP (탐색 허용)"
                item.isLyric -> "재생 필터 제외: LRC (가사 허용)"
                else -> "재생 필터 제외: 미지원 확장자=${MediaItem.extension(item.name)} (목록 유지)"
            }
            AppLog.i(protocol, "항목 이름=${item.name} $reason")
        }
    }
}
