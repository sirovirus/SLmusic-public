package com.siroloki.slmusic.desktop

import com.siroloki.slmusic.data.log.AppLog
import uk.co.caprica.vlcj.factory.MediaPlayerFactory

/**
 * 2026-11-15: VLC(libvlc) 준비. zip 안 vlc 폴더는 SLmusic.cmd가 -Djna.library.path와 VLC_PLUGIN_PATH로 알려 준다.
 * 못 찾아도 앱은 켜지고(목록 보기 가능) 재생할 때 이유를 보여 준다.
 */
class VlcRuntime private constructor(val factory: MediaPlayerFactory?, val problem: String) {
    val available: Boolean get() = factory != null

    companion object {
        /** Android VlcAudioPlayerEngine과 같은 오디오 옵션(안드로이드 전용 출력 옵션 제외). */
        val OPTIONS = listOf("--no-video", "--audio-time-stretch", "--network-caching=1000", "--http-reconnect", "--no-spdif")

        fun create(): VlcRuntime = try {
            val factory = MediaPlayerFactory(OPTIONS)
            AppLog.i("Player", "VLC 준비됨 · ${factory.application().version()}")
            VlcRuntime(factory, "")
        } catch (e: Throwable) {  // libvlc가 없으면 UnsatisfiedLinkError 등 Error가 난다
            AppLog.e("Player", "VLC 준비 실패", e)
            val first = e.message.orEmpty().lineSequence().firstOrNull().orEmpty().take(120)
            VlcRuntime(null, "$first\n압축을 모두 푼 뒤 SLmusic.cmd로 실행했는지, vlc 폴더가 같은 곳에 있는지 확인해 주세요.")
        }
    }
}
