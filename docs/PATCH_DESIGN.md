# One A+D TX A channel for everything: patch design

AT-D878UVII PLUS, firmware 4.00. Written for an agent that has only this repository.

## Verdict

Both limits are firmware choices, and the hardware supports the fix. One A+D TX A channel on a single
VFO can send and receive Ana voice, Digi SMS, Digi GPS and Digi Call Tip. The patch is written and runs
in the simulator. **It has never been flashed.**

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
| 1 | `./setup.sh <vendor zip>` | stock sha256 ends `71afeeb`, about 3125 functions |
| 2 | `sh patch/build.sh` | `34 changes`, patched sha256 `98cd171c9bec15e46f36c5f04a5bf65d163c7501f7433daabe06b3c4528eb0d3`, `suspicious: 0` |
| 3 | `bench/par.py stock red` | fails: this is what the patch adds |
| 4 | `bench/par.py work/fw400_patched.bin all` | `fail=0` |
| 5 | `bench/par.py work/fw400_patched.bin real` (needs `work/settings.bin`) | `fail=0` |
| 6 | `bench/run.sh <image> regress` on both images, then `bench/compare_log.py` | only the `g` cases of types 1 and 3 differ: Digi SMS now works with APRS RX on |
| 7 | `python3 patch/package.py` | every changed byte is in `patch/table.json` |
| 8 | Codeplug changes (below) | **owner's go needed** |
| 9 | Flash one radio, then the one-radio checks | **owner's go needed**, owner at the radio |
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
| `ptt_voice` | `0x08096598` | PTT is always Ana. Let a Digi data burst on air finish (3 s at most), then make sure the baseband chip has confirmed mixed mode (`0x2001277a` = 0x10) before the RF opens. The live state alone is not enough: cancelling a send leaves it at 0 with the chip still in Digi. |
| `ana_carrier` | `0x080965F4` | 0.36 s of carrier without Digi sync is Ana voice: open the speaker now, also during a Digi hold. |
| `rx_live` | `0x08096610` | A burst that begins while PTT is down must not turn the transmission to Digi. |

`rx_route` also acts on D-Digital and D+A TX D, so those channels receive Digi SMS with APRS RX on too.

Rules for any change: hooks follow the ARM calling convention and may clobber only r0 to r3; they run
inside stock locks, so they take none; only `ptt_first` and `ptt_voice` may sleep. Rebuild, run
`python3 patch/doc_table.py`, then repeat steps 2 to 7.

## Change table

Code block: 1 change at `0x080963D8`, 676 bytes. Redirected calls, 33 of them, from `patch/table.json`:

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
| `0x080848E0` | `ana_carrier` | `FUN_080828b4` | `fdf7e8ff` | `11f088fe` |
| `0x0808B64E` | `rx_live` | `FUN_0808b0d4` | `fff741fd` | `0af0dfff` |
| `0x0808B702` | `rx_live` | `FUN_0808b0d4` | `fff7e7fc` | `0af085ff` |

## Proof

The simulator runs two radios with the real firmware code. Modelled, not real: the baseband chip, the RF
chip, the air, the keys' electrical side, the display and the external flash. The carrier report delay is set
to 50 ms, the value at which the stock image behaves consistently (F75).

| Check | Image | Result |
|---|---|---|
| `pttsend`: PTT during an own send, 70 press times | this build | 70 of 70 talk on the first press, at most 0.97 s late |
| `all` without `pttsend`, `cut*` and `soak*` | previous build, without `ptt_first` | pass 211, fail 0 |
| `real` suite, 20 scenarios | previous build | pass 166, fail 0 |
| `regress`, 28 cases on the other channel types | previous build | 24 identical to stock, 4 differ as intended |
| `real_keys`, `real_subptt`, `real_mainswitch` | previous build | all pass: PF1 Monitor, PF2 Digi Call Tip, PF3 Digital Monitor, P1, Sub PTT |
| `regs`, RF chip writes | previous build | same as on D-Digital, except two pin writes while an ack waits |
| `tools/stack.py`, stack depth at every hooked function | this build | no increase (static estimate, indirect calls skipped) |
| `soak1`, `soak2` | previous build | **failed**: found the dead PTT that `ptt_first` fixes |

**Open before flashing:** steps 4, 5 and 6 on this build, including `soak1` to `soak4` and the `cut*` scenarios.

## Codeplug for the single channel

| Setting | Value | Why |
|---|---|---|
| Home channel type | A+D TX A | Ana voice and Digi data on one channel |
| APRS RX | On | Digi GPS is shown |
| SMS Forbid, DataAck Forbid | Off | Digi SMS is received and acknowledged |
| SMS confirmation | On | the sender learns the result |
| APRS report type | Digital, slot pointing to a D-Digital channel on the same frequency | "Current Channel" is refused on A+D TX A (F79) |
| Fixed Location Beacon | **Off** | otherwise the radio sends a stored factory point instead of its position (F78) |
| Sub Channel (VFO B) | Off for daily use | no hopping: every beacon is caught |
| PF1, PF2, PF3 | Monitor, Hot Key with Digi Call Tip, Digital Monitor | unchanged by the patch |

## Flash and go back

Needs the owner's explicit go. One radio at a time, full battery, codeplug backup first.

1. In the radio menu turn GPS and APRS off, so it does not transmit on the cable.
2. Hold **PTT + PF3** while switching on. The red LED blinks.
3. CPS > Tool > Firmware and Icon Update, open `work/package/patched/*.spi`, Write.
4. Hold **PTT + PF1** while switching on, confirm the reset, set the date, reload the codeplug.

To go back, do the same with `work/package/stock`. Nothing in the application can rewrite the program, so update
mode should survive a bad image (F81, inferred). Whether the bootloader checks the image is unknown (F83).
Never enter the mode with # + the orange key: that is the baseband chip's update mode (F84).

## Radio checks

One radio: it starts; the version reads 4.00; PTT sends Ana; the Digi SMS menu sends instead of "Form Error!";
PF1, PF2 and PF3 do their jobs; VFO B switches on and off.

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
- PTT during an own Digi SMS cancels its retries. An SMS sent from the menu stays as a draft.
- If the last ack of a Digi SMS or the reply to a Digi Call Tip is lost, the sender tries again, and the other radio
  shows the text or rings twice.
