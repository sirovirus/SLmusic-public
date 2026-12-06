#!/usr/bin/env bash
# 2026-11-15: SLmusic Windows x64 배포 ZIP 작성 (SLplayer/desktop/packaging 스크립트를 이름만 바꿔 옮김)
set -euo pipefail
export LC_ALL=C

SCRIPT_DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
PROJECT_DIR=${PROJECT_DIR:-$(cd -- "$SCRIPT_DIR/../.." && pwd)}
WORK_ROOT=${WORK_ROOT:-$PROJECT_DIR/build/windows_zip}
CACHE_DIR="$WORK_ROOT/downloads"
RESULT_DIR=${RESULT_DIR:-$PROJECT_DIR/build/release}
VLC_VER=${VLC_VER:-3.0.24}  # 2026-11-15 시클: 최신 3.0.x(2026-09 공개)
SKIP_BUILD=false
WORK_DIR=
OUTPUT_TMP_DIR=

die() { printf '오류: %s\n' "$*" >&2; exit 1; }
cleanup() {
    [[ -z "$WORK_DIR" ]] || rm -rf -- "$WORK_DIR"
    [[ -z "$OUTPUT_TMP_DIR" ]] || rm -rf -- "$OUTPUT_TMP_DIR"
    return 0
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

while (($#)); do
    case "$1" in
        --skip-build) SKIP_BUILD=true; shift ;;
        --vlc-ver)
            (($# >= 2)) || die '--vlc-ver 뒤에 버전이 필요합니다.'
            VLC_VER=$2
            shift 2
            ;;
        -h|--help)
            printf '사용법: %s [--skip-build] [--vlc-ver 3.0.24]\n' "$0"
            exit 0
            ;;
        *) die "알 수 없는 옵션: $1" ;;
    esac
done
[[ "$VLC_VER" =~ ^3\.0\.[0-9]+$ ]] || die 'VLC 버전은 3.0.x 형식이어야 합니다.'

for tool in curl unzip sha256sum mktemp cp mv rm mkdir tail tr date du stat; do
    command -v "$tool" >/dev/null 2>&1 || die "필수 명령 없음: $tool"
done
# 2026-11-15 시클: zip이 없는 서버는 python3 zipfile(Deflate)로 압축한다.
command -v zip >/dev/null 2>&1 || command -v python3 >/dev/null 2>&1 || die 'zip 또는 python3가 필요합니다.'
if command -v jq >/dev/null 2>&1; then
    JSON_TOOL=jq
elif command -v python3 >/dev/null 2>&1; then
    JSON_TOOL=python3
else
    die 'jq 또는 python3가 필요합니다.'
fi
for template in SLmusic.cmd SLmusic-console.cmd README.txt; do
    [[ -f "$SCRIPT_DIR/$template" ]] || die "템플릿 없음: $template"
done
[[ -x "$PROJECT_DIR/gradlew" ]] || die '실행 가능한 gradlew가 없습니다.'
mkdir -p -- "$CACHE_DIR" "$RESULT_DIR"
WORK_DIR=$(mktemp -d "$WORK_ROOT/package.XXXXXXXX")

# 마지막 출력 줄만 버전으로 사용
if "$SKIP_BUILD"; then
    (cd "$PROJECT_DIR" && ./gradlew -p desktop -q printVersion) >"$WORK_DIR/build.log"
else
    (cd "$PROJECT_DIR" && ./gradlew -p desktop -q installDist printVersion) >"$WORK_DIR/build.log"
fi
VERSION=$(tail -n 1 "$WORK_DIR/build.log" | tr -d '\r')
[[ "$VERSION" =~ ^[[:alnum:]][[:alnum:].+_-]*$ ]] || die 'printVersion 마지막 줄의 버전이 잘못되었습니다.'
FINAL_ZIP="$RESULT_DIR/$(TZ=Asia/Seoul date +%Y%m%d)_SLmusic-win64-$VERSION.zip"
[[ ! -e "$FINAL_ZIP" && ! -L "$FINAL_ZIP" ]] || die "산출물이 이미 있습니다: $FINAL_ZIP"
shopt -s nullglob
JARS=("$PROJECT_DIR"/desktop/build/install/slmusic-desktop/lib/*.jar)
((${#JARS[@]} > 0)) || die 'installDist의 lib/*.jar가 없습니다.'

fetch() {
    curl -fL --retry 3 --connect-timeout 30 --proto '=https' --proto-redir '=https' \
        --output "$2" "$1"
}
verify_sha256() {
    local actual
    actual=$(sha256sum -- "$1")
    actual=${actual%% *}
    [[ "$actual" == "${2,,}" ]] || die "SHA-256 검증 실패: $1"
}
cached_zip() {
    local url=$1 checksum=$2 destination=$3 temporary
    if [[ -e "$destination" || -L "$destination" ]]; then
        [[ -f "$destination" && ! -L "$destination" ]] || die "잘못된 캐시 파일: $destination"
        verify_sha256 "$destination" "$checksum"
    else
        temporary=$(mktemp "$WORK_DIR/download.XXXXXXXX")
        fetch "$url" "$temporary"
        verify_sha256 "$temporary" "$checksum"
        mv -nT -- "$temporary" "$destination"
        # 동시 실행으로 생긴 캐시도 확인
        verify_sha256 "$destination" "$checksum"
    fi
}

# API 메타데이터는 매번 갱신
fetch 'https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jre&os=windows&vendor=eclipse' \
    "$WORK_DIR/temurin.json"
if [[ "$JSON_TOOL" == jq ]]; then
    jq -er '.[0].binary.package | .link, .checksum' "$WORK_DIR/temurin.json" >"$WORK_DIR/temurin-fields.txt"
else
    python3 -I - "$WORK_DIR/temurin.json" >"$WORK_DIR/temurin-fields.txt" <<'PY'
import json
import sys
with open(sys.argv[1], encoding="utf-8") as source:
    package = json.load(source)[0]["binary"]["package"]
for field in ("link", "checksum"):
    value = package[field]
    if not isinstance(value, str) or "\n" in value or "\r" in value:
        raise ValueError("Invalid Adoptium package field")
    print(value)
PY
fi
mapfile -t TEMURIN_FIELDS <"$WORK_DIR/temurin-fields.txt"
((${#TEMURIN_FIELDS[@]} == 2)) || die 'Temurin 메타데이터 형식 오류'
TEMURIN_URL=${TEMURIN_FIELDS[0]}
TEMURIN_SHA=${TEMURIN_FIELDS[1]}
[[ "$TEMURIN_URL" == https://*.zip ]] || die 'Temurin ZIP 주소가 잘못되었습니다.'
[[ "$TEMURIN_SHA" =~ ^[[:xdigit:]]{64}$ ]] || die 'Temurin SHA-256 형식 오류'
TEMURIN_ZIP="$CACHE_DIR/temurin-jre21-windows-x64-${TEMURIN_SHA,,}.zip"
cached_zip "$TEMURIN_URL" "$TEMURIN_SHA" "$TEMURIN_ZIP"

# 2026-11-15 시클: get.videolan.org는 http 미러로 넘겨 https 전용 받기가 막힌다 → 공식 https 원본 사용
VLC_URL="https://download.videolan.org/pub/videolan/vlc/$VLC_VER/win64/vlc-$VLC_VER-win64.zip"
fetch "$VLC_URL.sha256" "$WORK_DIR/vlc.sha256"
VLC_SHA=
while IFS= read -r line || [[ -n "$line" ]]; do
    if [[ "$line" =~ ([[:xdigit:]]{64}) ]]; then
        [[ -z "$VLC_SHA" ]] || die 'VLC 체크섬 파일에 해시가 여러 개 있습니다.'
        VLC_SHA=${BASH_REMATCH[1]}
    fi
done <"$WORK_DIR/vlc.sha256"
[[ -n "$VLC_SHA" ]] || die 'VLC SHA-256을 찾지 못했습니다.'
VLC_ZIP="$CACHE_DIR/vlc-$VLC_VER-win64.zip"
cached_zip "$VLC_URL" "$VLC_SHA" "$VLC_ZIP"

# 빈 폴더에 해제하고 실행하지 않음
JRE_UNPACK=$(mktemp -d "$WORK_DIR/jre.XXXXXXXX")
VLC_UNPACK=$(mktemp -d "$WORK_DIR/vlc.XXXXXXXX")
unzip -q "$TEMURIN_ZIP" -d "$JRE_UNPACK"
unzip -q "$VLC_ZIP" -d "$VLC_UNPACK"
shopt -s dotglob
JRE_ROOTS=("$JRE_UNPACK"/*)
VLC_ROOTS=("$VLC_UNPACK"/*)
shopt -u dotglob
((${#JRE_ROOTS[@]} == 1)) || die 'Temurin 최상위 폴더가 하나가 아닙니다.'
((${#VLC_ROOTS[@]} == 1)) || die 'VLC 최상위 폴더가 하나가 아닙니다.'
JRE_ROOT=${JRE_ROOTS[0]}
VLC_ROOT=${VLC_ROOTS[0]}
[[ -d "$JRE_ROOT" && ! -L "$JRE_ROOT" ]] || die 'Temurin 최상위 폴더 오류'
[[ -d "$VLC_ROOT" && ! -L "$VLC_ROOT" ]] || die 'VLC 최상위 폴더 오류'
for exe in java.exe javaw.exe; do
    [[ -f "$JRE_ROOT/bin/$exe" ]] || die "Temurin 파일 없음: bin/$exe"
done
for dll in libvlc.dll libvlccore.dll; do
    [[ -f "$VLC_ROOT/$dll" ]] || die "VLC 파일 없음: $dll"
done
[[ -d "$VLC_ROOT/plugins" ]] || die 'VLC plugins 폴더 없음'

STAGE="$WORK_DIR/stage"
APP="$STAGE/SLmusic"
mkdir -p -- "$APP/lib" "$APP/runtime" "$APP/vlc"
cp -- "${JARS[@]}" "$APP/lib/"
cp -R -- "$JRE_ROOT/." "$APP/runtime/"
cp -- "$VLC_ROOT/libvlc.dll" "$VLC_ROOT/libvlccore.dll" "$APP/vlc/"
cp -R -- "$VLC_ROOT/plugins" "$APP/vlc/"
cp -- "$SCRIPT_DIR/README.txt" "$APP/README.txt"

# CMD는 ASCII 검사 후 CRLF로 저장
ASCII_PATTERN='^[ -~]*$'
for template in SLmusic.cmd SLmusic-console.cmd; do
    while IFS= read -r line || [[ -n "$line" ]]; do
        line=${line%$'\r'}
        [[ "$line" =~ $ASCII_PATTERN ]] || die "CMD에 ASCII 외 문자가 있습니다: $template"
        printf '%s\r\n' "$line"
    done <"$SCRIPT_DIR/$template" >"$APP/$template"
done

# 최종 파일과 같은 파일시스템에서 생성
OUTPUT_TMP_DIR=$(mktemp -d "$RESULT_DIR/.slmusic.XXXXXXXX")
TEMP_ZIP="$OUTPUT_TMP_DIR/SLmusic.zip"
if command -v zip >/dev/null 2>&1; then
    (cd "$STAGE" && zip -qr "$TEMP_ZIP" SLmusic)
else
    python3 -I - "$STAGE" "$TEMP_ZIP" <<'PY'
import os
import sys
import zipfile
stage, target = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
    for root, dirs, files in os.walk(os.path.join(stage, "SLmusic")):
        dirs.sort()
        for name in sorted(files):
            path = os.path.join(root, name)
            archive.write(path, os.path.relpath(path, stage))
PY
fi
UNPACKED_BYTES=$(du -sb -- "$APP")
UNPACKED_BYTES=${UNPACKED_BYTES%%$'\t'*}
ZIP_BYTES=$(stat -c '%s' -- "$TEMP_ZIP")
ZIP_SHA=$(sha256sum -- "$TEMP_ZIP")
ZIP_SHA=${ZIP_SHA%% *}
mv -nT -- "$TEMP_ZIP" "$FINAL_ZIP"
[[ ! -e "$TEMP_ZIP" ]] || die "산출물이 이미 있습니다: $FINAL_ZIP"
printf 'ZIP: %s\n크기: %s bytes\nSHA-256: %s\n압축 해제 크기: %s bytes (du -sb)\n' \
    "$FINAL_ZIP" "$ZIP_BYTES" "$ZIP_SHA" "$UNPACKED_BYTES"
