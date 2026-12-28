# `OpenCamera` 

based on Mark Harman's `net.sourceforge.opencamera`  
snapshot used as baseline: https://sourceforge.net/p/opencamera/code/ci/f8e19e4ec2e4069c3802c44fbaf2960872101e98/  

change - allowing `OpenCamera` to work when screen is OFF, as well as in background.

<hr/>

minimal changes - explained:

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


