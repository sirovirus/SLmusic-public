# SLmusic 설계 및 구현 계획서 (Architecture & Implementation Plan)

- **문서 버전**: 1.0.0
- **작성 일자**: 2026-11-01
- **대상 기기**: Android Phone (Android 7.0+ / API 24~35) 및 NVIDIA SHIELD TV Pro 2019 (Android TV 11 / API 30)
- **프로젝트 위치**: `프로젝트 루트(`SLmusic/`)`
- **참조 모델**: 자매 프로젝트 SLplayer (동일 스타일, 아키텍처 스택 계승)

---

## 1. 목표 및 범위 (Goals & Scope)

### 1.1 목표
스마트폰과 NVIDIA SHIELD TV Pro 2019 환경에서 폰 내부 저장소(로컬) 및 NAS(SMB, FTP)에 보관된 다양한 음원을 다운로드나 전체 압축 해제 없이 즉시 탐색하고 스트리밍 재생하는 고성능 네트워크 오디오 플레이어 구축.

### 1.2 핵심 범위
1. **다중 스토리지 소스**:
   - 폰 내부 저장소 (MediaStore API 및 Storage Access Framework / Scoped Storage).
   - NAS 원격 스토리지: SMB(SMBv2/v3), FTP(표준 FTP/FTPS).
   - **지능형 듀얼 호스트 Fallback**: NAS 접속 시 동일 공유기에 연결된 경우 내부 LAN IP(2초 단축 타임아웃)로 초고속 직결, 외부망 접속 시 외부 도메인/WAN IP(15초)로 자동 전환(실패 시 2분 백오프 캐시 적용, SLplayer 방식 계승).
2. **ZIP 아카이브 무해제 스트리밍 (Virtual VFS)**:
   - 압축 파일을 다운로드하거나 풀지 않고 일반 폴더처럼 트리 탐색.
   - **무압축(Stored, Method 0)**: Local File Header 오프셋 기반 Range 직접 읽기로 Zero-Extract 무지연 재생/시크.
   - **압축(Deflated, Method 8)**: 온디맨드 스트리밍 디컴프레션(Tee Pipe Cache) 파이프라인으로 첫 소절 즉시 재생 및 자유로운 시크 지원.
3. **무제한 음원 포맷 지원**:
   - 손실/무손실 포맷: MP3, AAC, M4A, FLAC, ALAC, WAV, OGG, Opus.
   - 고음질/비표준 포맷: APE(Monkey's Audio), WMA, DSD(DSF, DFF / DSD-to-PCM).
4. **가사(Lyrics) 완벽 지원 및 노래방식 싱크 뷰**:
   - 오디오 내장 태그(ID3v2 USLT/SYLT, Vorbis Comment, MP4) + 동명 `.lrc` 사이드카 파일.
   - 인코딩 자동 감지: BOM, Strict UTF-8, UTF-16LE/BE, 한국어 CP949/EUC-KR 자동 폴백.
   - 노래방 뷰: 재생 위치 추적, 현재 행 하이라이트, 중앙 자동 스크롤, 가사 줄 클릭/D-pad 선택 시 즉시 시크.
5. **백그라운드 재생 & 시스템 미디어 통합**:
   - Android 14+ 대응 포그라운드 서비스(`FOREGROUND_SERVICE_MEDIA_PLAYBACK`).
   - `MediaSessionCompat`: 잠금화면 컨트롤, 블루투스 이어폰/헤드폰/차량 미디어 키(AVRCP) 연동, 오디오 포커스 관리.
6. **UI 및 기기 적응성 (nPlayer 감성)**:
   - 모바일: 세련된 다크 테마, 흰색 간결 아이콘, 브레드크럼 파일 브라우저, 하단 미니 플레이어, 슬라이딩/모달 전체 플레이어.
   - TV (SHIELD TV Pro 2019): D-pad 포커스 완전 제어(포커스 링, 스케일 업 애니메이션), Leanback 런처 배너, 16:9 대화면 분할(좌측 앨범아트/컨트롤 + 우측 노래방 가사/큐).
   - 접속 로그 뷰어: 연결 실패 원인 진단, Range 스트리밍 상태, 보안 자격증명 마스킹, 인앱 실시간 확인.
7. **빌드 산출물**:
   - 버전 명시 APK: `SLmusic-<ver>-arm64.apk`, `SLmusic-<ver>-armv7.apk`, `SLmusic-<ver>.apk`
   - 루트 디렉토리(`프로젝트 루트(`SLmusic/`)`) 자동 복사.

---

## 2. 시스템 아키텍처 (Architecture)

Clean Architecture 원칙에 따라 관심사를 분리하고, 비동기 상태 관리는 Kotlin Coroutines 및 Flow 기반 MVVM 패턴을 적용한다.

```
+-----------------------------------------------------------------------------------+
|                            Presentation Layer (UI)                                |
|  - ServerListActivity / FileBrowserActivity / PlayerActivity / LogViewerActivity  |
|  - MiniPlayerView / LyricsSyncView (Karaoke) / QueueBottomSheetDialog              |
|  - D-pad Focus Manager (TV) / Leanback Launcher Integration                        |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
|                         Background Service & Session Layer                        |
|  - MusicPlaybackService (Foreground Service, Wakelock, WifiLock)                  |
|  - MediaSessionCompat / MediaNotificationManager / AudioFocusController           |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
|                               Audio Engine Layer                                  |
|  - AudioPlayerEngine Interface                                                    |
|  - VlcAudioPlayerEngine (LibVLC 3.6.4 C/C++ Native Decoders: DSD/APE/FLAC/etc.)    |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
|                        Local Streaming Proxy Layer                                |
|  - LocalStreamServer (127.0.0.1 HTTP 1.1 Proxy, UUID Token Security)              |
|  - StreamRequestHandler (RFC 7233 Byte Range: 206 Partial Content)                |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
|                   Virtual File System & Data Source Layer                         |
|  - MediaDataSource (Local, SMB, FTP)                                              |
|  - NetworkConnection (Dual-Host LAN 2s / WAN 15s Fallback + Backoff)              |
|  - ZipVirtualFileSystem (Central Directory Range Read, Stored / Deflate Stream)   |
|  - LyricsParser & TextDecoding (ID3/LRC, BOM, UTF-8, CP949)                       |
|  - AppDatabase (Room) & CredentialManager (Keystore EncryptedPrefs) & AppLog      |
+-----------------------------------------------------------------------------------+
```

---

## 3. 모듈 및 패키지 구조 (Module & Package Structure)

단일 모듈(`app`) 구조로 가볍고 신속한 빌드를 유지하며, SLplayer와 완벽히 호환되는 구조로 배치한다.

```
com.siroloki.slmusic
├── data
│   ├── db
│   │   ├── AppDatabase.kt             # Room DB (서버 목록, 재생 큐, 최근 재생 히스토리)
│   │   ├── ServerDao.kt               # 서버 저장/수정/삭제 DAO
│   │   └── PlaylistDao.kt             # 재생 대기열 및 플레이리스트 DAO
│   ├── log
│   │   └── AppLog.kt                  # 롤링 파일 로거 (512KB x 3, 비밀번호 자동 마스킹)
│   ├── model
│   │   ├── ServerEntity.kt            # 서버 접속 정보 (ID, 이름, 프로토콜, host, internalHost, port 등)
│   │   ├── ServerType.kt              # LOCAL, SMB, FTP 열거형
│   │   ├── MediaItem.kt               # 브라우저 항목 (파일, 폴더, ZIP, 음악, 가사)
│   │   ├── AudioTrack.kt              # 재생 큐 트랙 정보 (메타데이터, URI, 스트림 URL)
│   │   └── LyricLine.kt               # 싱크 가사 데이터 (시작시간 ms, 텍스트)
│   ├── network
│   │   ├── NetworkConnection.kt       # 듀얼 호스트 주소 해석 및 Fallback 시도 (LAN 2초/WAN 15초)
│   │   ├── ConnectionTester.kt        # 서버 추가/수정 시 다이얼로그 연결 진단
│   │   ├── SmbClientHelper.kt         # smbj 래퍼 (SMB2/3 세션 풀, 디렉토리 탐색, Range 읽기)
│   │   ├── FtpClientHelper.kt         # commons-net 래퍼 (Passive FTP/FTPS, REST Range)
│   │   ├── LocalStreamServer.kt       # 루프백 HTTP 서버 (포트 동적 할당, 토큰 검증)
│   │   └── StreamRequestHandler.kt    # HTTP 1.1 Range 및 Partial Content 응답 처리
│   ├── prefs
│   │   └── PlayerPrefs.kt             # 재생 모드(반복/셔플), 마지막 재생 위치, 볼륨 설정
│   ├── security
│   │   └── CredentialManager.kt       # Keystore 기반 EncryptedSharedPreferences (비밀번호 보관)
│   ├── source
│   │   ├── MediaSourceResolver.kt     # URI -> HttpStreamResource 매핑
│   │   ├── LocalStreamResource.kt     # 로컬 파일 RandomAccessFile Range 읽기
│   │   ├── RemoteStreamResource.kt    # SMB/FTP Range 읽기
│   │   └── ZipStreamResource.kt       # ZIP 엔트리 스트리밍 (Stored/Deflated)
│   ├── text
│   │   └── TextDecoding.kt            # BOM, Strict UTF-8, UTF-16, CP949/EUC-KR 디코딩
│   └── zip
│       ├── ZipArchiveParser.kt        # EOCD 및 Central Directory 원격 Range 파서
│       ├── ZipEntryInfo.kt            # ZIP 내 파일 메타데이터 (압축방식, 오프셋, 크기)
│       └── ZipStreamCache.kt          # Deflate 실시간 디컴프레션용 LRU 임시 캐시
├── domain
│   ├── lyrics
│   │   ├── LyricsExtractor.kt         # 내장 태그(ID3/Vorbis/MP4) 및 .lrc 탐색/추출
│   │   ├── LrcParser.kt               # [mm:ss.xx] 타임스탬프 파싱 및 정렬
│   │   └── LyricsSynchronizer.kt      # 재생 시간 기준 현재 가사 라인 이진 탐색
│   └── player
│       ├── AudioPlayerEngine.kt       # 오디오 엔진 추상화 인터페이스
│       ├── VlcAudioPlayerEngine.kt    # LibVLC 연동 구현체 (이벤트, 포맷 디코딩, 시크)
│       └── PlaybackQueueManager.kt    # 큐 관리, 셔플(Fisher-Yates), 반복 모드(All/One/Off)
├── service
│   ├── MusicPlaybackService.kt        # Foreground Service (미디어 수명주기, 락 관리)
│   ├── MediaNotificationManager.kt    # Android MediaStyle 알림 및 잠금화면 뷰
│   └── MediaSessionCallback.kt        # 블루투스/시스템 미디어 키 처리
└── ui
    ├── common
    │   ├── FocusHelper.kt             # TV D-pad 포커스 시각 효과(스트로크, 스케일)
    │   └── UiExtensions.kt            # 시간 포맷, 뷰 확장 함수
    ├── server
    │   ├── ServerListActivity.kt      # 메인 서버/로컬 목록 화면
    │   ├── ServerAdapter.kt           # 서버 카드 리사이클러뷰 어댑터
    │   └── ServerEditDialog.kt        # 서버 추가/수정 다이얼로그 (내부/외부 IP 입력)
    ├── browser
    │   ├── FileBrowserActivity.kt     # 파일/폴더/ZIP 탐색기
    │   ├── FileAdapter.kt             # 파일 아이템 어댑터 (아이콘, 메타 표시)
    │   └── MiniPlayerView.kt          # 브라우저 하단 미니 플레이어 위젯
    ├── player
    │   ├── PlayerActivity.kt          # 전체화면 오디오 플레이어 (모바일/TV 분기)
    │   ├── LyricsAdapter.kt           # 노래방 싱크 가사 리사이클러뷰 어댑터
    │   └── QueueDialog.kt             # 현재 재생 큐 바텀시트/팝업
    └── log
        └── LogViewerActivity.kt       # 실시간 접속/재생 로그 뷰어
```

---

## 4. 라이브러리 선택과 이유 (Library Selection & Rationale)

### 4.1 오디오 재생 엔진: LibVLC vs Media3(ExoPlayer + FFmpeg 확장) 비교 및 선정

| 평가 항목 | LibVLC (`org.videolan.android:libvlc-all:3.6.4`) | Media3 (ExoPlayer + `media3-decoder-ffmpeg`) |
| :--- | :--- | :--- |
| **코덱 커버리지** | **모든 포맷 완벽 지원**<br>(MP3, AAC, FLAC, ALAC, WAV, OGG, Opus, **APE, WMA, DSD DSF/DFF**) | **비주류 포맷 미지원**<br>(ExoPlayer 기본은 APE, WMA, DSD 미지원) |
| **DSD (DSF/DFF) 지원** | **기본 내장** (1-bit DSD to PCM 네이티브 변환 지원) | **불가** (FFmpeg 확장을 써도 DSF 컨테이너 파서 직접 구현 필요) |
| **APE / WMA 지원** | **기본 내장** (별도 설정 없이 네이티브 재생) | **불가** (커스텀 Extractor 및 디먹서 빌드/작성 필요) |
| **빌드 복잡도** | **극도로 단순** (Maven Central Prebuilt AAR 제공, NDK 불필요) | **극도로 복잡** (NDK 수동 컴파일, C++ 바이너리 빌드 및 유지보수 부담) |
| **네트워크 스트리밍** | 로컬 HTTP Range 스트리밍(`127.0.0.1`)과 완벽 호환 | HTTP 스트리밍 호환 양호 |
| **SLplayer와의 일관성** | **100% 동일 스택** (검증된 바이너리 및 안정성 재활용) | 신규 도입으로 인한 추가 리스크 존재 |

> **선택 근거**: SLmusic의 핵심 요구사항인 **APE, WMA, DSD(DSF/DFF)를 포함한 전 음원 포맷 지원**을 충족하기 위해서는 **LibVLC (3.6.4)** 채택이 필수적이다. Media3는 Android 표준 MediaSession에는 적합하나 비표준 오디오 컨테이너(DSF, DFF, APE) 디먹싱을 지원하지 않아 NDK 빌드 및 파서 자체 제작이라는 심각한 오버헤드가 발생한다. 따라서 **재생 엔진은 LibVLC로 구현하고, 백그라운드/알림/블루투스 제어는 AndroidX MediaSessionCompat을 결합하는 하이브리드 아키텍처**를 확정한다.

### 4.2 프로토콜 및 네트워크
1. **SMB Client**: `com.hierynomus:smbj:0.13.0`
   - 순수 Java 기반 SMB2/SMB3 클라이언트.
   - 랜덤 액세스 파일 읽기(`DiskShare.openFile` with read attributes) 지원으로 Range 스트리밍 및 원격 Central Directory 파싱에 최적.
2. **FTP Client**: `commons-net:commons-net:3.11.1`
   - 아파치 오픈소스 표준 FTP/FTPS 라이브러리.
   - `setRestartOffset()`을 통한 HTTP Range 대응 및 패시브 모드 지원.
   - Java 17 Desugaring(`desugar_jdk_libs:2.1.5`)과 함께 사용하여 Android 저버전 호환성 확보.

### 4.3 데이터베이스 및 보안
1. **Room DB**: `androidx.room:room-runtime:2.6.1` + `room-ktx`
   - 서버 목록 및 재생 히스토리 관리. Coroutines Flow 기본 지원.
2. **비밀번호 암호화**: `androidx.security:security-crypto:1.1.0-alpha06`
   - Android Keystore 시스템과 연동된 `EncryptedSharedPreferences`로 NAS 접속 계정/비밀번호 하드웨어 기반 암호화.

### 4.4 이미지 및 UI
1. **Coil**: `io.coil-kt:coil:2.6.0`
   - 경량 Kotlin 기반 이미지 로더. 오디오 파일 내장 앨범아트 비트맵 디코딩 및 로컬 디스크/메모리 캐싱 지원.
2. **AndroidX Media**: `androidx.media:media:1.7.0`
   - 시스템 잠금화면, 알림, 블루투스 미디어 버튼 제어를 위한 `MediaSessionCompat` 및 `NotificationCompat.MediaStyle`.

---

## 5. 데이터 흐름 및 핵심 메커니즘 (Data Flow & Core Mechanisms)

### 5.1 네트워크 소스 연결 및 듀얼 호스트 Fallback
SLplayer의 검증된 `NetworkConnection.tryServer` 알고리즘을 그대로 적용한다.

```
[서버 요청 (탐색/스트리밍)]
          │
          ▼
┌─────────────────────────┐
│ 내부 호스트 존재 확인?    ├───── 아니오 ────► [외부 호스트 시도 (15초)]
└─────────┬───────────────┘
          │ 예
          ▼
┌─────────────────────────┐
│ 최근 실패 이력 (2분 이내)? ├───── 예 ──────► [외부 호스트 우선 시도]
└─────────┬───────────────┘
          │ 아니오 (정상)
          ▼
┌─────────────────────────────────┐
│ 내부 호스트 연결 시도 (2초 타임아웃) │
└─────────┬───────────────────────┘
          ├── 성공 ──► [LAN 초고속 연결 수립 (실패 캐시 제거)]
          └── 실패 ──► [2분 백오프 기록] ──► [외부 호스트 전환 시도 (15초)]
```

### 5.2 ZIP 아카이브 가상 파일시스템 (Zero-Extract Streaming)

전체 다운로드나 로컬 압축 해제 없이 음악을 재생하기 위해 ZIP 사양(PKWARE APPNOTE)을 활용한 가상 스트리밍 구조를 설계한다.

```
+─────────────────────────────────────────────────────────────────────────────+
|                         ZIP 파일 내부 레이아웃 구조                          |
+─────────────────────────────────────────────────────────────────────────────+
| Local File Header 1 | Audio Data 1 (Stored / Deflated)                      |
| Local File Header 2 | Audio Data 2 (Stored / Deflated)                      |
| ...                                                                         |
| Central Directory Record 1 (파일명, 압축방식, 비압축크기, Local Header 오프셋)  |
| Central Directory Record 2 ...                                              |
| End of Central Directory (EOCD: Central Directory 시작 오프셋 및 총 크기)      |
+─────────────────────────────────────────────────────────────────────────────+
```

1. **Central Directory 원격 파싱 (탐색 단계)**:
   - 파일의 마지막 64KB(코멘트 포함 최대 크기)만 SMB/FTP Range 또는 로컬 `RandomAccessFile`로 읽어 EOCD를 찾는다.
   - Central Directory의 시작 오프셋을 확인한 후 해당 섹션만 읽어와 내부 파일/폴더 트리(`ZipVirtualDirectory`)를 메모리에 구축한다.
   - **효과**: 수 기가바이트 ZIP 파일도 0.2초 이내에 일반 폴더처럼 즉각적으로 열린다.
2. **무압축 (Stored, Method 0) 스트리밍**:
   - 데이터가 원본 그대로 연속된 바이트로 존재한다.
   - 실제 오디오 데이터의 시작 위치 = `LocalHeaderOffset + 30 + FileNameLength + ExtraFieldLength`.
   - LocalStreamServer는 플레이어가 요청한 `Range: bytes=start-end`를 `(실제 시작 오프셋 + start)`로 변환하여 SMB/FTP/로컬에서 해당 바이트 구간을 즉시 전달한다.
   - **효과**: 디스크 쓰기 0바이트, 압축 해제 연산 0%, 완벽한 무지연 Seek(탐색) 지원.
3. **압축 (Deflated, Method 8) 스트리밍**:
   - Deflate는 임의의 바이트 위치에서 직접 역압축을 시작할 수 없다(이전 32KB 슬라이딩 윈도우 필요).
   - 음악 파일은 일반적으로 3MB~30MB 크기이므로, 사용자가 재생을 시작하면 백그라운드 코루틴이 해당 트랙 엔트리를 읽어 `InflaterInputStream`으로 풀면서 앱 캐시(`cacheDir/zip_cache/<hash>.tmp`)에 기록한다.
   - 동시에 LocalStreamServer는 압축이 풀려 기록되고 있는 로컬 파이프/임시 파일로부터 HTTP 206 Range 응답을 시작한다(Tee Streaming).
   - **효과**: 전체 ZIP을 풀지 않고 해당 1곡만 스트림 디컴프레션하여 수백 밀리초 내에 첫 소절이 재생되며, 이후 구간 탐색(Seek)도 완벽하게 지원한다. 캐시는 LRU(최대 100MB)로 자동 정리된다.

### 5.3 LocalStreamServer 루프백 프록시 파이프라인
모든 오디오 소스는 로컬 루프백 HTTP 서버(`127.0.0.1:<random_port>`)를 통해 LibVLC로 공급된다.

```
[LibVLC Player]
       │
       ▼ HTTP GET http://127.0.0.1:PORT/stream?token=UUID&serverId=1&path=...
       │ Header: Range: bytes=1048576-
       ▼
[LocalStreamServer & StreamRequestHandler]
       │ 1. UUID 보안 토큰 검증 (타 앱 접근 차단)
       │ 2. Range 헤더 파싱 (start=1048576)
       │ 3. HttpStreamResource 오픈 (Local / SMB / FTP / ZIP)
       ▼
[HttpStreamResource.openStream(1048576)]
       │
       ├── Local  : RandomAccessFile.seek(1048576)
       ├── SMB    : DiskShare.openFile() -> InputStream.skip(1048576)
       ├── FTP    : FTPClient.setRestartOffset(1048576)
       └── ZIP    : Stored 오프셋 시크 or Deflate 캐시 파일 시크
       ▼
[HTTP/1.1 206 Partial Content 스트림 응답]
```

### 5.4 가사(Lyrics) 추출, 인코딩 판별 및 동기화 파이프라인

```
[음원 재생 시작]
       │
       ├──► [1순위: Sibling .lrc 파일 탐색] (로컬/NAS/ZIP 동일 경로 내 동명 .lrc)
       └──► [2순위: 오디오 내장 태그 추출] (ID3v2 USLT/SYLT, Vorbis, MP4 ©lyr)
                      │
                      ▼ (Raw 바이트 획득)
┌──────────────────────────────────────────────────────────────┐
│ TextDecoding.decode(bytes)                                   │
│  - BOM 검사: UTF-8 BOM, UTF-16LE, UTF-16BE                   │
│  - BOM 없는 UTF-16 NUL 패턴 분석                             │
│  - Strict UTF-8 유효성 검사 (깨진 문자열 여부 판별)              │
│  - 검증 실패 시: 한국어 CP949 / EUC-KR 디코더로 Fallback       │
└─────────────────────────────┬────────────────────────────────┘
                              │
                              ▼ UTF-8 문자열 변환 완료
┌──────────────────────────────────────────────────────────────┐
│ LrcParser.parse(text)                                        │
│  - [mm:ss.xx] / [mm:ss.xxx] 타임스탬프 추출                   │
│  - 1개 라인 다중 타임스탬프 복제 처리                          │
│  - [offset:+/-ms] 오프셋 보정                                │
│  - List<LyricLine> 시간순 정렬 (Binary Search 준비)           │
└─────────────────────────────┬────────────────────────────────┘
                              │
                              ▼
┌──────────────────────────────────────────────────────────────┐
│ LyricsSynchronizer & LyricsView (노래방 싱크 뷰)              │
│  - LibVLC TimeChanged 이벤트(또는 30ms 코루틴) 수신            │
│  - 이진 탐색으로 현재 재생시간에 해당하는 LyricLine 인덱스 식별 │
│  - 활성 라인: 글자 크기 확대(1.15x), 볼드, 테마 강조 색상 적용  │
│  - 비활성 라인: 반투명(Alpha 0.5) 처리                        │
│  - SmoothScroll: 활성 라인을 화면 세로 중앙으로 자동 스크롤    │
│  - 인터랙션: 가사 줄 터치 또는 D-pad 클릭 시 해당 시간으로 시크 │
└──────────────────────────────────────────────────────────────┘
```

---

## 6. 화면 및 UI/UX 구성 (Phone & Android TV)

### 6.1 디자인 기조 (nPlayer 스타일)
- **테마**: 깊은 다크 테마(Background `#0E1014`, Surface `#15181D`, Container `#1C2026`).
- **아이콘**: 깔끔한 단색 화이트 라인 벡터 아이콘 (`ic_play`, `ic_pause`, `ic_folder`, `ic_zip`, `ic_music`, `ic_lyrics`, `ic_server` 등).
- **시각적 강조**: 포커스/선택 상태에만 부드러운 블루 액센트(`#8AB4F8`) 적용.

### 6.2 화면별 구성
1. **서버 목록 화면 (`ServerListActivity`)**:
   - 상단 앱바: `SLmusic` 로고, 실시간 접속 로그 뷰어 버튼, 환경설정 버튼.
   - 메인 콘텐츠:
     - "폰 내부 저장소" 카드 (음악 전용 폴더 및 다운로드 폴더 바로가기).
     - "NAS 서버 목록" (SMB/FTP 칩 배지, 서버 이름, 내부/외부 IP, 포트).
   - 하단 FAB: 신규 서버 등록 버튼 (+).
2. **파일 탐색기 화면 (`FileBrowserActivity`)**:
   - 상단 헤더: 수평 스크롤 브레드크럼(Breadcrumb) 경로 내비게이션, 정렬 옵션(이름/날짜/크기), '폴더 전체 재생' 버튼.
   - 리스트 뷰:
     - 폴더: 노란색 폴더 아이콘, 하위 항목 수.
     - ZIP 파일: 압축 아이콘 및 `ZIP` 전용 배지. 클릭 시 일반 폴더처럼 즉각 진입.
     - 음악 파일: 포맷 배지(FLAC/MP3/DSD 등), 파일 크기, 사이드카 가사 유무 표시.
   - 하단 미니 플레이어:
     - 현재 곡 앨범아트 썸네일, 제목/아티스트, 재생/일시정지 버튼, 다음곡 버튼.
     - 탭 시 전체화면 플레이어로 부드럽게 확장 전환.
3. **오디오 플레이어 화면 (`PlayerActivity`)**:
   - **모바일 폰 레이아웃 (세로)**:
     - 상단: 뒤로가기(플레이어 닫기), 곡 정보 메타데이터 배지 (예: `FLAC 96kHz/24bit`, `DSD64 2.8MHz`).
     - 중앙: 대형 고화질 앨범아트 (스와이프 시 가사 뷰로 전환 또는 상하 분할).
     - 노래방 가사 뷰: 현재 재생 라인 중앙 확대 하이라이트. 줄 탭 시 시크.
     - 컨트롤 영역: 시간 표시, 정밀 시크바, 셔플/이전곡/재생-정지/다음곡/반복(전체/한곡/해제) 토글.
     - 하단 바: 현재 재생 큐(대기열) 바텀시트 열기 버튼.
   - **NVIDIA SHIELD TV Pro 2019 레이아웃 (가로 16:9 10-foot UI)**:
     - 좌측 (45%): 대형 앨범아트, 트랙 정보(제목, 아티스트, 앨범, 코덱/비트레이트), 프로그레스 바, 리모컨 제어 버튼 그룹.
     - 우측 (55%): 노래방식 싱크 가사 뷰 (전체 7~9줄 노출, 중앙 활성 라인 발광 강조) 및 탭 전환 가능한 재생 큐 목록.
4. **접속 로그 뷰어 (`LogViewerActivity`)**:
   - SLplayer의 `LogViewerActivity`를 계승.
   - 연결 시도, 내부/외부 IP 전환 내역, ZIP 파싱 시간, HTTP 206 스트리밍 바이트, 인코딩 판별 결과 실시간 출력.
   - 자격증명(PASS, 비밀번호) 자동 마스킹, 텍스트 복사, 파일 공유, 로그 초기화 기능.

### 6.3 NVIDIA SHIELD TV Pro 2019 완벽 대응 (Leanback & D-pad)
- **Leanback Launcher**: 배너 리소스(`res/drawable-xhdpi/banner.png`, 320x180) 및 `android.intent.category.LEANBACK_LAUNCHER` 선언. 터치스크린 미지원 기기 매니페스트 예외 처리(`hardware.touchscreen=false`).
- **D-pad 내비게이션 완벽 지원**:
  - 포커스 시각 피드백: 포커스된 항목에 화이트 테두리(`focus_stroke.xml`) 및 1.04x 미세 확대 애니메이션 적용.
  - 방향키 매핑: 리스트 간 상하 이동, 미니 플레이어와 본문 간 상하 포커스 점프, 가사 줄 간 상하 선택 및 OK(Center) 키로 해당 시간 시크.
  - 리모컨 하드웨어 미디어 키 지원: `KEYCODE_MEDIA_PLAY`, `KEYCODE_MEDIA_PAUSE`, `KEYCODE_MEDIA_NEXT`, `KEYCODE_MEDIA_PREVIOUS`, `KEYCODE_MEDIA_FAST_FORWARD`, `KEYCODE_MEDIA_REWIND` 글로벌 수신.

---

## 7. 단계별 구현 계획 (Phased Implementation Plan)

### Phase 1: 프로젝트 셋업 및 기본 인프라 구축
- **내용**:
  - 프로젝트 Gradle 초기화 (Kotlin DSL, Java 17, ViewBinding, Desugaring).
  - SLplayer 핵심 컴포넌트 이식: `AppLog`, `TextDecoding`, `CredentialManager`, `NetworkConnection`(듀얼 호스트 Fallback), `ConnectionTester`.
  - Room DB 구축: `ServerEntity`, `ServerDao`, `AppDatabase`.
  - 기본 UI: `ServerListActivity`, `ServerEditDialog`, `LogViewerActivity`.
- **완료 기준 (DoD)**:
  - 앱 실행 후 로컬 저장소 및 SMB/FTP 서버 등록 가능.
  - 서버 접속 테스트 다이얼로그에서 내부/외부 IP 정상 판별 및 로그 뷰어에 성공 기록.
- **검증/테스트**:
  - `NetworkConnectionTest` 단위 테스트 수행.
  - 실제 LAN 환경 SMB/FTP 연결 테스트.

### Phase 2: 스토리지 브라우저 및 ZIP 가상 파일시스템 구현
- **내용**:
  - `FileBrowserActivity`, `FileAdapter`, 브레드크럼 구현.
  - 폰 내부 저장소 브라우징 (MediaStore / SAF 연동).
  - `ZipArchiveParser` 구현: EOCD 검색 및 Central Directory 원격 Range 파싱.
  - ZIP 파일을 가상 디렉토리로 브라우저에 매핑하여 파일 목록 노출.
- **완료 기준 (DoD)**:
  - 로컬 및 SMB/FTP 상의 일반 폴더 브라우징 성공.
  - 대용량(1GB+) ZIP 파일을 탭했을 때 다운로드 없이 0.5초 이내에 내부 폴더/파일 목록이 탐색기에 표시.
- **검증/테스트**:
  - 무압축(Stored) ZIP 및 Deflated ZIP 파싱 단위 테스트.
  - 한글 파일명이 포함된 ZIP의 UTF-8 및 CP949 인코딩 목록 표시 테스트.

### Phase 3: 스트리밍 프록시 및 LibVLC 오디오 재생 엔진 구현
- **내용**:
  - `LocalStreamServer` & `StreamRequestHandler` 구현 (HTTP 1.1 206 Partial Content).
  - ZIP Stored 엔트리 Direct Range 읽기 핸들러 구현.
  - ZIP Deflated 엔트리 온디맨드 스트리밍 캐시(Tee Stream) 구현.
  - `VlcAudioPlayerEngine` 구현 (LibVLC 3.6.4 통합).
  - `MusicPlaybackService` (Foreground Service), `MediaSessionCompat`, 노티피케이션 연동.
- **완료 기준 (DoD)**:
  - 로컬/SMB/FTP 및 ZIP 내부의 MP3, FLAC, WAV, APE, WMA, DSD 음원 재생 성공.
  - 시크바를 통한 임의 구간 탐색(Seek) 시 버퍼링 없이 즉시 재생 재개.
  - 앱을 백그라운드로 내리거나 화면을 꺼도 끊김 없이 연속 재생.
- **검증/테스트**:
  - 포맷별 음원(MP3, FLAC 24bit, ALAC, APE, WMA, DSD64 DSF/DFF) 재생 무결성 테스트.
  - 잠금화면 알림 컨트롤 및 블루투스 이어폰 재생/일시정지/다음곡 미디어 키 테스트.

### Phase 4: 가사(Lyrics) 엔진 및 노래방 싱크 뷰 구현
- **내용**:
  - 내장 태그 파서(ID3v2 USLT/SYLT, Vorbis, MP4) 구현.
  - Sibling `.lrc` 사이드카 파일 탐색 및 `LrcParser` 구현.
  - `TextDecoding`을 통한 가사 파일 인코딩(BOM, UTF-8, CP949) 자동 처리.
  - `LyricsSynchronizer` 및 `LyricsView` (노래방 싱크 뷰) 구현.
- **완료 기준 (DoD)**:
  - 음원 재생 시간에 맞춰 현재 가사 라인이 실시간으로 강조되고 화면 중앙으로 부드럽게 스크롤.
  - 특정 가사 줄을 터치하거나 TV 리모컨으로 선택 후 클릭 시 해당 시각으로 오디오 즉시 시크.
  - EUC-KR 및 UTF-8 인코딩의 한국어 가사가 깨짐 없이 표시.
- **검증/테스트**:
  - 싱크 LRC 파싱 및 다중 타임스탬프 처리 단위 테스트.
  - 논싱크(일반 텍스트) 가사 폴백 표시 테스트.

### Phase 5: UI 완성, 큐 관리 및 NVIDIA SHIELD TV Pro (Leanback/D-pad) 튜닝
- **내용**:
  - nPlayer 감성의 미니 플레이어 및 전체 플레이어 UI 다듬기.
  - 재생 큐 관리자(`PlaybackQueueManager`): 셔플(Shuffle), 반복(Repeat All/One/Off), 재생 목록 편집.
  - Android TV 최적화: `FocusHelper`를 통한 모든 뷰의 D-pad 포커스 시각화, 리모컨 방향키 순서 정렬.
  - TV Leanback 런처 배너 리소스 등록 및 16:9 분할 화면 레이아웃 적용.
- **완료 기준 (DoD)**:
  - 폰에서 부드러운 터치 인터랙션 및 화면 전환 완성.
  - NVIDIA SHIELD TV Pro에서 마우스/터치 없이 순수 리모컨 D-pad 및 뒤로가기 버튼만으로 모든 기능(서버 선택, 파일 탐색, ZIP 탐색, 재생, 시크, 가사 선택, 큐 조작) 제어 가능.
- **검증/테스트**:
  - Android TV 에뮬레이터 및 SHIELD TV 실기기 D-pad 내비게이션 테스트 (포커스 갇힘/유실 점검).

### Phase 6: 빌드 자동화, 안정화 및 APK 패키징
- **내용**:
  - ProGuard/R8 룰 점검 (LibVLC, Room, smbj 리플렉션 보호).
  - `app/build.gradle.kts`에 ABI split 및 `copyDebugApk` 태스크 등록.
  - 버전 번호 반영 및 Universal / arm64 / armv7 APK 생성 파이프라인 가동.
- **완료 기준 (DoD)**:
  - `./gradlew assembleDebug` 빌드 성공.
  - `프로젝트 루트(`SLmusic/`)`에 `SLmusic-<ver>-arm64.apk`, `SLmusic-<ver>-armv7.apk`, `SLmusic-<ver>.apk` 복사 완료.
- **검증/테스트**:
  - 실제 생성된 APK를 폰 및 SHIELD TV Pro에 설치(`adb install`)하여 정상 구동 확인.

---

## 8. 위험 요소와 대응 방안 (Risks & Mitigations)

| 위험 요소 | 기술적 원인 | 대응 및 완화 방안 |
| :--- | :--- | :--- |
| **대용량 ZIP 파싱 시 메모리/네트워크 과부하** | 전체 ZIP 파일을 다운로드하여 파싱하려고 시도할 경우 발생 | Central Directory가 위치한 파일 끝부분(EOCD 영역)만 HTTP Range로 역방향 읽기 수행. 전송 바이트를 수십 KB로 제한하여 0.2초 내 파싱 완료. |
| **Deflate 압축 엔트리의 Seek 지연** | 블록 압축 특성상 임의 바이트 오프셋 직접 읽기 불가 | 곡 단위 온디맨드 스트리밍 캐시(Tee Stream Pipe) 적용. 재생 시작과 동시에 임시 버퍼를 채워 수백 ms 내 재생 시작 및 완벽한 Range Seek 지원 (LRU 100MB 한도 자동 관리). |
| **고음질 포맷 (DSD, APE, WMA) 디코딩 호환성** | Android 기본 프레임워크 AudioTrack의 포맷 미지원 | C/C++ 네이티브 코덱과 DSD-to-PCM 변환 엔진이 기본 내장된 LibVLC (3.6.4) 사용으로 NDK 컴파일 부담 없이 100% 호환성 확보. |
| **네트워크 전환 및 절전 모드 시 재생 끊김** | 화면 꺼짐 시 OS의 Wi-Fi 절전 진입 및 네트워크 소켓 차단 | `MusicPlaybackService`에서 `WifiLock` 및 `PartialWakeLock`을 유지하고, 소켓 끊김 발생 시 `NetworkConnection` 듀얼 호스트 Fallback 및 재생 위치 자동 복구(Resume) 수행. |
| **Android TV 리모컨 포커스 유실 (Focus Lost)** | 다이얼로그 종료, 목록 갱신 시 포커스가 배경으로 유실 | 리사이클러뷰 갱신 시 마지막 포커스 위치 복원, XML에 명시적 `nextFocusDown/Up/Left/Right` 설정, 키 이벤트 가로채기(onKeyDown)를 통한 예외 처리. |
| **가사 인코딩 깨짐 (한글 외계어)** | 국내 음원의 CP949/EUC-KR 태그 및 LRC 파일 혼재 | `TextDecoding`의 4단계 엄격 검증(BOM -> UTF-16 패턴 -> Strict UTF-8 검증 -> CP949/EUC-KR Fallback)을 적용하여 100% 한글 보장. |

---

## 9. 빌드 및 배포 규칙 (Build & Packaging Automation)

### 9.1 버전 및 ABI 분할 설정
- **버전 규칙**:
  - `versionCode = 1`
  - `versionName = "1.0.0"`
- **ABI 분할 (`splits`)**:
  - `arm64-v8a`: NVIDIA SHIELD TV Pro 2019 및 최신 64비트 스마트폰용.
  - `armeabi-v7a`: 32비트 레거시 기기용.
  - `universal`: 모든 아키텍처 바이너리 포함.

### 9.2 Gradle 자동 복사 태스크 설계
`app/build.gradle.kts` 내에 `assembleDebug` 완료 시 자동으로 지정된 출력 디렉토리(`프로젝트 루트(`SLmusic/`)`)로 정규화된 이름으로 복사하는 태스크를 배치한다.

```kotlin
// app/build.gradle.kts 빌드 스크립트 규격
val apkCopies = mapOf(
    "app-universal-debug.apk" to "SLmusic-${android.defaultConfig.versionName}.apk",
    "app-arm64-v8a-debug.apk" to "SLmusic-${android.defaultConfig.versionName}-arm64.apk",
    "app-armeabi-v7a-debug.apk" to "SLmusic-${android.defaultConfig.versionName}-armv7.apk"
)

val copyDebugApk by tasks.registering {
    onlyIf {
        val assemble = tasks.named("assembleDebug").get()
        assemble.state.failure == null && assemble.state.executed
    }
    doLast {
        val outDir = layout.buildDirectory.dir("outputs/apk/debug").get().asFile
        apkCopies.forEach { (source, target) ->
            val apk = outDir.resolve(source)
            if (apk.isFile) {
                copy {
                    from(apk)
                    into(rootProject.layout.projectDirectory)
                    rename { target }
                }
            }
        }
    }
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
    finalizedBy(copyDebugApk)
}
```

### 9.3 최종 빌드 산출물 목록 (`프로젝트 루트(`SLmusic/`)`)
1. `SLmusic-1.0.0-arm64.apk` (SHIELD TV Pro 2019 및 현대 폰용 최적화 빌드)
2. `SLmusic-1.0.0-armv7.apk` (구형 32비트 기기용 빌드)
3. `SLmusic-1.0.0.apk` (통합 유니버설 빌드)

---

## 추가(19:31) WebDAV 소스 (필수)
- 소스 종류: 로컬 / SMB / FTP / WebDAV. WebDAV는 HTTPS, 시놀로지 기본 포트 5006, 내부/외부 주소 자동 fallback.
- 인증서: Let's Encrypt 정상 검증, 자체서명은 사용자 확인 후 해당 서버만 신뢰.
- 탐색은 PROPFIND, 재생/시크·ZIP 내부 항목 읽기는 HTTP Range 요청. 접속 테스트와 접속 로그 뷰어에 기록.
DONE
