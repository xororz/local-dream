# Dimensity Anima test build

This branch adds a local text-to-image path to the existing DiT tab. It uses the Anima 369 arm64 JNI runtime and ModelScope repository `ledi123456789/anima-npu-dimensity9400`. The first preset is MiaoMiao Harem Anima, 512 × 512, 6–12 steps, default 8. Text encoding uses text.bin on CPU. The four DiT segments require precompiled MediaTek DLA files. There is no model converter, Python runtime, remote hosting or image editing for this preset.

## Build

Use JDK 21 and Android SDK 37.0 with build tools 36.0.0. From the checkout root run

```sh
python3 import_anima.py /path/to/anima-369.apk
./gradlew :app:assembleBasicDebug
```

The importer verifies the source APK digest. It stages five libraries and one tokenizer in ignored paths. Neither the source APK nor those runtime files are published in Git. Without the runtime the Dimensity preset is hidden. The upstream checkout also omits the Qualcomm and CPU backend binaries. Bring those separately for testing other model families.

## Device checks

1. Install the debug APK alongside the regular app. Open DiT and look for MiaoMiao Anima · Dimensity. The model card reports the detected platform and Neuron major version.
2. Download over Wi-Fi with at least 5 GB free. The client selects files by platform and runtime, verifies SHA-256, and writes the installed marker last. A retry rechecks completed files. ModelScope changes require reviewing the pinned hashes before updating them.
3. Use the prompt `a red bicycle beside a lake, sunset, watercolor`, 8 steps and seed 42. Verify the result is 512 × 512 and visible in history. Repeat the seed and compare. Try 6 and 12 steps.
4. Stop generation during sampling, then generate again. Reopen the app and verify it still recognizes the model. Check deletion and interrupted downloads.
5. Report the phone model, Android version, chip, Neuron version, failing stage and error message. Include a cropped log only if needed. Remove prompts and private paths first.

The catalog covers mt6897, mt6899, mt6985, mt6989, mt6991 and mt6993. Neuron 7 artifacts are available for mt6985 and mt6989. Other versions use the default or np9 paths according to the runtime. Catalog coverage does not establish device compatibility.
