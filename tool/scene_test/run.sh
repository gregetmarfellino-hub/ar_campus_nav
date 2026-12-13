#!/usr/bin/env bash
# Run from a checkout with a JDK 17+, curl, unzip and sha256sum.
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
base=https://repo.maven.apache.org/maven2
curl -fsSL "$base/org/openpnp/opencv/4.9.0-0/opencv-4.9.0-0.jar" -o "$work/desktop.jar"
curl -fsSL https://dl.google.com/dl/android/maven2/com/google/ar/core/1.46.0/core-1.46.0.aar -o "$work/core.aar"
(
    cd "$work"
    echo '17823d249cb8ba18bc3cdb878db84936694d1cfaeac0f95517e320c8a8c458d9  desktop.jar' | sha256sum -c -
    echo 'c4eac78a54a3b23aa03e87a8c0ac5c69027df735b155316cbfd72fe2f5c899ea  core.aar' | sha256sum -c -
    unzip -p core.aar classes.jar > ar.jar
)
src=android/app/src/main/java/com/example/ar_campus_nav
cp="$work:$work/desktop.jar:$work/ar.jar"
java -m jdk.compiler/com.sun.tools.javac.Main -cp "$cp" -d "$work" \
    "$src/EntranceScene.java" "$src/SceneTransforms.java" "$src/RouteWindow.java" tool/scene_test/*.java
java -cp "$cp" com.example.ar_campus_nav.EntranceSceneTest
java -cp "$cp" com.example.ar_campus_nav.RoutePoseTest
java -cp "$cp" com.example.ar_campus_nav.RouteWindowTest
