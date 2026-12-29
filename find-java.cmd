@echo off
rem Sets JAVA_BIN to a JDK: JAVA_HOME first, then PATH, then the usual install folder.
set "JAVA_BIN="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" set "JAVA_BIN=%JAVA_HOME%\bin"
if defined JAVA_BIN exit /b 0
for /f "delims=" %%P in ('where javac 2^>nul') do if not defined JAVA_BIN set "JAVA_BIN=%%~dpP."
if defined JAVA_BIN exit /b 0
for /d %%D in ("%ProgramFiles%\Java\jdk-*") do if exist "%%D\bin\javac.exe" set "JAVA_BIN=%%D\bin"
if defined JAVA_BIN exit /b 0
echo No JDK found. Install JDK 21 or newer, or set JAVA_HOME. 1>&2
exit /b 1
