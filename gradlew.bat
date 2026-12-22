@echo off
rem WA Bridge Gradle bootstrap (Windows). Downloads pinned Gradle 8.9 once.
set GRADLE_VERSION=8.9
set DIST_HOME=%USERPROFILE%\.gradle\wrapper\dists\gradle-%GRADLE_VERSION%-bin\wa-bridge
set GRADLE_BIN=%DIST_HOME%\gradle-%GRADLE_VERSION%\bin\gradle.bat
if not exist "%GRADLE_BIN%" (
  mkdir "%DIST_HOME%" 2>nul
  curl -fL --retry 3 -o "%DIST_HOME%\gradle.zip" "https://services.gradle.org/distributions/gradle-%GRADLE_VERSION%-bin.zip" || exit /b 1
  tar -xf "%DIST_HOME%\gradle.zip" -C "%DIST_HOME%" || exit /b 1
)
"%GRADLE_BIN%" %*
