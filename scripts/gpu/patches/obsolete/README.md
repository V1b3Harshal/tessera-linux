# Retired patches

`build-panvk.sh` applies `patches/*.patch` (this directory is not matched).

Both were written on 2026-10-27 against an older Mesa. The tree at the pinned
commit already carries the software-present path they added (`has_mit_shm`,
`x11_sw_shm_supported`), and neither applies any more:

- `wsi-x11-sw-one-copy.patch` — superseded by upstream's MIT-SHM present.
- `wsi-cached-readback.patch` — the `if (wsi->sw)` block it edits now has
  `!swapchain->sw_fence_wait_in_present_thread` in its condition. It was for
  Adreno/KGSL cached memory, which the PanVK bundle does not use; rebase it
  here if the PanVK software path ever needs CPU reads of cached memory.
