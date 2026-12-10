"""Build selected Tahoe ARM64 routines with C ABI adapters for Android."""

import argparse
import json
import os
from hashlib import sha256
from pathlib import Path
import struct
import subprocess

from automation_assembly import automation_assembly
from clock_assembly import clock_assembly
from duration_assembly import duration_assembly
from filter_assembly import arm64e_image, filter_assembly
from fallback_style import (
    RESOURCE, emit_beat_effects, emit_fallback_defaults, emit_gapless_gain, emit_rate_placements, emit_smart_automations,
    emit_style8_effects, read_styles, GRAPH_RESOURCE, emit_smart_reverb_defaults,
)

HERE = Path(__file__).resolve().parent
# macOS Tahoe 26.6.2 (25G83) is the pinned porting reference.
REFERENCE_ROOT = Path(os.environ.get(
    "AM_REFERENCE_ROOT",
    r"C:\Users\YuanXiaoNa\Documents\ChatGPT\am_automix\macOS-Tahoe-26.6.2-25G83\LocalExtracted"))
IMAGE_HASH = "624b2cae1cde77b367b56bdf10cf4bd64c7aa3cdfcb583dda6ae9e36ef390ce7"
SONIC_IMAGE_HASH = "fe949b096a9fcc03f4454033e4830d81787206008bc9d6e25ded2a0b4bf5c7f9"
SONIC_BASE = 0x27EBA5000
APPLE_DURATION = 0x27EBCA348
APPLE_DURATION_DIVISOR = 0x27EC76250
APPLE_RATE_OFFSET = 0x7A848
APPLE_RATE = bytes.fromhex("8102406d0038611e8206416d2138621e0018611e2820601e01e4006f00cc611ec0035fd6")
APPLE_RANGE_OFFSET = 0x7A86C
APPLE_RANGE = bytes.fromhex("800640ad000500ad800ac03d0009803dc0035fd6")
APPLE_LOUDNESS_OFFSET = 0x19D7C
APPLE_SEGMENT_BPM_OFFSET = 0xB7EC
APPLE_SEGMENT_BPM = bytes.fromhex("0019601ec809e8d20101679e2018601e0028601e0040671ec0035fd6")
APPLE_LOUDNESS = bytes.fromhex(
    "e80300aa000080d2210080521f0500f1ab0100540820601e6d010054"
    "0101639e2018601e0140661e0210601e010080522020621e61000054"
    "0000e8d2c0035fd60000669ec0035fd6"
)
# Tahoe 26.6.2 keeps the same numeric scheduling defaults as 26.0.
MIN_STEP_DURATION = 0x3F1A36E2EB1C432D
DEFAULT_STEP_DURATION = 0x3FC999999999999A
ZIG_URL = "https://ziglang.org/download/0.15.2/zig-x86_64-windows-0.15.2.zip"


def build_assembly(image, sonic_image):
    if sha256(image).hexdigest() != IMAGE_HASH:
        raise ValueError("Expected the extracted macOS Tahoe 25G83 ARM64e planner")
    instructions = image[APPLE_RATE_OFFSET : APPLE_RATE_OFFSET + len(APPLE_RATE)]
    if instructions != APPLE_RATE:
        raise ValueError("Unexpected playback-rate routine")

    range_instructions = image[APPLE_RANGE_OFFSET : APPLE_RANGE_OFFSET + len(APPLE_RANGE)]
    if range_instructions != APPLE_RANGE:
        raise ValueError("Unexpected time-range routine")
    loudness = image[APPLE_LOUDNESS_OFFSET:APPLE_LOUDNESS_OFFSET + len(APPLE_LOUDNESS)]
    if loudness != APPLE_LOUDNESS:
        raise ValueError("Unexpected loudness-frequency routine")
    segment_bpm = image[APPLE_SEGMENT_BPM_OFFSET:APPLE_SEGMENT_BPM_OFFSET + len(APPLE_SEGMENT_BPM)]
    if segment_bpm != APPLE_SEGMENT_BPM:
        raise ValueError("Unexpected tempo-segment BPM routine")
    if sha256(sonic_image).hexdigest() != SONIC_IMAGE_HASH:
        raise ValueError("Expected the extracted macOS Tahoe 25G83 ARM64e _SonicKit_MusicKit image")
    offset = APPLE_DURATION - SONIC_BASE
    duration = sonic_image[offset:offset + 16]
    divisor, = struct.unpack_from("<Q", sonic_image, APPLE_DURATION_DIVISOR - SONIC_BASE)
    if duration != bytes.fromhex("0001629e68050090012941fd0818611e") or divisor != 0x408F400000000000:
        raise ValueError("Unexpected catalog duration conversion")
    minimum = MIN_STEP_DURATION
    default = DEFAULT_STEP_DURATION
    if (struct.pack("<Q", minimum) not in image
            or struct.pack("<Q", default) not in image):
        raise ValueError("Unexpected Apple scheduling constants")
    body = [
        ".text",
        ".p2align 2",
        ".global am_apple_playback_rate",
        ".type am_apple_playback_rate, %function",
        "am_apple_playback_rate:",
        "  stp x20, x30, [sp, #-16]!",
        "  mov x20, x0",
        "  bl .Lapple_playback_rate",
        "  ldp x20, x30, [sp], #16",
        "  ret",
        ".size am_apple_playback_rate, .-am_apple_playback_rate",
        ".Lapple_playback_rate:",
    ]
    body.extend(f"  .inst 0x{word:08x}" for (word,) in struct.iter_unpack("<I", instructions))
    body.extend([
        ".global am_apple_copy_time_range",
        ".type am_apple_copy_time_range, %function",
        "am_apple_copy_time_range:",
        "  stp x20, x30, [sp, #-16]!",
        "  mov x20, x0",
        "  mov x8, x1",
        "  bl .Lapple_time_range",
        "  ldp x20, x30, [sp], #16",
        "  ret",
        ".size am_apple_copy_time_range, .-am_apple_copy_time_range",
        ".Lapple_time_range:",
    ])
    body.extend(f"  .inst 0x{word:08x}" for (word,) in struct.iter_unpack("<I", range_instructions))
    body.extend([
        ".p2align 2",
        ".global am_apple_infer_loudness_frequency",
        ".type am_apple_infer_loudness_frequency, %function",
        "am_apple_infer_loudness_frequency:",
        "  cbz x1, .Lno_loudness_frequency",
        "  stp x1, x30, [sp, #-16]!",
        "  bl .Lapple_loudness_frequency",
        "  ldp x2, x30, [sp], #16",
        "  tbnz w1, #0, .Lno_loudness_frequency",
        "  str x0, [x2]",
        "  mov w0, #1",
        "  ret",
        ".Lno_loudness_frequency:",
        "  mov w0, #0",
        "  ret",
        ".size am_apple_infer_loudness_frequency, .-am_apple_infer_loudness_frequency",
        ".Lapple_loudness_frequency:",
    ])
    body.extend(f"  .inst 0x{word:08x}" for (word,) in struct.iter_unpack("<I", loudness))
    body.extend([
        ".p2align 2",
        ".global am_apple_quantize_segment_bpm",
        ".hidden am_apple_quantize_segment_bpm",
        ".type am_apple_quantize_segment_bpm, %function",
        "am_apple_quantize_segment_bpm:",
        "  stp x19, x30, [sp, #-16]!",
        "  str d8, [sp, #-16]!",
        "  mov x19, x0",
        "  fmov d8, d0",
        # 25G83 hoists the integer-to-double conversion out of the Swift callee.
        "  scvtf d0, x19",
        "  bl .Lapple_segment_bpm",
        "  fmov d1, #0.5",
        "  fmul d0, d0, d1",
        "  ldr d8, [sp], #16",
        "  ldp x19, x30, [sp], #16",
        "  ret",
        ".size am_apple_quantize_segment_bpm, .-am_apple_quantize_segment_bpm",
        ".Lapple_segment_bpm:",
    ])
    body.extend(f"  .inst 0x{word:08x}" for (word,) in struct.iter_unpack("<I", segment_bpm))
    body.extend([
        ".p2align 2",
        ".global am_apple_catalog_duration_seconds",
        ".type am_apple_catalog_duration_seconds, %function",
        "am_apple_catalog_duration_seconds:",
        "  mov x8, x0",
        "  str d8, [sp, #-16]!",
        f"  .inst 0x{struct.unpack_from('<I', duration)[0]:08x}",
        "  ldr d1, .Lcatalog_duration_divisor",
        f"  .inst 0x{struct.unpack_from('<I', duration, 12)[0]:08x}",
        "  fmov d0, d8",
        "  ldr d8, [sp], #16",
        "  ret",
        ".size am_apple_catalog_duration_seconds, .-am_apple_catalog_duration_seconds",
        ".p2align 3",
        ".Lcatalog_duration_divisor:",
        f"  .quad 0x{divisor:016x}",
    ])
    for name, bits in (
        ("default", default), ("min", minimum), ("max", 0x3FF0000000000000),
    ):
        symbol = f"am_apple_{name}_step_duration"
        body.extend([
            ".p2align 2",
            f".global {symbol}",
            f".type {symbol}, %function",
            f"{symbol}:",
            f"  ldr d0, .L{name}_bits",
            "  ret",
            f".size {symbol}, .-{symbol}",
            ".p2align 3",
            f".L{name}_bits:",
            f"  .quad 0x{bits:016x}",
        ])
    body.extend(clock_assembly(image))
    body.extend(duration_assembly(image))
    body.extend(automation_assembly(image))
    body.append('.section .note.GNU-stack,"",%progbits')
    return "\n".join(body) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zig", type=Path, required=True, help=f"Zig 0.15.2 executable ({ZIG_URL})")
    parser.add_argument("--planner", type=Path, required=True)
    parser.add_argument("--sonic", type=Path, help="_SonicKit_MusicKit image, defaulting to the planner's sibling")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--core-audio", type=Path, default=REFERENCE_ROOT / (
        "25G83__MacBookPro17,1/System/Library/Components/"
        "CoreAudio.component/Contents/MacOS/CoreAudio"))
    parser.add_argument("--jni-include", type=Path,
                        default=HERE.parent / "build/deps/zulu21.54.201-ca-jdk21.0.13.1-win_x64/include",
                        help="JDK directory containing the platform-independent jni.h")
    parser.add_argument("--styles", type=Path,
                        default=REFERENCE_ROOT / RESOURCE)
    parser.add_argument("--libm", type=Path, default=HERE.parent / "build/deps/android-libm.so",
                        help="Android ARM64 libm.so, used to link the device smoke executable")
    parser.add_argument("--smart-graph", type=Path,
                        default=REFERENCE_ROOT / GRAPH_RESOURCE)
    args = parser.parse_args()
    if not args.libm.is_file():
        parser.error("Provide an Android ARM64 libm.so via --libm for the device smoke test")
    if not (args.jni_include / "jni.h").is_file():
        parser.error("Provide the directory containing jni.h via --jni-include")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    # The JDK header includes stdio without using it. The Android build is freestanding.
    jni_header = (args.jni_include / "jni.h").read_text(encoding="utf-8")
    (output / "jni.h").write_text(jni_header.replace("#include <stdio.h>", ""), encoding="utf-8")
    (output / "jni_md.h").write_text(
        "#pragma once\n#define JNIEXPORT __attribute__((visibility(\"default\")))\n"
        "#define JNIIMPORT\n#define JNICALL\n"
        "typedef int jint;\ntypedef long long jlong;\ntypedef signed char jbyte;\n", encoding="ascii")
    assembly = output / "apple_schedule.generated.S"
    sonic = args.sonic or args.planner.with_name("_SonicKit_MusicKit")
    assembly.write_text(build_assembly(args.planner.read_bytes(), sonic.read_bytes()), encoding="ascii")
    filter_source = output / "style8_filter.generated.S"
    filter_source.write_text(filter_assembly(arm64e_image(args.core_audio)), encoding="ascii")
    styles = read_styles(args.styles)
    (output / "fallback_style.generated.h").write_text(emit_fallback_defaults(styles),
                                                        encoding="ascii")
    (output / "gapless_gain.generated.h").write_text(emit_gapless_gain(styles), encoding="ascii")
    (output / "rate_styles.generated.h").write_text(emit_rate_placements(styles), encoding="ascii")
    (output / "beat_effects.generated.h").write_text(emit_beat_effects(styles), encoding="ascii")
    (output / "style8_effects.generated.h").write_text(emit_style8_effects(styles), encoding="ascii")
    (output / "smart_automations.generated.h").write_text(emit_smart_automations(styles), encoding="ascii")
    (output / "smart_reverb.generated.h").write_text(
        emit_smart_reverb_defaults(args.smart_graph), encoding="ascii")
    common = [
        str(args.zig.resolve()), "cc", "-target", "aarch64-linux-android",
        "-nostdlib", "-fno-stack-protector", "-ffreestanding", "-mno-outline-atomics", "-Wl,-z,max-page-size=16384",
    ]
    library = output / "libam_apple_schedule.so"
    subprocess.run(
        [*common, "-shared", "-fPIC", "-O2", "-Wl,-soname,libam_apple_schedule.so",
         str(assembly), str(HERE / "dual_schedule.c"), str(HERE / "step_schedule.c"),
         str(HERE / "step_boundaries.c"),
         str(HERE / "coremedia_mapping.c"), str(HERE / "stepped_automation.c"),
         str(HERE / "style8_filter.c"), str(filter_source),
         "-I", str(output), str(HERE / "fallback_style.c"),
         str(HERE / "tempo_relationship.c"), str(HERE / "new_time_pitch_timing.c"),
         str(HERE / "new_time_pitch_phase_lock.c"), str(HERE / "new_time_pitch_spectrum.c"),
         str(HERE / "new_time_pitch_fft.c"), str(HERE / "new_time_pitch_output.c"),
         str(HERE / "new_time_pitch_render.c"), str(HERE / "new_time_pitch_stream.c"),
         str(HERE / "reverb_stereo.c"), str(HERE / "smart_reverb_return.c"),
         str(HERE / "android_jni.c"), str(args.libm.resolve()), "-o", str(library)],
        check=True,
    )
    smoke = output / "apple-schedule-smoke"
    subprocess.run(
        [*common, "-fPIE", "-pie", "-O2", "-Wl,-e,_start",
         "-Wl,--dynamic-linker=/system/bin/linker64", "-Wl,-rpath,$ORIGIN",
         str(HERE / "smoke.S"), str(HERE / "smoke.c"), str(library), str(args.libm.resolve()),
         "-Wl,--allow-shlib-undefined", "-o", str(smoke)],
        check=True,
    )
    if not instructions_in(library) or b"libam_apple_schedule.so" not in smoke.read_bytes():
        raise RuntimeError("Expected an AArch64 shared library and linked smoke executable")
    inputs = sorted(path for path in HERE.iterdir() if path.suffix in (".c", ".h", ".S", ".py"))
    inputs += [args.planner, sonic, args.core_audio, args.styles, args.smart_graph,
               args.libm, args.jni_include / "jni.h", args.zig.resolve()]
    manifest = {"schema": 1, "inputs": {str(path.resolve()): sha256(path.read_bytes()).hexdigest()
                for path in inputs}, "outputs": {path.name: sha256(path.read_bytes()).hexdigest()
                for path in (library, smoke)}}
    (output / "native-build.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    for path in (library, smoke):
        print(sha256(path.read_bytes()).hexdigest(), path)


def instructions_in(elf):
    data = elf.read_bytes()
    return (data[:6] == b"\x7fELF\x02\x01" and data[18:20] == b"\xb7\0" and
            all(code in data for code in (APPLE_RATE, APPLE_RANGE, APPLE_LOUDNESS, APPLE_SEGMENT_BPM)))


if __name__ == "__main__":
    main()
