# Dimensity Anima support

Open DiT for local text-to-image generation. The app reads the SoC and the Neuron runtime major, then checks every required file against the bundled ModelScope inventory for `ledi123456789/anima-npu-dimensity9400`. The app uses the published file sizes for package progress and verifies each file against its SHA-256 digest before installation. This is a snapshot, so newly published variants require a catalog update.

| Platform | Neuron 8 or 9 presets |
| --- | --- |
| MT6989, MT6991, MT8796, MT8799 | RealSkin 1MP, Harem 1.6 1MP, legacy Anima 768×1024 |
| MT6993 | RealSkin 1MP (seven segments), legacy Anima 768×1024 |
| MT6897, MT6899, MT6985 | Legacy Anima 768×1024 |

Neuron 7 has the legacy set for MT6989. Unrecognized versions are hidden. The tablet mappings follow the author's manifests. The catalog indicates file coverage only. Actual NPU compatibility requires device testing.

## Image size

In advanced settings, select a resolution and confirm. The choice is saved per model. Both 1MP presets support 896×1152, 1152×896, 768×1344, 1344×768, 1008×1008, 1024×1008, 768×1024, 1024×768, 576×1024 and 1024×576. Each uses one of five native grids and its matching RoPE and VAE. Smaller outputs use a centered box and crop. The legacy preset stays at 768×1024. All three support 6–12 steps with 8 as the default.

Each preset stores its own files, including text weights. If you want to reclaim space from the retired 512×512 test model, remove it in the previous build before upgrading. The upgrade leaves existing data intact.

## Build

Use JDK 21, Android SDK 37.0 and build tools 36.0.0. From the checkout root run

```sh
python3 import_anima.py /path/to/anima-369.apk
./gradlew :app:assembleBasicDebug
```

The importer verifies the source APK and stages five arm64 libraries and a tokenizer in ignored paths. Without them the Dimensity models are hidden. The checkout omits upstream CPU and Qualcomm runtime binaries. The Dimensity path uses CPU text encoding with the corresponding text adapter and precompiled MediaTek DiT segments. No converter or Python runtime is packaged.

## Device checks

- Try seed 42 and 8 steps with a short prompt. Check the saved dimensions in history.
- Switch portrait to landscape to square, then reopen the model to verify persistence. Compare RealSkin and Harem 1.6 with the same prompt.
- Stop sampling and generate again. Test download interruption and retry.
- For errors, report SoC, Neuron major, selected model, size and stage.
