@echo off
rem build.cmd        compile and create build\dedup.jar
rem build.cmd test   the same, then run the tests
setlocal
cd /d "%~dp0"
call "%~dp0find-java.cmd" || exit /b 1
if exist build rmdir /s /q build 2>nul
if exist build\dedup.jar (
  echo build\dedup.jar is in use. Stop the running dashboard with Ctrl+C, then build again. 1>&2
  exit /b 1
)
"%JAVA_BIN%\javac" --release 21 -Xlint:all -encoding UTF-8 -d build\classes src\main\java\dedup\*.java || exit /b 1
"%JAVA_BIN%\jar" --create --file build\dedup.jar --main-class dedup.Main -C build\classes . -C src\main\resources . || exit /b 1
echo Built build\dedup.jar
if /i not "%~1"=="test" exit /b 0
"%JAVA_BIN%\javac" --release 21 -Xlint:all -encoding UTF-8 -cp build\classes -d build\test-classes src\test\java\dedup\*.java || exit /b 1
"%JAVA_BIN%\java" -cp build\dedup.jar;build\test-classes dedup.DedupTest
exit /b %errorlevel%
