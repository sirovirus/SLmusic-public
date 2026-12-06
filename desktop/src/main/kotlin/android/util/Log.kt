package android.util

/**
 * 2026-11-15 Windows판: SLmusic 공용 AppLog.kt가 부르는 android.util.Log.println 대체.
 * 콘솔(SLmusic-console.cmd)에서 볼 수 있게 표준오류로 내보낸다. 파일 로그는 AppLog가 따로 쓴다.
 */
object Log {
    const val INFO = 4
    const val WARN = 5
    const val ERROR = 6

    fun println(priority: Int, tag: String, msg: String): Int {
        System.err.print(msg)
        return msg.length
    }
}
