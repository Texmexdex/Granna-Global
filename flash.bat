@echo off
setlocal enabledelayedexpansion
title Granna Button Flasher

echo.
echo  =============================================
echo   Granna Button Flasher - Aitrip ESP32-S3
echo  =============================================
echo.

set SKETCH=%~dp0esp32_firmware\granna_button\granna_button.ino
set DATA_DIR=%~dp0.arduino
set FQBN=esp32:esp32:esp32s3

REM ── Locate arduino-cli ────────────────────────────────────────────────────
REM The previous version hard-coded a path into a sibling project that isn't
REM part of this repo, so it failed for anyone who cloned it on its own.
set ARDUINO_CLI=
where arduino-cli >nul 2>nul && set ARDUINO_CLI=arduino-cli
if "%ARDUINO_CLI%"=="" if exist "%~dp0tools\arduino-cli.exe" set ARDUINO_CLI=%~dp0tools\arduino-cli.exe

if "%ARDUINO_CLI%"=="" (
    echo arduino-cli was not found.
    echo.
    echo Install it with:  winget install ArduinoSA.CLI
    echo or download it to: %~dp0tools\arduino-cli.exe
    echo    https://github.com/arduino/arduino-cli/releases
    echo.
    pause & exit /b 1
)
echo Using: %ARDUINO_CLI%

REM ── ESP32 board support ───────────────────────────────────────────────────
REM This sketch uses BLEDevice/BLEClient from the ESP32 core. It does NOT need
REM the ESP32-BLE-Keyboard library the old script downloaded.
echo Checking ESP32 board support...
"%ARDUINO_CLI%" --config-dir "%DATA_DIR%" core list 2>nul | findstr /i "esp32:esp32" >nul
if errorlevel 1 (
    echo Installing ESP32 board support. This takes a few minutes the first time.
    "%ARDUINO_CLI%" --config-dir "%DATA_DIR%" config init --overwrite >nul 2>nul
    "%ARDUINO_CLI%" --config-dir "%DATA_DIR%" config add board_manager.additional_urls https://raw.githubusercontent.com/espressif/arduino-esp32/gh-pages/package_esp32_index.json
    "%ARDUINO_CLI%" --config-dir "%DATA_DIR%" core update-index
    "%ARDUINO_CLI%" --config-dir "%DATA_DIR%" core install esp32:esp32
    if errorlevel 1 (
        echo ERROR: Could not install ESP32 board support.
        pause & exit /b 1
    )
)

REM ── Auto-detect COM port ──────────────────────────────────────────────────
set COMPORT=
for /f "tokens=1" %%p in ('"%ARDUINO_CLI%" --config-dir "%DATA_DIR%" board list 2^>nul ^| findstr /i "ESP32 CP210 CH340 CH9102 USB"') do (
    if "!COMPORT!"=="" set COMPORT=%%p
)

if "%COMPORT%"=="" (
    echo No board detected automatically.
    "%ARDUINO_CLI%" --config-dir "%DATA_DIR%" board list 2>nul
    set /p COMPORT="Enter COM port (e.g. COM3): "
)
echo Using port: %COMPORT%

REM ── Compile ───────────────────────────────────────────────────────────────
echo.
echo Compiling...
"%ARDUINO_CLI%" --config-dir "%DATA_DIR%" compile --fqbn %FQBN% "%SKETCH%"
if errorlevel 1 (
    echo ERROR: Compilation failed.
    pause & exit /b 1
)

REM ── Upload ────────────────────────────────────────────────────────────────
echo.
echo Flashing to %COMPORT%...
"%ARDUINO_CLI%" --config-dir "%DATA_DIR%" upload --fqbn %FQBN% --port %COMPORT% "%SKETCH%"
if errorlevel 1 (
    echo.
    echo ERROR: Upload failed.
    echo Hold the BOOT button, tap RESET, release BOOT, then run this again.
    pause & exit /b 1
)

echo.
echo  =============================================
echo   Done.
echo.
echo   The LED blinks while it looks for the phone
echo   and goes solid once connected. It double
echo   blinks each time a press is sent.
echo  =============================================
pause
