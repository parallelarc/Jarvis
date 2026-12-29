#!/usr/bin/env bash
# Assemble a local arm64 speech bundle from the upstream Android build and verified Mini 1 weights.
set -euo pipefail
project="$(cd "$(dirname "$0")/.." && pwd)"
source_dir="${1:?Pass the NeuTTS source directory}"
models="${2:?Pass the Mini 1 model directory}"
runtime="$source_dir/runtime"
dist="$runtime/dist/android"
voices="$source_dir/neutts/voices"
ndk="${ANDROID_NDK:?Set ANDROID_NDK to an Android NDK r28 or later}"
out="$project/.gradle/neutts"
mkdir -p "$project/.gradle"
stage="$(mktemp -d "$project/.gradle/neutts.XXXXXXXX")"
lib="$stage/lib/arm64-v8a"
assets="$stage/assets/neutts"
notices="$stage/assets/notices/neutts"
mkdir -p "$lib" "$assets" "$notices"/{runtime,model}
cp "$dist/libs/arm64-v8a/libneutts.so" "$lib/"
cc=("$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android31-clang)
"${cc[0]}" -std=c11 -O2 -Wall -Werror -fPIC -shared -Wl,-z,max-page-size=16384 -Wl,--no-undefined \
    -I"$dist/include" "$project/app/src/main/cpp/neutts_jni.c" -L"$lib" -lneutts -lm -o "$lib/libjarvis_neutts.so"
cp -R "$dist/neutts-data" "$assets/"
cp "$voices/mei.mtv" "$assets/"
cp "$voices/VOICES.md" "$notices/"
for part in model runtime; do
    if [[ "$part" = model ]]; then src="$models"; else src="$runtime"; fi
    cp -R "$src"/{LICENSE,THIRD_PARTY_NOTICES.md,licenses} "$notices/$part/"
done
python3 - "$assets" "$voices" "$models" <<'PY'
import hashlib, json, shutil, sys
from pathlib import Path
assets, voices, models = map(Path, sys.argv[1:])
def digest(path):
    with path.open("rb") as src:
        h = hashlib.sha256()
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            h.update(chunk)
        return h.hexdigest()
for name, expected in {
    "neutts-backbone-q8_0.gguf": "03385d49ed39ff33cb560cb996b4d687c2bd504d9f9cc4bc1e829ee6deb7c119",
    "neutts-decoder-q8_0.gguf": "3d08dd4dc9ba827b15aa14dc6e3f84bf5fee78d72f4e70ceb204090025bdc72d",
}.items():
    if digest(models / name) != expected:
        sys.exit(f"NeuTTS checksum mismatch for {name}")
    shutil.copyfile(models / name, assets / name)
catalog = json.loads((voices / "voices.json").read_text())
files = {str(p.relative_to(assets)): digest(p) for p in sorted(assets.rglob("*")) if p.is_file()}
manifest = {"files": files, "voices": {"mei": catalog["mei"]["transcript"]}}
(assets / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False))
PY
# Only swap a complete bundle into the build. Retain an earlier bundle until the new one is in place.
if [[ -d "$out" ]]; then mv "$out" "$stage.old"; fi
mv "$stage" "$out"
echo "Prepared $out"
