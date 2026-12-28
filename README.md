# `OpenCamera` 

<img width="48" src="_docs/ic_launcher.png" />

<hr/>

based on Mark Harman's `net.sourceforge.opencamera`  
snapshot used as baseline: https://sourceforge.net/p/opencamera/code/ci/f8e19e4ec2e4069c3802c44fbaf2960872101e98/  
(sadly no carrying of the entire tree via fork due to incompatibility with SourceForge)

change - allowing `OpenCamera` to work when screen is OFF, as well as in background.

<hr/>

first change - explained (`202612280726__test_app-debug.apk`)

New foreground service:  
- `VideoRecordingService.java`
- Runs as a foreground service with types camera|microphone (microphone only when `RECORD_AUDIO` is granted).
- Shows an ongoing notification with a Stop action and tap-to-open-MainActivity.
- Holds a partial wake lock while recording.
- Resolves the Stop action via a callback into `MainActivity`, which stops recording cleanly so the video file is finalized.
- Falls back safely if `startForeground()` is rejected.

Manifest:  
- Added `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_MICROPHONE`, `WAKE_LOCK`, `POST_NOTIFICATIONS`.
- Registered `VideoRecordingService` with `foregroundServiceType="camera|microphone"` and `stopWithTask="true"`.

Preference:  
- `PreferenceKeys.VideoBackgroundRecordingPreferenceKey = "preference_video_background_recording"`, default `true`.
- Switch added under Video settings.
- Disabled in the UI when `Camera2` is not in use, with summary updated to mention the `Camera2` requirement.
- Updated `preference_lock_video_summary` wording.

Lifecycle / camera:  
- `MainActivity.onPause()`: while recording with background recording enabled, skips `preview.onPause()` so the `Camera2` session stays alive.
- `MainActivity.onResume()`: preview resumes in place because `Preview.openCamera()` now returns early if the camera is already open.

Preview:  
- Starts/stops the foreground service with recording start/stop.
- Guards `mySurfaceDestroyed()` so the camera isn't closed while continuing in the background.
- Stops recording cleanly and closes the camera if recording ends while backgrounded, allowing normal reopen on resume.
- Handles restart/max-filesize paths without tearing down the service.
- `MainActivity.onDestroy()` stops any active recording and service.
- Registered the stop callback strongly and clear it safely to avoid the anonymous callback being `GC`'d.

Tests: (flow verified on an emulator, Android 16 / API 36)
- Start recording → screen off → wait → screen on: recording remained active, file kept growing, service and wake lock stayed active.
- Start recording → Home button (app backgrounded): recording continued and file grew.
- Notification Stop action while backgrounded: video file finalized and moved to DCIM/OpenCamera, camera released, service stopped, wake lock released.
- Returning to the app reopened the camera/preview normally.
- Foreground UI stop also finalized the file and stopped the service.
- (gradle) `assembleDebug` succeeds.

Note:  
`POST_NOTIFICATIONS` is declared but not requested automatically.  
On Android 13+, if the user hasn't granted it, background recording still works,  
but the ongoing notification (and its Stop button) won't appear in the notification drawer.

<hr/>

second change `202612280828__test_app-debug.apk`,  
on top of the change above (allowing the app to work when screen is OFF and in background),  
modernise most of the threading to Kotlin coroutines,  
as well as introducing new multi-threading, and moving as much work out of the main thread.  

Coroutine infrastructure:  

- Added `kotlinx-coroutines-android` and created `AppCoroutines.kt` with main/IO/default scopes  
plus helpers for delayed/periodic jobs, blocking joins/delays, parallel work,  
completion signals, and serial coroutine queues.  

Replaced all (most, see below) app-level concurrency primitives (`AsyncTask`, `Timer`/`TimerTask`, raw `Thread`, `ExecutorService`/`Future`, Handler/Looper timers, `Thread.sleep`, and `wait`/`notify`) from app logic with coroutines: 
- `Preview`, `CameraController2`, `CameraController1`.
- `MainActivity`, `MyApplicationInterface`, `ImageSaver`, `MainUI`, `PopupView`, `DrawPreview`.
- `CanvasView`, `MySurfaceView`, `SoundPoolManager`.
- `ExifHandler`, `ImageUtils`, `JavaImageProcessing`, `PanoramaProcessor`.
- `AudioListener`, `BluetoothLeService`, `DeviceScanner`, `BluetoothRemoteControl`
- `VideoRecordingService`
- Parallel CPU/IO work now uses `AppCoroutines.runParallelBlocking` / async-style dispatch, and serialized work (e.g. `ImageSaver`, subtitle writing) uses the coroutine queue/periodic helpers.
- Blocking waits in `CameraController2` open-camera and capture-session startup were converted to `CompletableDeferred` signals with coroutine-delayed timeouts.

some of the original handlers were kept for now (I had a good reason): 
- `CameraController2` keeps HandlerThread/Handler and a handler-backed Executor because `Camera2` requires both a Looper thread and an Executor - for callbacks/session configuration.
- A few Handler/`postDelayed`/`Thread.sleep` references remain only inside commented-out debug test blocks.
- `notificationManager.notify(...)` in `MainActivity` is an Android notification call, unrelated to `Object.notify`.

the existing, and familiar behavior kept
- newly added background video recording.
- `VideoRecordingService`
- foreground service/wake lock handling
- and test hooks (`refreshPreviewBitmapTaskIsRunning()`, `ImageSaver` test flags and queue APIs, etc.) 

<hr/>

`202612281303__test_app-debug.apk` is a third modification that would be consider just a graceful upgrade of some of the libs and stripping debug symbols out.

Updated:  
- Gradle wrapper: `9.9.3` → `9.9.4` (new distribution downloaded and used for the build)
- `foojay resolver` plugin: `0.8.0` → `1.0.0` in `settings.gradle`
- Android SDK platform: added `compileSdkMinor = 2` in `app/build.gradle` to compile against the newest installed platform (`android-37.2`)
- NDK stripping: added packaging config in `app/build.gradle` to exclude all native libraries (`**/*.so`) and disable legacy JNI packaging. The project has no C/C++/NDK sources and no .so files; the built APK contains 0 native entries.
- Gradle 10 cleanup: converted deprecated Groovy space-assignment syntax (`minifyEnabled`, `abortOnError`, `checkReleaseBuilds`, `namespace`) to `=` assignments.

all other libs are already at latest stable versions (checked online against Google Maven / Maven Central):  
- AGP 9.5.3 — latest stable (9.6.0-rc01 is pre-release)
- `androidx.appcompat:appcompat` 1.8.0
- `androidx.legacy:legacy-support-v4` 1.0.0
- `androidx.exifinterface:exifinterface` 1.4.2
- `kotlinx-coroutines-android` 1.11.0 — latest stable (1.12.0-rc01 is pre-release)
- `junit:junit` 4.13.2
- `androidx.test.ext:junit` 1.3.0
- `androidx.test:runner` / rules 1.7.0
- `androidx.test.espresso:espresso-core` 3.7.0

