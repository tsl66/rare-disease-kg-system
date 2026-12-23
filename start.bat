@echo off
setlocal
cd /d "%~dp0"
if not exist out mkdir out
javac -encoding UTF-8 -d out src\main\java\com\rarekg\*.java
if errorlevel 1 (
  echo Compilation failed. Please check JDK 12+ installation.
  pause
  exit /b 1
)
echo.
echo Starting Java backend... Open http://127.0.0.1:8080/
java -cp out com.rarekg.App
pause
