@REM ---------------------------------------------------------------------------
@REM Maven Wrapper launcher (Windows)
@REM
@REM ISSUE-055: this repository must build on a machine that only has a JDK,
@REM so .mvn/wrapper/maven-wrapper.jar is committed (see the negation rule at
@REM the bottom of .gitignore).
@REM
@REM This script downloads nothing by itself: it boots the Maven Wrapper from
@REM the committed bootstrap jar, and the Wrapper then prepares the Maven
@REM distribution declared in .mvn\wrapper\maven-wrapper.properties (network is
@REM needed only once; afterwards it is cached in %USERPROFILE%\.m2\wrapper\dists).
@REM
@REM Usage is identical to mvn:  mvnw.cmd -o test
@REM
@REM NOTE: keep this file ASCII-only. cmd.exe decodes .cmd files with the
@REM system ANSI code page, so UTF-8 comments turn into garbage on a Chinese
@REM Windows and can even break parsing (this is exactly what happened when the
@REM first version was written with Chinese comments).
@REM ---------------------------------------------------------------------------
@echo off
setlocal

@REM %~dp0 always ends with a backslash. Keep the *absolute* path without the
@REM trailing backslash: a trailing backslash inside a quoted JVM argument
@REM escapes the closing quote, so -Dmaven.multiModuleProjectDirectory="C:\repo\"
@REM silently swallows the next argument and java prints its usage text.
for %%i in ("%~dp0.") do set BASE_DIR=%%~fi
set WRAPPER_JAR=%BASE_DIR%\.mvn\wrapper\maven-wrapper.jar

if not exist "%WRAPPER_JAR%" (
  echo [mvnw] missing %WRAPPER_JAR% 1>&2
  echo [mvnw] that jar is part of the repository ^(ISSUE-055^). Restore it with 1>&2
  echo [mvnw] git checkout, or install Maven 3.8+ and use the mvn command. 1>&2
  exit /b 1
)

set JAVA_EXE=java
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set JAVA_EXE=%JAVA_HOME%\bin\java.exe

"%JAVA_EXE%" -Dmaven.multiModuleProjectDirectory="%BASE_DIR%" -classpath "%WRAPPER_JAR%" org.apache.maven.wrapper.MavenWrapperMain %*

@REM The exit code must reach the caller unchanged: start-all.ps1 and CI rely
@REM on it to tell a successful build from a failed one.
exit /b %ERRORLEVEL%
