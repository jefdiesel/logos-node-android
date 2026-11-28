# Storage node on Android: feasibility spike

Can the Logos Storage node (logos-storage-nim) run inside the Android app as a read-only
client child process, so the LNS Browser fetches site files peer to peer?

- `build-android.sh`: cross-compiles the `storage` binary with the NDK (arm64-v8a, x86_64).
- `emulator-test.sh`: on an emulator, a holder node and a client node (`--advertise-content=false`,
  small quota); the client downloads files by CID and the sha256 is checked; records size,
  RAM, idle traffic and time to first byte.
- Workflow: `.github/workflows/storage-android.yml`. Binaries are workflow artifacts only.

Source: jefdiesel/logos-storage-nim, branch `private-connected-first` (pinned commit in the workflow).
