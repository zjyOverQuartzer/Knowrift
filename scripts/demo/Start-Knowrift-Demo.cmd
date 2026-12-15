@echo off
setlocal
set "KNOWRIFT_DEV_WORKSPACE=%LOCALAPPDATA%\KnowriftDemo\m1-local-fixture"
set "KNOWRIFT_DEV_CHECK_FIXTURE=1"
set "KNOWRIFT_DEV_EVALUATION_FAULTS=1"
set "KNOWRIFT_DEV_ANSWER_FAULTS="
set "KNOWRIFT_DEV_SUMMARY_FAULTS="
if not exist "%~dp0knowrift.exe" goto missing
if not exist "%~dp0knowrift-core.jar" goto missing
if not exist "%~dp0dev-java.txt" goto missing
set /p KNOWRIFT_DEMO_JAVA=<"%~dp0dev-java.txt"
if not exist "%~dp0runtime\bin\java.exe" if not exist "%KNOWRIFT_DEMO_JAVA%" goto missing_java
if not exist "%KNOWRIFT_DEV_WORKSPACE%\" mkdir "%KNOWRIFT_DEV_WORKSPACE%"
if not exist "%KNOWRIFT_DEV_WORKSPACE%\" goto workspace_error
if not exist "%KNOWRIFT_DEV_WORKSPACE%\knowrift.sqlite3" type nul > "%KNOWRIFT_DEV_WORKSPACE%\evaluate-fail-once"
start "" /d "%~dp0" "%~dp0knowrift.exe"
exit /b %errorlevel%

:missing
echo Extract the entire demo ZIP and keep the launcher, EXE, JAR, and dev-java.txt together.
pause
exit /b 1

:missing_java
echo Java 17 was not found. Check dev-java.txt for the full path to your existing java.exe.
pause
exit /b 1

:workspace_error
echo Could not create the isolated demo workspace under LocalAppData.
pause
exit /b 1
