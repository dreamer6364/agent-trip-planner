@echo off
chcp 65001 >nul 2>&1
title TripForge - Launcher
cd /d "%~dp0"

echo.
echo  ============================================
echo    TripForge launcher (Windows)
echo  ============================================
echo    run.bat                       start all services (auto-build if jar missing)
echo    run.bat -BuildFrontend -Build rebuild frontend + backend, then start
echo    run.bat -Action status        show status of the 6 services
echo    run.bat -Action stop          stop this project's services
echo    run.bat -Action restart       restart everything
echo    run.bat -Action logs -Service plan-service    tail service log
echo  --------------------------------------------
echo    Frontend : http://localhost:8086
echo    Demo user: admin@tripplanner.com / Admin@123456
echo  ============================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-all.ps1" %*
set "RC=%ERRORLEVEL%"

echo.
pause
exit /b %RC%
