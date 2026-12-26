@echo off
powershell -ExecutionPolicy Bypass -File "%~dp0stop-tray.ps1" %*
