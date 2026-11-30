@echo off
setlocal enableextensions
cd /d "%~dp0"

rem Builds both graphical and command-line Lucs distributions.
rem Executes dist-gui.bat followed by dist-cmd.bat.

echo === Building graphical distribution (dist-gui.bat) ===
call "%~dp0dist-gui.bat"
if errorlevel 1 (echo ERROR: dist-gui.bat failed.& exit /b 1)

echo.
echo === Building command-line distribution (dist-cmd.bat) ===
call "%~dp0dist-cmd.bat"
if errorlevel 1 (echo ERROR: dist-cmd.bat failed.& exit /b 1)

echo.
echo All distributions created successfully.
endlocal
