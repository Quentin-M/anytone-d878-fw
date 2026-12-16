@ One A+D TX A channel for everything, AT-D878UVII PLUS FW 4.00.
@ Placed at 0x080963D8 (unused uC/OS-II queue code). FUN_xxxxxxxx are stock functions, resolved by link_patch.py.
    .syntax unified
    .cpu cortex-m4
    .thumb
    .text

    .equ MAIN_CH,      0x200003dc   @ pointer to the main channel record
    .equ ACTIVE_CH,    0x200003e4   @ pointer to the active channel record
    .equ REPORT_CH,    0x20004938   @ report channel record, active during the timed Digi GPS TX
    .equ MAIN_SIDE,    0x20008160
    .equ ACTIVE_SIDE,  0x20000cb8
    .equ WORK_MODE,    0x2000fb48   @ 3 = A+D TX A
    .equ LIVE,         0x20001220   @ 0 idle, 1 Digi, 2 Digi hold, 3 Ana
    .equ HOLD,         0x20001144   @ 10 ms steps until live = 2 ends
    .equ STACK_STATE,  0x20012778   @ 0 idle, 1 RX, 2 TX
    .equ CHIP_MODE,    0x2001277a   @ mode the baseband chip has confirmed: 0x10 mixed, 4 Digi
    .equ CALL_TYPE,    0x2001277c   @ 2 / 0x13 voice, 4 data, 0x23 Digi Call Tip
    .equ APP_TYPE,     0x2000f64c   @ the same for the message the app layer is handling
    .equ DATA_MODE,    0x2000fe50   @ 1 M-SMS, 2 H-SMS, 3 Digi GPS, 4 DMR Standard
    .equ SMS_FORMAT,   0x200081f7
    .equ DIGI_SENDING, 0x20000b89   @ not 0 while one of our own Digi sends is pending
    .equ RETRIES_LEFT, 0x20000b43
    .equ RETRY_TIMER,  0x20000b40   @ 0.1 s steps, stops at 1
    .equ RF_ON,        0x200001b1
    .equ PTT_DOWN,     0x20000902
    .equ QUEUE_LEN,    0x20000d00   @ commands waiting for the DMR stack
    .equ SCREEN,       0x20000951   @ 0 main screen, 13 menu

@ P1a  int digi_send_allowed(void)      replaces 19 x BL FUN_0808521a
    .thumb_func
digi_send_allowed:
    ldr     r3, =MAIN_CH
    ldr     r3, [r3]
    ldrb    r3, [r3, #8]
    and     r3, r3, #3
    cmp     r3, #2                  @ A+D TX A?
    beq     1f
    b.w     FUN_0808521a            @ any other type: stock answer
1:  ldr     r3, =LIVE               @ refuse only while Ana voice is heard on the main side
    ldrb    r3, [r3]
    cmp     r3, #3
    bne     2f
    ldr     r3, =STACK_STATE
    ldrb    r3, [r3]
    cmp     r3, #1
    bne     2f
    ldr     r3, =MAIN_SIDE
    ldrb    r3, [r3]
    ldr     r2, =ACTIVE_SIDE
    ldrb    r2, [r2]
    cmp     r2, r3
    bne     2f
    movs    r0, #0
    bx      lr
2:  movs    r0, #1
    bx      lr

@ P1b  int hotkey_ready(void)           replaces BL FUN_080828b4 in the Digi Call Tip hot key
    .thumb_func
hotkey_ready:
    ldr     r3, =MAIN_CH
    ldr     r3, [r3]
    ldrb    r3, [r3, #8]
    and     r3, r3, #3
    cmp     r3, #2
    beq     1f
    b.w     FUN_080828b4
1:  movs    r0, #1
    bx      lr

@ P1c  int tx_start(int state, int type)    replaces BL FUN_0808944a in the command dequeue and in the delayed SMS ack, stack lock held
    .thumb_func
tx_start:
    cmp     r0, #2                  @ start a transmission?
    bne     9f
    ldr     r3, =WORK_MODE
    ldrb    r3, [r3]
    cmp     r3, #3                  @ on an A+D TX A channel?
    bne     9f
    cmp     r1, #7                  @ second ack of a received Digi SMS, 0.5 s after the first one
    bne     1f
    ldr     r3, =PTT_DOWN           @ never on top of our own Ana voice: the sender will repeat the SMS
    ldrb    r3, [r3]
    cbnz    r3, 3f
    ldr     r3, =RF_ON
    ldrb    r3, [r3]
    cbnz    r3, 3f
    b       2f
1:  cmp     r1, #0x23               @ Digi Call Tip
    beq     2f
    cmp     r1, #0x1a
    bhi     9f
    ldr     r3, =0x06600010         @ bit n = type n: 4 Digi SMS; 0x15 0x16 0x19 0x1a radio commands
    lsrs    r3, r1
    lsls    r3, r3, #31
    beq     9f
2:  push    {r0, r1, r4, lr}
    bl      FUN_080888ae            @ stock: live = 2 (Digi) with a 3 s hold
    pop.w   {r0, r1, r4, lr}
9:  b.w     FUN_0808944a
3:  movs    r0, #0
    bx      lr

@ P1e  void retry_due(void)             replaces BL FUN_08084d30 (repeat an unanswered Digi send) in the main loop
    .thumb_func
retry_due:
    ldr     r3, =WORK_MODE
    ldrb    r3, [r3]
    cmp     r3, #3
    bne     9f
    ldr     r3, =LIVE               @ Ana voice is being heard?
    ldrb    r3, [r3]
    cmp     r3, #3
    bne     9f
    ldr     r3, =STACK_STATE
    ldrb    r3, [r3]
    cmp     r3, #1
    bne     9f
    ldr     r3, =DIGI_SENDING
    ldrb    r3, [r3]
    cbz     r3, 9f
    ldr     r3, =RETRY_TIMER
    ldrh    r2, [r3]
    cmp     r2, #1                  @ a try is due
    bne     9f
    ldr     r2, =RETRIES_LEFT
    ldrb    r1, [r2]
    cmp     r1, #2                  @ the last one: stock reports the failure
    blo     9f
    subs    r1, #1                  @ use this try up without transmitting, next one in 7.5 s
    strb    r1, [r2]
    movs    r1, #75
    strh    r1, [r3]
    bx      lr
9:  b.w     FUN_08084d30

@ P1d  int burst_is_digi(void)          replaces BL FUN_080828b4 where the stack switches its own transmission off
@      int msg_is_digi(void)            replaces 2 x BL FUN_080828b4 in the message handler of the app layer
@      Stock asks "is the radio live Digi?", but live is already 0 once an SMS ack was loaded or received.
    .thumb_func
burst_is_digi:
    ldr     r2, =CALL_TYPE
    ldr     r3, =WORK_MODE
    ldrb    r3, [r3]
    cmp     r3, #3
    bne     1f
    ldrb    r3, [r2]
    cmp     r3, #7                  @ second ack of a Digi SMS, or
    it      ne
    cmpne   r3, #0x17               @ reply to a Digi Call Tip: nothing more to come,
    bne     1f
    ldr     r3, =HOLD               @ so listen for Ana voice again after 0.2 s instead of 3 s
    movs    r0, #20
    str     r0, [r3]
    b       1f
    .thumb_func
msg_is_digi:
    ldr     r2, =APP_TYPE
1:  ldr     r3, =ACTIVE_CH
    ldr     r3, [r3]
    ldrb    r3, [r3, #8]
    and     r3, r3, #3
    cmp     r3, #2
    bne     2f
    ldrb    r2, [r2]
    cmp     r2, #4                  @ 2 and 0x13 are voice, everything from 4 on is a Digi data message
    blo     2f
    cmp     r2, #0x13
    beq     2f
    movs    r0, #1
    bx      lr
2:  b.w     FUN_080828b4

@ P2   int rx_route(uint8_t *header)    replaces BL FUN_0808f02a in the frame handler, stack lock held
    .thumb_func
rx_route:
    push    {r4, lr}
    mov     r4, r0
    ldr     r3, =DIGI_SENDING       @ waiting for the answer to our own send: keep its mode
    ldrb    r3, [r3]
    cbnz    r3, 9f
    ldr     r3, =ACTIVE_CH
    ldr     r3, [r3]
    ldr     r2, =REPORT_CH
    cmp     r3, r2
    beq     9f
    ldrb    r0, [r4]
    and     r0, r0, #0x0f           @ DPF
    ldrb    r1, [r4, #1]
    lsrs    r1, r1, #4              @ SAP
    cmp     r0, #13                 @ short data
    beq     2f
    subs    r0, #2
    cmp     r0, #1
    bhi     9f                      @ neither unconfirmed (2) nor confirmed (3) data
    cmp     r1, #4                  @ IP data = Digi SMS
    beq     3f
    cmp     r1, #3                  @ AnyTone Digi GPS
    bne     9f
    ldrb    r3, [r3, #0x21]
    lsls    r3, r3, #26             @ bit 5: Digi APRS RX is on for this channel
    bpl     9f
    movs    r0, #3
    b       4f
2:  cmp     r1, #10                 @ Digi H-SMS
    bne     9f
3:  ldr     r3, =SMS_FORMAT         @ 0 1 2 3 -> data mode 1 2 4 4, as FUN_0808407a
    ldrb    r0, [r3]
    adds    r0, #1
    cmp     r0, #3
    it      hs
    movhs   r0, #4
4:  ldr     r3, =DATA_MODE
    ldrb    r1, [r3]
    cmp     r0, r1
    beq     9f
    strb    r0, [r3]
    movs    r0, #0x21
    bl      FUN_080882b2            @ stock: derive the parse flags and payload offset from the mode
9:  mov     r0, r4
    pop.w   {r4, lr}
    b.w     FUN_0808f02a

@ P3d  void ptt_first(void)             replaces BL FUN_08062958 in the PTT-down handler (key task, the main loop waits for it)
@      Stock ignores PTT while one of our own Digi sends is pending: up to 37 s, and for good when the answer comes while PTT is held.
    .thumb_func
ptt_first:
    push    {r4, lr}
    ldr     r3, =MAIN_CH
    ldr     r3, [r3]
    ldrb    r3, [r3, #8]
    and     r3, r3, #3
    cmp     r3, #2
    bne     9f
    ldr     r3, =DIGI_SENDING
    ldrb    r3, [r3]
    cbz     r3, 9f
    mov.w   r4, #300                @ 3 s at most
1:  ldr     r3, =QUEUE_LEN          @ let a burst that has started finish
    ldrb    r3, [r3]
    ldr     r2, =RF_ON
    ldrb    r2, [r2]
    orrs    r3, r2
    ldr     r2, =STACK_STATE
    ldrb    r2, [r2]
    cmp     r2, #2
    it      eq
    moveq   r3, #1
    cbz     r3, 2f
    movs    r0, #2
    bl      FUN_08097510            @ 10 ms
    subs    r4, #1
    bne     1b
2:  ldr     r3, =SCREEN
    ldrb    r3, [r3]
    cmp     r3, #13
    beq     3f
    bl      FUN_0805b6d2            @ stock: Exit key on the main screen
    b       9f
3:  bl      FUN_0805bfc4            @ stock: Exit key on the "Sending" page, keeps an unanswered Digi SMS as a draft
9:  pop.w   {r4, lr}
    b.w     FUN_08062958

@ P3a  int ptt_voice(void)              replaces 2 x BL FUN_080828b4 in the PTT handler
    .thumb_func
ptt_voice:
    push    {r4, lr}
    ldr     r3, =ACTIVE_CH
    ldr     r3, [r3]
    ldrb    r3, [r3, #8]
    and     r3, r3, #3
    cmp     r3, #2
    beq     1f
    pop.w   {r4, lr}
    b.w     FUN_080828b4
1:  mov.w   r4, #300                @ 3 s at most
2:  ldr     r3, =LIVE
    ldrb    r3, [r3]
    subs    r3, #1
    cmp     r3, #1
    bhi     8f                      @ 0 idle or 3 Ana
    ldr     r3, =STACK_STATE
    ldrb    r3, [r3]
    cmp     r3, #1                  @ a Digi signal is on air
    bne     3f
    ldr     r3, =CALL_TYPE
    ldrb    r3, [r3]
    cmp     r3, #2                  @ Digi voice: do not wait for it
    beq     3f
    cmp     r3, #0x13
    beq     3f
    subs    r4, #1
    beq     3f
    movs    r0, #2
    bl      FUN_08097510            @ 10 ms: let the Digi GPS or SMS burst finish
    b       2b
3:  bl      FUN_0808cd78            @ stock: live = 0
    movs    r0, #0x10
    bl      FUN_0805a424            @ stock: back to mixed, wait until the chip confirms (it gives up after 10 s)
    b       9f                      @ then talk in any case, as stock does
8:  ldr     r3, =CHIP_MODE          @ a cancelled Digi send leaves live = 0 with the chip still in Digi
    ldrb    r3, [r3]
    cmp     r3, #0x10
    bne     3b
9:  movs    r0, #0                  @ the PTT of an A+D TX A channel is always Ana voice
    pop     {r4, pc}

@ P3c  int ana_carrier(void)            replaces BL FUN_080828b4 where a carrier without Digi sync has lasted 0.36 s
@      Stock on a live = 1 or 2 channel closes the receiver once more and waits for the chip to report the carrier again.
    .thumb_func
ana_carrier:
    ldr     r3, =ACTIVE_CH
    ldr     r3, [r3]
    ldrb    r3, [r3, #8]
    and     r3, r3, #3
    cmp     r3, #2
    beq     1f
    b.w     FUN_080828b4
1:  ldr     r3, =LIVE
    movs    r0, #3                  @ Ana voice, as FUN_0808b18e sets it a moment later
    strb    r0, [r3]
    movs    r0, #0                  @ open the speaker now
    bx      lr

@ P3b  void rx_live(void)               replaces 2 x BL FUN_0808b0d4 in the receive handler, stack lock held
    .thumb_func
rx_live:
    ldr     r3, =WORK_MODE
    ldrb    r3, [r3]
    cmp     r3, #3
    bne     1f
    ldr     r3, =PTT_DOWN           @ a burst that starts while PTT is down must not turn the TX to Digi
    ldrb    r3, [r3]
    cbnz    r3, 2f
1:  b.w     FUN_0808b0d4
2:  bx      lr

    .ltorg
