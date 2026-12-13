@echo off
rem ModelFlow launcher for Windows. Double-click this file, or run it from a terminal.
setlocal
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0ModelFlow.ps1" %*
if errorlevel 1 (
  echo.
  pause
)
endlocal
