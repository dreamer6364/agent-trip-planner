#!/bin/sh
# ----------------------------------------------------------------------------
# Maven Wrapper launcher (Linux / macOS / Git Bash)
#
# ISSUE-055: this repository must build on a machine that only has a JDK,
# so .mvn/wrapper/maven-wrapper.jar is committed (see the negation rule at the
# bottom of .gitignore).
#
# This script downloads nothing by itself: it boots the Maven Wrapper from the
# committed bootstrap jar, and the Wrapper then prepares the Maven distribution
# declared in .mvn/wrapper/maven-wrapper.properties (network is needed only
# once; afterwards it is cached in ~/.m2/wrapper/dists and fully offline).
#
# Usage is identical to mvn:  ./mvnw -o test
# ----------------------------------------------------------------------------
set -e

BASE_DIR=$(cd "$(dirname "$0")" && pwd)
WRAPPER_JAR="$BASE_DIR/.mvn/wrapper/maven-wrapper.jar"

if [ ! -f "$WRAPPER_JAR" ]; then
  echo "[mvnw] missing $WRAPPER_JAR" >&2
  echo "[mvnw] that jar is part of the repository (ISSUE-055). Restore it with" >&2
  echo "[mvnw] git checkout, or install Maven 3.8+ and use the mvn command." >&2
  exit 1
fi

# Under Git Bash / Cygwin, java is a Windows program and a POSIX path such as
# /d/repo is meaningless to it. MSYS2 usually converts it implicitly, but that
# breaks as soon as MSYS2_ARG_CONV_EXCL is set, so convert explicitly.
case "$(uname -s 2>/dev/null || echo unknown)" in
  CYGWIN* | MINGW* | MSYS*)
    if command -v cygpath >/dev/null 2>&1; then
      BASE_DIR_JVM=$(cygpath -w "$BASE_DIR")
    else
      BASE_DIR_JVM="$BASE_DIR"
    fi
    ;;
  *)
    BASE_DIR_JVM="$BASE_DIR"
    ;;
esac

if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA_EXE="$JAVA_HOME/bin/java"
else
  JAVA_EXE=java
fi

# exec: the Maven exit code reaches the caller unchanged.
exec "$JAVA_EXE" \
  -Dmaven.multiModuleProjectDirectory="$BASE_DIR_JVM" \
  -classpath "$BASE_DIR_JVM/.mvn/wrapper/maven-wrapper.jar" \
  org.apache.maven.wrapper.MavenWrapperMain "$@"
