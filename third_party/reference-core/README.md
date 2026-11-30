# Reference Java dependency

`corepack.jar` is the exact user-provided reference APK core used to build code27. It supplies RAW container/transport utilities (`com.leicainstant.core`) and shared protocol definitions. Its digest is pinned in `source-manifest.json`.

This directory contains a binary build dependency. The editable JCam integration is under `app/src/com/prismraw/camera/Cloud*.java`. Personal account sessions are created on the phone at runtime and are absent here. Shared protocol constants are not personal account credentials. No claim is made that the JAR is corresponding Java source.
