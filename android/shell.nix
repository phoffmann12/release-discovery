# Build environment for the companion app on NixOS:  nix-shell --run 'gradle assembleDebug'
# Evaluating this accepts the Android SDK licence (android_sdk.accept_license).
{ pkgs ? import <nixpkgs> { config = { allowUnfree = true; android_sdk.accept_license = true; }; } }:
let
  buildTools = "35.0.0";
  android = pkgs.androidenv.composeAndroidPackages {
    platformVersions = [ "35" ];
    buildToolsVersions = [ buildTools ];
    includeEmulator = false;
    includeNDK = false;
    includeSystemImages = false;
    includeSources = false;
  };
  sdk = "${android.androidsdk}/libexec/android-sdk";
in
pkgs.mkShell {
  buildInputs = [ pkgs.jdk17 pkgs.gradle android.androidsdk ];
  ANDROID_HOME = sdk;
  ANDROID_SDK_ROOT = sdk;
  JAVA_HOME = pkgs.jdk17.home;
  # The aapt2 that Gradle downloads from Maven is a generic-Linux binary and cannot run on
  # NixOS; point AGP at the patched one from the nix-built SDK instead.
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/${buildTools}/aapt2";
}
