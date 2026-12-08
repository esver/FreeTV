#!/bin/bash
# Construit l'APK debug avec le wrapper Gradle du projet (8.7).
# JAVA_HOME doit viser un JDK 17 ou plus (21 recommande) ; GRADLE_USER_HOME est local au projet
# pour ne pas dependre d'un cache d'ailleurs.
set -e
cd "$(dirname "$0")"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PWD/.gradle-home}"
exec ./gradlew "$@"
