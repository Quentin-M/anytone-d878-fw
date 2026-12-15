# AT-D878UVII PLUS FW 4.00: one A+D channel for Ana voice and all Digi data

A 572-byte patch for the stock V4.00 firmware, the simulator that proves it, and the facts behind it.

| On one A+D TX A channel | Stock 4.00 | Patched |
|---|---|---|
| Ana voice, send and receive | ✓ | ✓ |
| Digi GPS, send (on its report channel) | ✓ | ✓ |
| Digi GPS, receive | ✓ with APRS RX on | ✓ |
| Digi SMS, send | ✗ "Form Error!" | ✓ |
| Digi SMS, receive | ✗ never shown while APRS RX is on | ✓ |
| Digi Call Tip, send and receive | ✗ | ✓ |
| All of it without changing channel | ✗ | ✓ |

**Status: passes in the simulator, never flashed on a radio.** The simulator runs the real firmware
code of two radios against each other; the baseband chip, the RF chip and the air are models.

## Layout

    docs/PATCH_DESIGN.md      what to build, where each hook goes, how to prove it, how to flash
    docs/FIRMWARE_FACTS.md    what the firmware does, with addresses
    patch/                    the patch (Thumb-2), its linker and checks, the byte table
    bench/                    the simulator: two radios, real firmware code, 40+ scenarios
    ghidra/  tools/           analysis scripts: decompile, find callers, disassemble
    firmware/  work/          not in git: the vendor's image and everything derived from it

## Use

    ./setup.sh ~/Downloads/"D878UVII PLUS V4.00 official release 250815.zip"
    sh patch/build.sh                                        # work/fw400_patched.bin
    bench/run.sh stock sms                                   # red
    bench/run.sh work/fw400_patched.bin sms                  # green
    bench/run.sh work/fw400_patched.bin sms v                # with the full trace
    bench/par.py work/fw400_patched.bin sms gps calltip mix  # several at once

Needs macOS or Linux with clang, Python 3.10+ and Ghidra 12.2 (`GHIDRA_HEADLESS=...` if it is not
on the PATH). `setup.sh` takes about 10 minutes.

A scenario named `real_<scenario>` runs with the settings of a real codeplug instead of neutral
ones. Make `work/settings.bin` first (it stays out of git):

    anytone-cli dryrun my.atd --dump work/radio.img          # from the anytone-cps fork
    python3 bench/extract_settings.py work/radio.img "Channel name"

## Words

**Ana** is FM voice, **Digi** is DMR. **A+D TX A** is the channel type that listens to both and
transmits Ana. **Digi Call Tip** rings the other radio. **Digi GPS** is AnyTone's Digi APRS
position. **Monitor** and **Digital Monitor** are the radio's own PF key functions.
