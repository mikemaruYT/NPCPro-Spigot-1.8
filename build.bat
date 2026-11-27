@echo off
cd /d "%~dp0"
mvn clean package
if errorlevel 1 (echo Build failed.& pause & exit /b 1)
echo Built: target\NPCPro.jar
pause