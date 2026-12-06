package android.content

import java.io.File

/**
 * 2026-11-15 Windows판: 공용 ServerCertificateStore.initialize(context) 오버로드가 컴파일되도록 둔 자리표시.
 * 데스크톱은 initialize(File)만 쓰며 이 클래스의 객체를 만들지 않는다.
 */
abstract class Context {
    abstract val applicationContext: Context
    abstract val filesDir: File
}
