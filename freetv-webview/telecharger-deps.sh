#!/bin/bash
# Premier lancement seulement : telecharge les dependances AndroidX dans le cache local, pour que
# les builds suivants puissent tourner hors ligne (`bash build.sh --offline :app:assembleDebug`).
set -e
cd "$(dirname "$0")"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$PWD/.gradle-home}"
exec ./gradlew --refresh-dependencies :app:assembleDebug
