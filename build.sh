#!/bin/bash
export JAVA_HOME=~/workspace/jdk17 ANDROID_HOME=~/workspace/android-sdk ANDROID_SDK_ROOT=~/workspace/android-sdk
export GRADLE_USER_HOME=~/workspace/.gradle GRADLE_OPTS="-Djava.net.preferIPv4Stack=true"
cd ~/workspace/museboard
echo "sdk.dir=$ANDROID_HOME" > local.properties
~/workspace/gradle-9.9.4/bin/gradle -I ~/workspace/echo-muse-build/offline.init.gradle assembleDebug --offline --no-daemon --console=plain "$@"
