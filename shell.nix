# Run with NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE=1 nix-shell after reviewing the Android SDK license.
let
  pkgs = import <nixpkgs> {
    config.allowUnfree = true;
    config.android_sdk.accept_license = builtins.getEnv "NIXPKGS_ACCEPT_ANDROID_SDK_LICENSE" == "1";
  };
  android = pkgs.androidenv.composeAndroidPackages {
    platformVersions = [ "35" ];
    buildToolsVersions = [ "35.0.0" ];
  };
  sdk = "${android.androidsdk}/libexec/android-sdk";
in pkgs.mkShellNoCC {
  packages = [ pkgs.jdk17_headless android.androidsdk ];
  JAVA_HOME = "${pkgs.jdk17_headless}";
  ANDROID_HOME = sdk;
  ANDROID_SDK_ROOT = sdk;
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/35.0.0/aapt2";
}
