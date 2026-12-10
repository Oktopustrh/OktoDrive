# Pilot 0.3.27 (1057): crash recovery on next startup

Confirmed installation of 0.3.26 on Odd's phone, TM7 and B8000; reported repeated crashes apply to TM7. The 0.3.25 TM7 logs show process restarts at 21:33:15 and 21:34:11 UTC after PTT with MIC, Speex Low and 48 kbit/s. No Java crash report establishes a cause.

Install crash capture at Application startup, before radio UI or foreground service creation. Java reports synchronously retain exception types, causal chains and stack frames with version/build/model/thread and fsync before invoking Android's previous handler. At the next startup, enqueue the saved report through the existing private diagnostic upload path. Failed imports retain the pending file. Existing logging consent and device approval remain enforced; offline queues retain data for retry.

For Android 7-era radios through Android 12, pinned xCrash 3.1.0 captures native signals and backtraces in the no-backup directory. Disable its Java/ANR handlers, logcat, memory maps, FD/network and other-thread dumps; keep the existing Java handler and UI-stall watchdog. Newer Android versions use Android's historical process-exit reason API instead of legacy native handlers. Imported native reports include only technical header/signal/backtrace sections and are removed only after durable journal/queue import.

An atomic process marker detects missing clean exit. A missing native/Java report yields PROCESS_STOP_UNCONFIRMED with unknown cause (possible system stop, reboot, power loss or crash); it must not be counted as a confirmed crash. Explicit app exit marks the process clean; Activity recreation and radio background operation do not.

CI must actually crash the signed Android 7 emulator app in Java and native code, restart it, and verify recovered reports (including native signal/backtrace). It also kills the process without a handler and verifies the unknown-cause marker. Existing startup/audio/HTTPS/settings checks, unit checks and lint remain mandatory before publication. Physical TM7 crash reproduction remains necessary. Audio processing, identity, manual update behavior and settings are unchanged from 0.3.26.
