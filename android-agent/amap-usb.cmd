@echo off
setlocal
chcp 65001 >nul
title SeventAgent - USB
set "PYTHONUTF8=1"
if not exist "%~dp0..\android-agent\usb-amap.py" goto missing
if not exist "D:\Anaconda\python.exe" goto portable
"D:\Anaconda\python.exe" -B "%~dp0..\android-agent\usb-amap.py" --install --menu
goto done
:portable
python.exe -B "%~dp0..\android-agent\usb-amap.py" --install --menu
goto done
:missing
echo Run from the original SeventAgent folder. Missing android-agent\usb-amap.py.
pause
exit /b 1
:done
set "RESULT=%ERRORLEVEL%"
echo.
pause
exit /b %RESULT%
