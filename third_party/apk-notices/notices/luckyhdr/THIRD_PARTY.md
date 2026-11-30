# Third-party components

The LuckyHDR code we author is MIT-licensed (see LICENSE).
Bundled third-party components keep their original licenses, listed below.

## baselines/external/HDRFlow/

- Source: https://github.com/OpenImagingLab/HDRFlow
- License: MIT (see `baselines/external/HDRFlow/LICENSE`).
- Use: HDRFlow baseline for Table 1 comparison.

## baselines/external/SAFNet/

- Source: https://github.com/ltkong218/SAFNet
- License: academic use only (see `baselines/external/SAFNet/LICENSE_NOTICE.txt`).
- We do not redistribute SAFNet source. To run the SAFNet baseline:

```bash
python scripts/fetch_safnet.py
```

## external/jpeg-ai-qaf-hdrvdp2/

- Source: vendored Python port of HDR-VDP-2 (Mantiuk et al., 2011) and IW-SSIM (Wang et al., 2010).
- Licenses:
  - HDR-VDP-2: ISC-style (see `external/jpeg-ai-qaf-hdrvdp2/VDP2/` and `VDP3/` for upstream notices).
  - IW-SSIM: BSD (see `external/jpeg-ai-qaf-hdrvdp2/LICENSE.iw-ssim`).
  - VMAF reference utilities: BSD-2-Clause-Patent (see `external/jpeg-ai-qaf-hdrvdp2/LICENSE.vmaf`).
- Use: optional perceptual metrics for paper-table reproduction.
