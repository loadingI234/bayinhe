#!/bin/bash
set -e
export JAVA_HOME=$HOME/workspace/tools/jdk17
export ANDROID_HOME=$HOME/workspace/tools/android-sdk
export GRADLE_USER_HOME=$HOME/workspace/tools/gradle-home
cd "$(dirname "$0")"
ARGS=$(python3 -c "
import os,urllib.parse as u
x=u.urlparse(os.environ.get('https_proxy',''))
if x.hostname:
    for s in ('http','https'):
        print(f'-D{s}.proxyHost={x.hostname} -D{s}.proxyPort={x.port} -D{s}.proxyUser={x.username} -D{s}.proxyPassword={x.password}')
")
unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY all_proxy ALL_PROXY
exec $HOME/workspace/tools/gradle-8.7/bin/gradle $ARGS --no-daemon "$@"
