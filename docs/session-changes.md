# Changing streams while the camera is open

The main thread owns the requested streams, the lens, and the session that may
publish callbacks. Update those synchronously so a getter observes a change
immediately. Retire the old session on DeviceCloser. Never send a capture to
that session after retirement begins.

* A new recording replaces a queued idle session. A still waits for a configured
  session and takes its settings from the new stream set.
* Close and lens changes invalidate the old session. A late configuration
  callback releases its own session and cannot promote it.
* Cache characteristics only for the lifetime of the opened logical device.
  A physical lens still needs its own stream map. A new device, even with
  the same camera ID, must read its characteristics again.
* Configure replacement sessions off the UI thread using a snapshot of the
  outputs. Return failures to the main thread and check ownership again.
  This second HAL wait is tracked in #568.

CameraX requires bindToLifecycle on the main thread. Keeping an idle analysis
stream bound would change supported resolutions and keep the camera doing
unbounded work. Leave that upstream wait in #307.

To check the ordering, run the Camera2 retirement tests and EffectsOffDeviceTest,
then stop analysis immediately before capture, recording, lens switch and close.
Trace the main thread for abortCaptures and configureStreamsChecked separately.
