# Patches not rebased onto the node version built now

`0001-fast-replay-from-own-storage.patch` was written against node 0.3.4 and does not apply to 0.4.0 (the
chain service and the node's startup changed). The app ships the `api` variant (patch 0002 alone), so it
isn't needed for the 0.4.0 build; `apply-patches.sh` only applies the numbered patches in `native/patches/`.
Rebase it here and move it back to use it again.
