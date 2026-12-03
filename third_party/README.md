# Component provenance

- JCam client code and existing native client code retain the GPLv3 client license in the root `LICENSE`. This does not change separately licensed dependencies.
- `mobile-jtl/jtl/` is extracted byte-for-byte from the code27 runtime, including its existing `LICENSE.md` and notices. Jiangtherapee-to-Leica own components retain their noncommercial license and attribution requirements.
- `m9/m9/` is vendored from https://github.com/benbaobaoshigemi/OffLineM9 at `89bb0617cddd2b5c4f54cdae9948f8f65cb8790c`. Original file headers are retained. The root client license does not relicense upstream code, camera tuning data or Adobe profiles. `m9/m9_mobile.py` and `native/m9_lut.cpp` are the code27 Android adapters.
- DCP profiles match those in the released APK. They are camera color profiles, not trained JCam model weights. Their file identity is recorded in the runtime manifest.
- `third_party/apk-notices/` retains the notices included in the matching APK. Additional JTL runtime notices are in `mobile-jtl/jtl/notices/`.
- LiteRT 1.0.1 and the Qualcomm QNN LiteRT delegate 2.52.0 compile-time JARs are downloaded from the pinned public artifacts in `java-dependencies.json`; their original terms remain applicable. Qualcomm binary runtime libraries are recovered from the matching release APK, not rebuilt here.
- `reference-core/` is a separately identified binary dependency from the user-provided reference APK. It is not presented as source.
- `mobile-jsr-sf/classic/` contains the JSR v19.2.1 Classic 2x sources and tables shipped in the JCam JSR-SF APK. The Android wrappers are in `mobile-jsr-sf/` and `native/jsr_sf_*.cpp`.

Large models, compiled Python extensions and SDK binaries are intentionally obtained from the exact release APK. `source-manifest.json` records every runtime asset/library digest. `BUILD.md` states which components are rebuilt and which are reused.
