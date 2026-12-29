@echo off
setlocal
call "%~dp0find-java.cmd" || exit /b 1
if not exist "%~dp0target\dedup.jar" call "%~dp0build.cmd" || exit /b 1
"%JAVA_BIN%\java" -jar "%~dp0target\dedup.jar" %*
exit /b %errorlevel%
