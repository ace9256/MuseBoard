#!/bin/bash
export JAVA_HOME=~/workspace/jdk17 ANDROID_HOME=~/workspace/android-sdk ANDROID_SDK_ROOT=~/workspace/android-sdk
export GRADLE_USER_HOME=~/workspace/.gradle GRADLE_OPTS="-Djava.net.preferIPv4Stack=true"
# Persistent debug signing key: ~/.android lives outside the
# workspace and was wiped once (2026-12-24 23:33 JST), changing
# the cert and breaking overwrite installs. Keep the keystore in
# the workspace so the cert survives VM replacement.
export ANDROID_USER_HOME=~/workspace/museboard-signing/android-home
cd ~/workspace/museboard
echo "sdk.dir=$ANDROID_HOME" > local.properties
~/workspace/gradle-9.9.4/bin/gradle -I ~/workspace/echo-muse-build/offline.init.gradle assembleDebug --offline --no-daemon --console=plain "$@"
