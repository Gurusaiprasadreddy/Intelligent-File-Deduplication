@echo off
rem build.cmd        compile and create target\dedup.jar
rem build.cmd test   the same, after running the tests
rem The Maven wrapper (mvnw.cmd) downloads Maven and the libraries the first time.
setlocal
cd /d "%~dp0"
call "%~dp0find-java.cmd" || exit /b 1
for %%P in ("%JAVA_BIN%\..") do set "JAVA_HOME=%%~fP"
if exist target\dedup.jar del target\dedup.jar 2>nul
if exist target\dedup.jar (
  echo target\dedup.jar is in use. Close the app or stop the dashboard, then build again. 1>&2
  exit /b 1
)
rem The wrapper needs Windows PowerShell, which is not on every PATH.
set "PATH=%PATH%;%SystemRoot%\System32\WindowsPowerShell\v1.0"
set "SKIP=-DskipTests"
if /i "%~1"=="test" set "SKIP="
call "%~dp0mvnw.cmd" -B -ntp -q package %SKIP% || exit /b 1
echo Built target\dedup.jar
if /i "%~1"=="test" echo All tests passed
exit /b 0
