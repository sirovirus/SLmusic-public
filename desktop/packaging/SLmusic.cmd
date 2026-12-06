@echo off
setlocal
set "VLC_PLUGIN_PATH=%~dp0vlc\plugins"
start "" "%~dp0runtime\bin\javaw.exe" -Dslmusic.home="%~dp0." -Djna.library.path="%~dp0vlc" -Dfile.encoding=UTF-8 -Dsun.java2d.d3d=true -Xmx512m -cp "%~dp0lib\*" com.siroloki.slmusic.desktop.MainKt
endlocal
