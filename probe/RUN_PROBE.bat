@echo off
rem Double-click this file while the PC is joined to the drone WiFi.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0drone_probe.ps1"
echo.
pause
