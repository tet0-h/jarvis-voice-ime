# セットアップ

## ビルド

Android Studio、JDK 17または互換JDK、Android SDK Platform 35、Build Tools 35.0.0、Platform Toolsを用意します。Android Studioでプロジェクトを開くか、SDKの場所を `ANDROID_HOME` または `local.properties` の `sdk.dir` で指定します。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`。

## XREAL AURA

[XREAL公式の開発セットアップ](https://tutorials.xreal.com/docs/aura/developers/getting-started/)に沿って開発者向けオプションとUSBデバッグを有効にします。データ通信USB-CケーブルでCompute PuckとPCをつなぎ、端末上で許可します。

```sh
adb devices -l
adb shell getprop ro.build.version.sdk
adb install -r ./jarvis-phase1-debug.apk
adb shell ime list -a
```

複数端末の場合は `adb -s SERIAL` を使います。自分でビルドした場合、インストールコマンドのAPKパスを上記の出力先に置き換えます。`adb shell ime list -a` で `dev.jarvis.ime/.JarvisIme` を確認できます。IMEの有効化・変更は設定UIで手動実行します。戻せない場合はOS設定で標準IMEを選び、必要ならJARVISアプリをアンインストールします。
