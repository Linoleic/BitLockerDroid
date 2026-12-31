# SAF cross-process regression

Run on an Android 13+ test device with a writable, unlocked test volume.
The standalone client uses the system tree picker and a separate UID. It is
not included in the app. Run against a Release build to test Binder behavior
and the real provider without enabling the in-app ADB commands.

Set ANDROID_HOME or ANDROID_SDK_ROOT. Use a JDK with Java 11 support, Android
platform 35, Build Tools 35.0.0 and the usual Android debug keystore.
From the repository root, select the device with ANDROID_SERIAL, then run

    python app/src/safTest/build.py
    adb install -t app/build/safTest/check.apk
    adb shell content query --uri content://com.bitlockerdroid.provider/root --projection root_id:title
    adb shell am start -n dev.bld.safcheck.ipc/.CheckActivity --es root ROOT_ID
    adb logcat -s BldSafIpc:I

Replace ROOT_ID with the selected volume's full root_id, including its serial.
Choose a test folder on that volume in the picker. The grant is temporary.
No files outside a new BldSaf-UUID directory are modified. On unexpected
filesystem failures, inspect that directory before cleaning it up manually.

Expect 15 rejected operations, zero false successes, three verified readbacks,
cleanup and PASS for the current run. A missing Binder reply may make a rename
or deletion appear successful even when the directory is unchanged. Both the
caller's result and directory contents are checked. After the test, run

    adb uninstall dev.bld.safcheck.ipc
