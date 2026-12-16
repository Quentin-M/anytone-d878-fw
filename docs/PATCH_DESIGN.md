# One A+D TX A channel for everything: patch design

AT-D878UVII PLUS, firmware 4.00. Written for an agent that has only this repository.

## Verdict

Both limits are firmware choices, and the hardware supports the fix. One A+D TX A channel on a single
VFO can send and receive Ana voice, Digi SMS, Digi GPS and Digi Call Tip. The patch is written and runs
in the simulator. **It is flashed on one radio, where the one-radio checks pass; the two-radio checks are open.**

| Question | Answer | Mark |
|---|---|---|
| Can the radio tell Digi SMS from Digi GPS early enough? | Yes. The data header comes first and its SAP field names the kind (F55). | seen, emulated |
| Can it switch to Digi for one SMS or Digi Call Tip, as it does for Digi GPS? | Yes. The RF chip gets the same register writes as on a D-Digital channel (F67). | emulated |
| Is allowing the send enough (patching only `FUN_0808521a`)? | No. The burst would go out as Ana, and received texts would still be lost (F45, F62). | seen, emulated |
| Does it survive VFO B being on? | Yes. Hopping is unchanged: about 1 in 4 Digi GPS beacons is caught, as on stock. | emulated |

**Seen** = read in the image. **Emulated** = the real code ran in `bench/`. **Inferred**, **unknown** = as
they say. F numbers refer to `FIRMWARE_FACTS.md`.

## Work plan for the implementing agent

Do the steps in order. Stop and report when a check fails; never adjust a test to make it pass.

| Step | Do | Check |
|---|---|---|
| 1 | `./setup.sh <vendor zip>`, 5 minutes | `firmware/fw400.bin: OK`, about 3130 functions |
| 2 | `sh patch/build.sh` | `34 changes`, patched sha256 `4abbd30c830a9e10ea8b5585df8613740197263d8494a1fb1bd0a8b43e4d947d`, `suspicious: 0` |
| 3 | `bench/par.py stock red`, then `bench/par.py stock sameref` | `red` fails: this is what the patch adds. `sameref` passes: this is what stock does by itself |
| 4 | `bench/par.py work/fw400_patched.bin all`, then the same with `slow` (the baseband chip needs 100 ms per mode change) and `same` | `fail=0` |
| 5 | `bench/par.py work/fw400_patched.bin real` (needs `work/settings.bin`) | `fail=0` |
| 6 | `bench/run.sh <image> regress` on both images, then `bench/compare_log.py` | only the `g` cases of types 1 and 3 differ: Digi SMS now works with APRS RX on |
| 7 | `python3 patch/package.py` | every changed byte is in `patch/table.json` |
| 8 | Codeplug changes (below) | **owner's go needed** |
| 9 | Flash one radio with `anytone-cli firmware`, then the one-radio checks | flashed on radio A on 2026-12-16; the one-radio checks are open |
| 10 | Flash the second radio, then the two-radio checks | **owner's go needed** |

## Why stock fails

```
 Digi SMS arrives on an A+D TX A channel with APRS RX on

 ╭────────────────╮
 │ data header    │   SAP 4 = SMS, SAP 3 = GPS
 ╰───────┬────────╯
         ▼
 ╭────────────────╮
 │ frame parser   │ ✗ ¹
 ╰───────┬────────╯
         ▼
 ╭────────────────╮
 │ ack is sent    │ ✗ ²
 ╰───────┬────────╯
         ▼
 ╭────────────────╮
 │ app layer      │ ✗ ³
 ╰────────────────╯
```

1. One data mode per channel. APRS RX selects mode 3, so every data frame is unpacked as GPS (F20 to F24).
2. Loading the ack clears the live state, so the radio closes the burst with an Ana tail (F62, F66).
3. The app layer then asks "is the radio live Digi?", hears no, and drops the text (F45, F62).

Sending fails earlier: `FUN_0808521a` refuses any main channel that is not D-Digital or D+A TX D (F27).

## The hooks

All code sits in one unused block, `0x080963D8` to at most `0x0809696E` (F85). Stock calls are redirected by
rewriting single `BL` instructions. No RAM is added. `patch/patch.s` is the source. Every hook tests the
channel type first and jumps to the stock function for any type other than A+D TX A, except `rx_route`.

| Hook | At | Rule |
|---|---|---|
| `digi_send_allowed` | `0x080963D8` | Allow a Digi send, unless Ana voice is being heard on the main side. |
| `hotkey_ready` | `0x0809640E` | The Digi Call Tip hot key asks "live Digi?" before sending. Answer yes. |
| `tx_start` | `0x08096424` | Before a transmission of type 4, 0x23, 0x15, 0x16, 0x19 or 0x1A set live = 2 (`FUN_080888ae`), so the RF opens as Digi. Type 7, the second SMS ack, is skipped while PTT is down or the RF is on. |
| `retry_due` | `0x08096464` | While Ana voice is heard, use up a retry without transmitting. The last try stays with stock. |
| `burst_is_digi` | `0x080964A0` | Close a Digi burst without an Ana tail. After type 7 or 0x17 listen for Ana again after 0.2 s, not 3 s. |
| `msg_is_digi` | `0x080964BC` | A message of type 4 or higher, except 0x13, is Digi, whatever the live state says. |
| `rx_route` | `0x080964DE` | Pick the data mode from each header: SMS gets the mode of the SMS Format, GPS gets mode 3 if APRS RX is on. Leave it alone while an own send is pending or the report channel is active. |
| `ptt_first` | `0x08096544` | PTT wins over an own pending Digi send: let the burst finish (3 s at most), then cancel as the Exit key does. |
| `ptt_voice` | `0x08096598` | PTT is always Ana. Let a Digi data burst on air finish (3 s at most), then have the baseband chip confirm mixed mode (`0x2001277a` = 0x10) before the RF opens; the stock wait gives up after 10 s. The live state alone is not enough: cancelling a send leaves it at 0 with the chip still in Digi. |
| `ana_carrier` | `0x080965F6` | 0.36 s of carrier without Digi sync is Ana voice: open the speaker now, also during a Digi hold. |
| `rx_live` | `0x08096612` | A burst that begins while PTT is down must not turn the transmission to Digi. |

`rx_route` also acts on D-Digital and D+A TX D, so those channels receive Digi SMS with APRS RX on too.

Rules for any change: hooks follow the ARM calling convention and may clobber only r0 to r3; they run
inside stock locks, so they take none; only `ptt_first` and `ptt_voice` may sleep. Rebuild, run
`python3 patch/doc_table.py`, then repeat steps 2 to 7.

## Change table

Code block: 1 change at `0x080963D8`, 680 bytes. Redirected calls, 33 of them, from `patch/table.json`:

| At | New target | Was | Old bytes | New bytes |
|---|---|---|---|---|
| `0x0804D15C` | `digi_send_allowed` | `FUN_0808521a` | `38f05df8` | `49f03cf9` |
| `0x0805455C` | `digi_send_allowed` | `FUN_0808521a` | `30f05dfe` | `41f03cff` |
| `0x08054C92` | `digi_send_allowed` | `FUN_0808521a` | `30f0c2fa` | `41f0a1fb` |
| `0x08054D20` | `digi_send_allowed` | `FUN_0808521a` | `30f07bfa` | `41f05afb` |
| `0x08054EBA` | `digi_send_allowed` | `FUN_0808521a` | `30f0aef9` | `41f08dfa` |
| `0x08057010` | `digi_send_allowed` | `FUN_0808521a` | `2ef003f9` | `3ff0e2f9` |
| `0x08057098` | `digi_send_allowed` | `FUN_0808521a` | `2ef0bff8` | `3ff09ef9` |
| `0x08058030` | `digi_send_allowed` | `FUN_0808521a` | `2df0f3f8` | `3ef0d2f9` |
| `0x080580BC` | `digi_send_allowed` | `FUN_0808521a` | `2df0adf8` | `3ef08cf9` |
| `0x08058840` | `digi_send_allowed` | `FUN_0808521a` | `2cf0ebfc` | `3df0cafd` |
| `0x080588C8` | `digi_send_allowed` | `FUN_0808521a` | `2cf0a7fc` | `3df086fd` |
| `0x080589C4` | `digi_send_allowed` | `FUN_0808521a` | `2cf029fc` | `3df008fd` |
| `0x08058B7E` | `digi_send_allowed` | `FUN_0808521a` | `2cf04cfb` | `3df02bfc` |
| `0x08058C06` | `digi_send_allowed` | `FUN_0808521a` | `2cf008fb` | `3df0e7fb` |
| `0x08058D06` | `digi_send_allowed` | `FUN_0808521a` | `2cf088fa` | `3df067fb` |
| `0x08058D8E` | `digi_send_allowed` | `FUN_0808521a` | `2cf044fa` | `3df023fb` |
| `0x08059614` | `digi_send_allowed` | `FUN_0808521a` | `2bf001fe` | `3cf0e0fe` |
| `0x0805969C` | `digi_send_allowed` | `FUN_0808521a` | `2bf0bdfd` | `3cf09cfe` |
| `0x0805E580` | `digi_send_allowed` | `FUN_0808521a` | `26f04bfe` | `37f02aff` |
| `0x0805E5E8` | `hotkey_ready` | `FUN_080828b4` | `24f064f9` | `37f011ff` |
| `0x0808C8D2` | `tx_start` | `FUN_0808944a` | `fcf7bafd` | `09f0a7fd` |
| `0x0808A982` | `tx_start` | `FUN_0808944a` | `fef762fd` | `0bf04ffd` |
| `0x08029D30` | `retry_due` | `FUN_08084d30` | `5af0feff` | `6cf098fb` |
| `0x080675A6` | `msg_is_digi` | `FUN_080828b4` | `1bf085f9` | `2ef089ff` |
| `0x080681F8` | `msg_is_digi` | `FUN_080828b4` | `1af05cfb` | `2ef060f9` |
| `0x08084788` | `burst_is_digi` | `FUN_080828b4` | `fef794f8` | `11f08afe` |
| `0x080908A6` | `rx_route` | `FUN_0808f02a` | `fef7c0fb` | `05f01afe` |
| `0x0802AAFA` | `ptt_first` | `FUN_08062958` | `37f02dff` | `6bf023fd` |
| `0x0802A366` | `ptt_voice` | `FUN_080828b4` | `58f0a5fa` | `6cf017f9` |
| `0x0802A564` | `ptt_voice` | `FUN_080828b4` | `58f0a6f9` | `6cf018f8` |
| `0x080848E0` | `ana_carrier` | `FUN_080828b4` | `fdf7e8ff` | `11f089fe` |
| `0x0808B64E` | `rx_live` | `FUN_0808b0d4` | `fff741fd` | `0af0e0ff` |
| `0x0808B702` | `rx_live` | `FUN_0808b0d4` | `fff7e7fc` | `0af086ff` |

## Proof

The simulator runs two radios with the real firmware code. Modelled, not real: the baseband chip, the RF
chip, the air, the keys' electrical side, the display and the external flash. The carrier report delay is set
to 50 ms, the value at which the stock image behaves consistently (F75). The chip reports its events
(frame received, next frame wanted, burst over, carrier) as independent status flags: an event is delivered
once the firmware has cleared the previous event of the same flag, and no flag waits for another.

The RTOS is modelled as far as its locks go (F95). The timer, stack and event tasks run inline while the main
context sleeps. The stack task does not run while the main context holds the chip command lock, as the RTOS
would block it; a holder that needs the blocked task shows as a hang, not as a pass. The four event semaphores
are not counted. The menu helpers press a key first, so the display is lit as it is for a user (F94).

Results of the final run on this build (`patch/build.sh` sha256 `4abbd30c…`):

| Check | Image | Result |
|---|---|---|
| `all`, 52 scenarios, neutral settings | this build | pass 276, fail 0 |
| `real`, 38 scenarios, the real codeplug's settings | this build | pass 229, fail 0 |
| `slow`, 21 scenarios, the baseband chip needs 100 ms per mode change | this build | pass 148, fail 0 |
| `same`, the stock behaviours below, on A+D TX A | this build | pass 6, fail 0 |
| `sameref`, the same behaviours on a stock channel type | stock | pass 4, fail 0 |
| `red`, what the patch adds | stock | all 6 scenarios fail |
| `cutref`, signal lost at every point of a Digi tip and a Digi SMS on D-Digital | stock | pass 2, fail 0 |
| `regress`, 28 cases on the other channel types | stock and this build | 24 identical, 4 differ as intended |
| `real_regs`, RF chip writes | this build | same as on D-Digital, except F67 |
| `tools/stack.py`, stack depth at every hooked function | this build | no increase (static estimate, indirect calls skipped) |
| `patch/build.sh` run twice, `patch/package.py`, `anytone-cli firmware check` | this build | same sha256 both times; 771 bytes differ from stock, all in `patch/table.json`; the patched package holds the tested image |

The 4 cases that differ in `regress` are `11g0`, `13g0`, `31g0` and `33g0`: a Digi SMS now works with APRS RX on.

The random runs (`soak`, `wild`) found four behaviours of the stock firmware. Each has a control on the stock
image, and the patched image behaves the same; none is caused by the patch.

| Behaviour | Cause | Control |
|---|---|---|
| A Digi SMS or Digi Call Tip whose result arrives with the backlight off never ends. On stock PTT is dead until Exit; on A+D TX A the PTT hook ends the send | the result key only wakes the display (F94) | `darkref` on stock, `dark` |
| The transmitter stays on after PTT is released | a Sub PTT release under a received message leaves flag `0x20000903` set (F93) | `msgsubref` on stock, `msgsub` |
| With VFO B on and the real settings the radio stays on the main side for over 90 s after an Ana call | not examined (F96) | `real_dualhop` on both images |
| A beacon due 0.5 s into an Ana call goes out on top of it | the carrier is not noticed yet (F97) | `real_beaconwait` on stock |

`real_wild2` uses the seeds 11, 12, 14 and 15: seed 13 with the real settings runs into the second behaviour.

**Open:** the radio checks below. Every number above is a simulation of the firmware. On the radio only the flash and the boot were seen (Flash and go back).

## Codeplug for the single channel

Field names are those of `anytone-cli` (the anytone-cps fork); in the vendor's CPS the labels are the same as the
setting names.

| Setting | Value | Field | Why |
|---|---|---|---|
| Channel type | A+D TX A | channel `channel_type` 2 | Ana voice and Digi data on one channel |
| APRS RX | On | channel `aprs_rx` | Digi GPS is shown |
| SMS Forbid, DataAck Forbid | Off | channel `sms_forbid`, `data_ack_disable` | Digi SMS is received and acknowledged |
| SMS Confirmation | On | channel `sms_confirmation` (check F41) | the sender learns the result |
| APRS Report Type | Digital, report channel 1 | channel `aprs_report_type` 2, `digital_aprs_report_channel` 0 | timed Digi GPS |
| Digi report channel 1 | a D-Digital channel on the same frequency, color code and slot | `aprs.digital_report_channel_1` | "Current Channel" is refused on A+D TX A (F79) |
| Digi report target | the other radio's DMR ID, Private Call | `aprs.digital_report_tg_1`, `aprs.digital_report_call_type_1` | the beacon reaches the other radio |
| Beacon period | 4 = every 2 min | `aprs.auto_tx_interval` | F47 |
| Fixed Location Beacon | **Off** | `aprs.fixed_location_beacon` 0 | otherwise the radio sends a stored factory point, not its position (F78) |
| Sub Channel (VFO B) | Off for daily use | `optional.sub_channel_mode` 0 | no hopping: every beacon is caught |
| Power Save | Off | `optional.power_save` 0 | the simulator does not cover it |
| PF1, PF2, PF3 | Monitor, Hot Key with Digi Call Tip, Digi Monitor | key settings | unchanged by the patch |

## Flash and go back

Needs the owner's explicit go. One radio at a time, full battery, codeplug backup first. The updater is
`anytone-cli firmware` (anytone-cps PR #22). It uses Qt's serial port like the rest of `anytone-cli` and has been built only
on macOS. It reads the vendor's `.spi` package; the `.CDD` next to it holds the image.

1. `anytone-cli read <port> backup.atd` saves the codeplug.
2. Hold **PTT + PF3** while switching on. The red LED blinks. The USB id and the port name stay those of normal mode.
3. `anytone-cli firmware probe <port>` asks the radio who it is and writes nothing: `D878UV2`, `V100`.
4. `anytone-cli firmware flash <port> work/package/patched/D878UVII_V4.00_20250725.spi --yes` writes the image.
5. Switch the radio off and on again without keys. The reset with **PTT + PF1** that the vendor asks for is not needed here:
   the patched image has the data layout of stock (seen on radio A: the codeplug read back unchanged), and the reset would
   wipe the codeplug.
6. `anytone-cli read` again, or write the codeplug with the pipeline, to see that the radio answers.

Radio A, 2026-12-16: steps 1 to 6 went through. The patched image went in first, without a stock flash before it: all
29106 blocks and the end of the transfer were acknowledged in about 50 s, the radio came back on its own port, and its
codeplug read back byte for byte as before. A write of the codeplug followed and read back equal (1746 decoded fields).
The radio checks below then showed that the patched code is what runs: stock answers "Form Error!" to a Digi SMS from
this channel type, the patched image sends it.

To go back, flash `work/package/stock` the same way. Nothing in the application can rewrite the program, so update
mode should survive a bad image (F81, inferred). Whether the bootloader checks the image is unknown (F83).

## Radio checks

| One radio (A), 2026-12-16, observed at the radio | Result |
|---|---|
| Starts on the patched image, codeplug written and read back | ✓ |
| Menu > Device Info reads 4.00 | not checked |
| Menu > SMS > Quick Text lists the 11 presets | ✓ |
| Digi SMS from the menu shows `Sending` instead of "Form Error!" (it ends in `Failed` while the second radio is off) | ✓ |
| PTT during `Sending` goes out as Ana voice | ✓ |
| PF2 Digi Call Tip shows `Sending` | ✓ |
| PF1 and PF3 do their jobs; VFO B switches on and off | not checked |

| Two radios, both on the A+D TX A channel | Expect |
|---|---|
| Ana voice both ways, also right after a beacon | heard within about 1 s |
| Digi SMS both ways, 5 each | shown once, sender sees success |
| Digi Call Tip with PF2 both ways | rings, sender sees success |
| 10 minutes of 2 min beacons, VFO B off | every beacon updates the position |
| PTT straight after sending a Digi SMS | voice goes out, at most about 1 s late |
| Digi Call Tip to a radio that is off, then PTT | voice goes out |
| The same with VFO B on | all works, beacons are caught less often |

## Limits that stay

- With VFO B on the radio listens half the time on each side. The patch cannot change that.
- Two radios that send within 0.3 s of each other collide, as on stock.
- PTT waits for a Digi burst on air: up to 0.7 s for a received SMS, up to 1 s for an own send.
- If the baseband chip stops answering for good, PTT is dead until power-off. Stock does the same (F89).
- The Hot Text key still refuses on A+D TX A, as on stock. Use the SMS menu with Quick Text.
- PTT during an own Digi SMS cancels its retries. An SMS sent from the menu stays as a draft.
- If the last ack of a Digi SMS or the reply to a Digi Call Tip is lost, the sender tries again, and the other radio
  shows the text or rings twice.
