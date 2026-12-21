@echo off
cd /d "%~dp0"
setlocal

:: Gradle wrapper for WhatsApp Bridge Android app
:: Determines the Gradle distribution to use if not already downloaded.

:: Try to find Gradle in common locations
set GRADLE_USER_HOME=%USERPROFILE%\.gradle

:: Find gradle jar
if exist "%GRADLE_USER_HOME%\wrapper\dists\gradle-8.4-bin\2" (
    set GRADLE_JAR="%GRADLE_USER_HOME%\wrapper\dists\gradle-8.4-bin\2\gradle-8.4.jar"
) else (
    set GRADLE_JAR="%GRADLE_USER_HOME%\wrapper\dists\gradle-8.4-bin\gradle-8.4.jar"
)

if exist "%GRADLE_JAR%" (
    call :run_gradle %1 %2 %3 %4 %5
) else (
    echo.
    echo Error: Gradle wrapper jar not found.
    echo Please run "gradle wrapper" once to set up, or download Gradle.
    echo.
    exit /b 1
)

:run_gradle
:: Execute Gradle
"%JAVA_HOME%\bin\java" -jar "%GRADLE_JAR%" "%~dp0gradle.war" %*
exit /b 0