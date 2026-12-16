// Runs the real AT-D878UVII PLUS FW 4.00 code of one or two radios in Ghidra's emulator, stock or patched.
// args: <image.bin|stock> <stock.bin> <ram_init.bin> <scenario[,scenario...]> [v]
//
// Real: protocol stack, RTOS-task bodies, the 10 ms main loop, menu, beacon scheduler, PTT handler, VFO A/B alternation.
// Simulated: OS calls, delays, baseband chip, RF chip, SPI flash, screen, the air between the radios.
import ghidra.app.script.GhidraScript;
import ghidra.pcode.emu.PcodeMachine.SwiMode;
import ghidra.pcode.emu.jit.*;
import ghidra.pcode.exec.*;
import ghidra.pcode.exec.PcodeExecutorStatePiece.Reason;
import ghidra.pcode.utils.Utils;
import ghidra.program.model.address.*;
import ghidra.program.model.lang.*;
import java.lang.invoke.MethodHandles;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

public class FwBench extends GhidraScript {
    static final long FLASH = 0x08004000L, RAM = 0x20000000L, RET = 0x1FFF0000L, EXIT = -0x7777L;
    static final int RAMSZ = 0x18000;
    // firmware RAM
    static final long MAIN = 0x200003dcL, ACTIVE = 0x200003e4L, CH_A = 0x200049b8L, CH_B = 0x20004a38L, REPORT = 0x20004938L, MAIN_SIDE = 0x20008160L, SUB_ON = 0x20008161L,
        ACTIVE_SIDE = 0x20000cb8L, WORK_MODE = 0x2000fb48L, REQUESTED = 0x2000fb49L, CONFIRMED = 0x2001277aL, LIVE = 0x20001220L, HOLD = 0x20001144L, STATE = 0x20012778L, PHASE = 0x2001277bL, TYPE = 0x2001277cL,
        DATA_MODE = 0x2000fe50L, SMS_FORMAT = 0x200081f7L, SENDING = 0x20000b89L, RETRIES = 0x20000b43L, RF_ON = 0x200001b1L, REFUSED = 0x20000d96L, SCREEN = 0x20000951L, ANA_AUDIO = 0x2000003eL, RX_TEXT = 0x200082f8L, RX_POS = 0x2000ab4aL;

    interface Hook { Long at(Radio r) throws Exception; }   // value for r0, EXIT = leave the current call, null = run the real code
    interface Script { void run(Radio r) throws Exception; }

    /** What the codeplug would hold. Types: 0 A-Analog, 1 D-Digital, 2 A+D TX A, 3 D+A TX D. */
    static class Cfg {
        int type = 2, subType = -1, freq = 0x14550000, subFreq = 0x43550000, smsFormat = 0, own = 1234501, peer = 1234502; boolean aprs = true, subAprs = false, confirm = true, tone = true; int digiMonitor = -1;
        Cfg type(int t) { type = t; return this; } Cfg aprs(boolean b) { aprs = b; return this; } Cfg sub(int t) { subType = t; return this; } Cfg subAprs(boolean b) { subAprs = b; return this; }
        Cfg format(int f) { smsFormat = f; return this; } Cfg ids(int o, int p) { own = o; peer = p; return this; } Cfg confirm(boolean c) { confirm = c; return this; } Cfg freq(int f) { freq = f; return this; } Cfg digiMonitor(int m) { digiMonitor = m; return this; } Cfg tone(boolean b) { tone = b; return this; }
    }

    class Radio {
        Thread thread; final String name; final JitPcodeEmulator m; final JitPcodeThread t; final AddressSpace cs; final TreeMap<Long, Hook> hooks = new TreeMap<>();
        final Map<String, ghidra.program.model.lang.Register> regs = new HashMap<>(); final RegisterValue thumb; final Language lang;
        final List<String> log = new ArrayList<>(), events = new ArrayList<>(); final Map<Long, Integer> sem = new HashMap<>(); final Map<Long, byte[]> spi = new HashMap<>();
        Cfg cfg; World air; long tick5; int depth, nextEvent; boolean inStack, inTimer, running; volatile long lastHook; volatile boolean inRun; String hotText; byte[] report;
        record Ev(long at, int flag, byte[] data) { }
        final ArrayDeque<Ev> chip = new ArrayDeque<>();
        boolean ana; boolean anaPath, inRf; long anaSince; final List<String> rfLog = new ArrayList<>(); int audio, chipMode, wantMode, lastSide, flips, refused; long modeAt, deafTo, limit; final Map<String, Long> waits = new TreeMap<>(); final long[] sideTicks = new long[2]; final List<Integer> txFreqs = new ArrayList<>(); String lastZ = ""; long stuckSince;

        Radio(String n, byte[] image) throws Exception {
            name = n; lang = currentProgram.getLanguage(); cs = lang.getDefaultSpace();
            m = new JitPcodeEmulator(lang, new JitConfiguration(), MethodHandles.lookup()); t = m.newThread();
            thumb = new RegisterValue(lang.getRegister("TMode"), BigInteger.ONE);
            mem(FLASH, image); mem(RET, new byte[16]); m.addBreakpoint(cs.getAddress(RET), "1:1");
            hooks();
        }

        // ---------- registers, memory, calls ----------
        ghidra.program.model.lang.Register R(String r) { return regs.computeIfAbsent(r, k -> lang.getRegister(k)); }
        void reg(String r, long v) { var R = R(r); t.getState().setVar(R, Utils.longToBytes(v, R.getNumBytes(), false)); }
        long reg(String r) { var R = R(r); return Utils.bytesToLong(t.getState().getVar(R, Reason.INSPECT), R.getNumBytes(), false) & 0xffffffffL; }
        void pc(long v) { t.overrideCounter(cs.getAddress(v & ~1L)); t.overrideContext(thumb); reg("ISAModeSwitch", 1); reg("TB", 1); }
        long pc() { return t.getCounter().getOffset(); }
        byte[] mem(long a, int n) { return m.getSharedState().getVar(cs, a, n, false, Reason.INSPECT); }
        void mem(long a, byte[] d) { m.getSharedState().setVar(cs, a, d.length, false, d); }
        int b(long a) { return mem(a, 1)[0] & 0xff; }
        int h(long a) { byte[] x = mem(a, 2); return (x[0] & 0xff) | (x[1] & 0xff) << 8; }
        long w(long a) { return Utils.bytesToLong(mem(a, 4), 4, false) & 0xffffffffL; }
        void b(long a, int v) { mem(a, new byte[]{(byte) v}); }
        void h(long a, int v) { mem(a, new byte[]{(byte) v, (byte) (v >> 8)}); }
        void w(long a, long v) { mem(a, Utils.longToBytes(v, 4, false)); }
        void hook(long a, Hook hk) { if (hooks.put(a, hk) == null) m.addBreakpoint(cs.getAddress(a), "1:1"); }
        void ret(long a, long v) { hook(a, r -> v); }
        final String[] SAVED = {"r0","r1","r2","r3","r4","r5","r6","r7","r8","r9","r10","r11","r12","sp","lr","NG","ZR","CY","OV"};
        long call(long addr, long... args) throws Exception {
            long[] sv = new long[SAVED.length]; for (int i = 0; i < sv.length; i++) sv[i] = reg(SAVED[i]);
            long pc0 = t.getCounter() == null ? RET : pc(), s = (sv[13] - 0x80) & ~7L;
            for (int i = 4; i < args.length; i++) w(s + (i - 4) * 4L, args[i]);
            reg("sp", s); for (int i = 0; i < 4 && i < args.length; i++) reg("r" + i, args[i]);
            reg("lr", RET | 1); pc(addr); depth++;
            try {
                while (true) {
                    lastHook = System.currentTimeMillis(); inRun = true;
                    try { t.run(); throw new Exception("stuck loop at " + Long.toHexString(pc())); }
                    catch (InterruptPcodeExecutionException e) { inRun = false; if (t.getFrame() != null) t.dropInstruction(); }
                    catch (Exception e) { inRun = false; throw new Exception(name + " stopped at " + Long.toHexString(pc()) + " lr " + Long.toHexString(reg("lr")) + " depth " + depth + ": " + e, e); }
                    long pc = pc(); if (pc == RET) break;
                    Hook hk = hooks.get(pc); if (hk == null) throw new Exception("no hook at " + Long.toHexString(pc));
                    long lr = reg("lr"); Long r = hk.at(this);
                    if (r != null && r == EXIT) { pc(RET); break; }
                    if (r != null) { reg("r0", r); pc(lr); }
                    else { pc(pc); m.setSoftwareInterruptMode(SwiMode.IGNORE_ALL); t.stepInstruction(); m.setSoftwareInterruptMode(SwiMode.ACTIVE); }
                }
                long r0 = reg("r0"); for (int i = 0; i < sv.length; i++) reg(SAVED[i], sv[i]); pc(pc0); return r0;
            } finally { depth--; }
        }

        // ---------- log ----------
        double now() { return tick5 * 0.005; }
        void say(String s) { String x = String.format("%s %8.3fs %s", name, now(), s); log.add(x); if (verbose) println(x); }
        record Mark(double t, String e) { }
        final List<Mark> marks = new ArrayList<>();
        void event(String e) { events.add(e); marks.add(new Mark(now(), e)); }
        double when(String e, double from) { for (Mark k : marks) if (k.t >= from - 1e-9 && k.e.equals(e)) return k.t; return -1; }
        String state() { return String.format("type=%d wm=%d conf=%x live=%d st=%x ph=%d t=%x mode=%d b89=%d retry=%d q=%d hold=%d side=%d", b(w(ACTIVE) + 8) & 3, b(WORK_MODE), b(CONFIRMED), b(LIVE),
            b(STATE), b(PHASE), b(TYPE), b(DATA_MODE), b(SENDING), b(RETRIES), b(0x20000d00L), h(HOLD), b(ACTIVE_SIDE)); }
        boolean digi() { int type = b(w(ACTIVE) + 8) & 3, live = b(LIVE), wm = b(WORK_MODE); return type == 1 || (type != 0 && ((wm == 4 && live == 0) || live == 1 || live == 2)); }
        int freq() { byte[] f = mem(w(ACTIVE), 4); return (f[0] & 0xff) << 24 | (f[1] & 0xff) << 16 | (f[2] & 0xff) << 8 | f[3] & 0xff; }

        // ---------- simulated hardware ----------
        void hooks() {
            hook(0x08096af6L, r -> { long s = r.reg("r0"); if (r.signalSem(s)) { r.b(r.reg("r2"), 0); return 0L; } int c = r.sem.getOrDefault(s, 1); if (c <= 0) throw new Exception("DEADLOCK: lock " + Long.toHexString(s) + " taken twice, lr " + Long.toHexString(r.reg("lr"))); r.sem.put(s, c - 1); r.b(r.reg("r2"), 0); return 0L; });
            hook(0x08096c54L, r -> { long s = r.reg("r0"); if (r.signalSem(s)) return 0L; r.sem.put(s, Math.min(1, r.sem.getOrDefault(s, 1) + 1)); return 0L; });
            ret(0x080962b4L, 0); ret(0x08095bc8L, 0); ret(0x08095e48L, 0); ret(0x08007dc2L, 0);
            hook(0x08097510L, r -> { if (r.limit < Long.MAX_VALUE) r.waits.merge(String.format("%x", r.reg("lr") - 5), (long) (int) r.reg("r0"), Long::sum); r.sleep5((int) r.reg("r0")); return 0L; });
            hook(0x08007e08L, r -> { r.sleep5(Math.max(1, (int) r.reg("r0") / 5)); return 0L; });
            hook(0x08029dacL, r -> EXIT);                                                                     // end of one pass of the main loop
            hook(0x0805c7d8L, r -> { if (r.nextEvent < 0) return EXIT; long v = r.nextEvent; r.nextEvent = -1; r.b(0x20000bd8L, 0); return v; });
            // SPI flash: 0xFF unless written before
            hook(0x0807b0e8L, r -> { long adr = r.reg("r0"), buf = r.reg("r1"); int n = (int) r.reg("r2"); byte[] d = new byte[n]; Arrays.fill(d, (byte) 0xff);
                for (var e : r.spi.entrySet()) for (int i = 0; i < e.getValue().length; i++) { long x = e.getKey() + i - adr; if (x >= 0 && x < n) d[(int) x] = e.getValue()[i]; }
                r.mem(buf, d); return 0L; });
            hook(0x0807ae6cL, r -> { r.spi.put(r.reg("r0"), r.mem(r.reg("r1"), (int) r.reg("r2"))); return 0L; });
            ret(0x0807ab68L, 0); ret(0x080212a4L, 0); ret(0x08021282L, 0);
            hook(0x080227ceL, r -> { r.mem(r.reg("r1"), r.report); return 0L; });                              // channel loader: only the report channel is loaded here
            hook(0x080437deL, r -> { r.mem(r.reg("r1"), Arrays.copyOf(r.spi.get(0x2680000L), (int) r.reg("r2"))); return 0L; });
            hook(0x0805ab18L, r -> { byte[] x = new byte[201], s = r.hotText.getBytes("US-ASCII"); System.arraycopy(s, 0, x, 0, s.length); r.mem(r.reg("r2"), x); return 0L; });
            // baseband chip
            hook(0x08087902L, r -> { int n = r.b(0x2000fa38L); if (chipTrace) r.chipWrite(n); for (int i = 0; i < n; i++) if (r.b(0x2000fa3aL + i) == 0x10) { r.wantMode = r.b(r.w(0x2000fa58L + 4L * i)); r.modeAt = r.tick5 + 2L * chipLag; r.say("chip mode <- " + Integer.toHexString(r.wantMode)); r.modeReady(); } r.b(0x2000fa38L, 0); return r.reg("r0"); });
            hook(0x08085b6cL, r -> { if (r.reg("r0") == 0x10) { for (long us = r.reg("r3"); !r.modeReady(); us -= 5000) { if (us < 5000) return 0L; r.sleep5(1); } }      // the answer to a mode change: the firmware polls for 50 us, or waits up to 50 ms
                r.mem(r.reg("r1"), new byte[Math.max(1, (int) r.reg("r2"))]); return 3L; });
            hook(0x08085b3eL, r -> { r.chipPoll(); return r.w(0x200011c0L) != 0 ? 1L : 0L; });
            hook(0x08087bfaL, r -> { long f = r.reg("r0"); byte[] d = r.mem(f, r.b(f + 1) + 2); r.say("TX frame " + hex(d)); if (chipTrace && (d[0] & 0xf) != 7 && (d[0] & 0xf) != 8) r.chipSnap("burst type " + Integer.toHexString(r.b(TYPE)) + " frame " + Integer.toHexString(d[0] & 0xf)); if (r.air != null) r.air.frame(r, d); return 4L; });
            hook(0x080887b6L, r -> { if (reRaise && r.air != null) r.air.rearm(r); return null; });            // RX re-armed: the chip looks for a carrier again
            // RF chip: PLL locked, signal strength and squelch from the simulated air
            hook(0x0807a73eL, r -> { int g = (int) r.reg("r0"); boolean on = r.air != null && r.air.hears(r); return g == 0x0d ? 0x8000L : g == 0x1b ? (on ? 200L : 5L) << 8 : g == 0x1c ? (on ? 1L : 0L) | (on && r.air.tone(r) ? 0x80L : 0L) : g == 0x21 ? 0x0fL : 0L; });
            hook(0x0807a700L, r -> { if (rfTrace) r.rfLog.add(String.format("%02x=%04x", r.reg("r0") & 0x7f, r.reg("r1") & 0xffff)); return 0L; });
            if (rfTrace) { hook(0x08005912L, r -> { if (r.inRf) r.rfLog.add(String.format("set %x.%x", r.reg("r0"), r.reg("r1"))); return null; }); hook(0x08005916L, r -> { if (r.inRf) r.rfLog.add(String.format("clr %x.%x", r.reg("r0"), r.reg("r1"))); return null; }); }
            hook(0x08060e64L, r -> { if (r.inRf) return null; if (rfTrace) r.rfCall(0x08060e64L, "TX on"); r.rf(true); return 0L; });
            hook(0x08060290L, r -> { if (r.inRf) return null; int c = r.b(0x20000bedL); if (rfTrace) r.rfCall(0x08060290L, "code " + c); if (c == 4 || c == 5 || c == 9 || c == 10) r.rf(false); return 0L; });
            hook(0x0806177eL, r -> { int c = (int) r.reg("r0"); if (rfTrace && c != 0) { r.b(0x20000bedL, c); r.rfCall(c < 0xe ? 0x08060290L : 0x08060e64L, "code " + c); r.b(0x20000bedL, 0); } if (verbose) r.say("      RF code " + Integer.toHexString(c) + " from " + Long.toHexString(r.reg("lr") - 5) + " 3a=" + r.b(0x2000003aL) + " 3e=" + r.b(0x2000003eL) + " digi=" + r.digi()); boolean had = r.anaPath; r.anaPath = c == 2 && r.b(0x2000003aL) != 0 && !r.digi() || c == 1 && r.anaPath; if (r.anaPath && !had && r.air != null) r.anaSince = r.air.now; if (c == 1 || c == 2) return 0L; if (c == 4 && r.air != null) r.air.rearm(r); if (c == 0xe || c == 0x12) r.rf(true); if (c == 4 || c == 5 || c == 9) r.rf(false); return 0L; });
            if (verbose) for (long f : new long[]{0x0808d104L, 0x0808cd78L, 0x080888aeL, 0x08089ff4L, 0x08066bd4L, 0x0808aac4L, 0x0808aa36L, 0x08084a68L}) hook(f, r -> { r.say("      call " + Long.toHexString(f) + "(" + r.reg("r0") + ") from " + Long.toHexString(r.reg("lr") - 5) + " live=" + r.b(LIVE)); return null; });
            hook(0x0807c618L, r -> { r.broken("the firmware reboots itself, lr " + Long.toHexString(r.reg("lr")) + ", refused commands " + r.b(REFUSED)); return 0L; });   // watchdog start = reboot; FUN_08066c96 does it after 10 refusals
            // screen, popups, tones
            ret(0x08042828L, 0); ret(0x08009e40L, 0); ret(0x0807b1e2L, 0); ret(0x0807b21eL, 0); ret(0x0807b1acL, 0);
            hook(0x080100e8L, r -> { r.say("popup " + Long.toHexString(r.reg("r0"))); r.event("popup" + Long.toHexString(r.reg("r0"))); return 0L; });
            hook(0x08045c32L, r -> { r.say("menu: not allowed"); r.event("refused"); return 0L; });
            hook(0x0805b628L, r -> { r.result(); return null; }); hook(0x0805bc8cL, r -> { r.result(); return null; });
            hook(0x08070734L, r -> { r.say("POSITION from " + hex(r.mem(r.reg("r0"), 4))); r.event("position"); return null; });
        }
        // ---------- what the baseband chip is told: parameter number -> last value, sizes as in FUN_080873d6 ----------
        final TreeMap<Integer, String> chipReg = new TreeMap<>(); final Map<String, TreeMap<Integer, String>> chipSnaps = new LinkedHashMap<>();
        void chipWrite(int n) { int kind = b(0x2000fa34L) & 0x7f; if ((kind & 0x20) != 0) return;
            for (int i = 0; i < n; i++) { int id = b(0x2000fa3aL + i); long at = w(0x2000fa58L + 4L * i); int size = kind == 0x40 ? 5 : (b(0x080de4c7L + 2L * id) - 1) & 0xff;
                if (id == 1 && kind != 0x40) { int c = b(at), d = b(at + 1); size = c == 0xff ? 2 : c == 0xfe ? ((d & 0xa0) == 0x80 ? (d & 0x1f) * 4 + 8 : (d & 0xa0) == 0xa0 ? (d & 0x1f) * 6 + 4 : (d & 0x20) != 0 ? 34 : size) : size; }
                if (size > 64) size = 64; chipReg.put(kind << 8 | id, hex(mem(at, size))); } }
        void chipSnap(String what) { String k = what; for (int i = 2; chipSnaps.containsKey(k); i++) k = what + " #" + i; chipSnaps.put(k, new TreeMap<>(chipReg)); }
        boolean modeReady() { if (wantMode >= 0 && tick5 >= modeAt && tick5 >= deafTo) { chipMode = wantMode; wantMode = -1; } return wantMode < 0; }
        /** A chip event is delivered once the firmware has cleared the previous one with the same flag; events with other flags do not wait for it. */
        void chipPoll() { long held = 0;
            for (Iterator<Ev> it = chip.iterator(); it.hasNext(); ) { Ev e = it.next(); if (e.at > tick5) break; long c0 = w(0x200011c0L);
                if (((held | c0) & e.flag) != 0) { held |= e.flag; continue; }
                it.remove();
                if (e.flag == 1) b(0x2000f76dL, e.data[0]); else if (e.flag == 2) b(0x2000f76eL, e.data[0]); else if (e.flag == 0x8000) b(0x2000f792L, e.data[0]); else if (e.flag == 0x40) { mem(0x2000f793L, e.data); b(0x2000f7b6L, 1); }
                w(0x200011c0L, c0 | e.flag); } }
        void ev(int flag, int... d) { byte[] x = new byte[d.length]; for (int i = 0; i < x.length; i++) x[i] = (byte) d[i]; chip.add(new Ev(tick5, flag, x)); }
        void rf(boolean on) {
            boolean was = b(RF_ON) != 0; if (on) anaPath = false; b(RF_ON, on ? 1 : 0); if (on == was) return;
            int ty = b(TYPE), cf = b(CONFIRMED); boolean d = on && digi(), report = w(ACTIVE) == REPORT; int ch = b(w(ACTIVE) + 8) & 3;
            if (on) ana = !d; else ana = false;
            if (on) txFreqs.add(freq());
            String what = !on ? "RF OFF" : d ? ((ty == 2 || ty == 0x13) ? "TX DIGI VOICE" : "TX DIGI DATA " + Integer.toHexString(ty)) : "TX ANA VOICE";
            say(what + " conf=" + Integer.toHexString(cf) + " live=" + b(LIVE) + " freq=" + Integer.toHexString(freq()));
            event(!on ? "off" : d ? (ty == 2 || ty == 0x13 ? "digiVoice" : "data" + Integer.toHexString(ty)) : "anaVoice");
            if (on && ch == 2 && d && (ty == 2 || ty == 0x13 || ty == 0)) broken("Digi voice on an A+D TX A channel");
            if (on && ch == 2 && !d && cf != 0x10) broken("Ana voice while the chip is not in mixed mode: " + Integer.toHexString(cf));
        }
        /** Runs the firmware's own RF set-up code and records every register it writes. */
        void rfCall(long fn, String what) throws Exception { rfLog.add(String.format("# %s t=%x digi=%b", what, b(TYPE), digi())); int on = b(RF_ON); inRf = true; try { call(fn); } finally { inRf = false; } b(RF_ON, on); }
        void result() { if (b(SENDING) == 0) return; String x = reg("r0") == 0 ? "sent" : b(0x20000b42L) != 0 ? "sent-ok" : "send-failed"; say(x); event(x); }
        void broken(String s) { say("INVARIANT BROKEN: " + s); event("BROKEN"); }

        // ---------- time ----------
        /** The four semaphores the firmware creates with count 0 (FUN_080969ea(0)) signal an event, the consumer waits for a post: the bench drives those consumers itself, so they are not counted. */
        boolean signalSem(long s) { return s == w(0x2000093cL) || s == w(0x20000eecL) || s == w(0x20001078L) || s == w(0x20001338L); }
        /** The chip command lock (FUN_08084c96 takes it, FUN_08084cb6 gives it). While the main context holds it across a sleep, the stack task would block on it, so the bench does not run the stack task then. */
        boolean chipLockHeld() { return sem.getOrDefault(w(0x2000116cL), 1) <= 0; }
        void sleep5(int n) throws Exception { for (int i = 0; i < Math.max(1, n); i++) tick(); }
        void tick() throws Exception {
            tick5++; if (tick5 > limit) throw new Exception(String.format("still waiting at %.1f s, sleeping in %s", now(), waits)); modeReady(); if ((tick5 & 1) != 0) return;
            if (!inTimer) { inTimer = true; try { call(0x080203b6L); call(0x080687acL); } finally { inTimer = false; } }
            if (tick5 % 20 == 0) for (long a : new long[]{0x20000b40L, 0x20000bc4L}) { }                        // 100 ms countdowns run in the firmware's own timer
            if (air != null) air.tick(this);
            if (running && !inStack && !chipLockHeld()) stack();
            int no = b(REFUSED); if (no > refused) { refused = no; say("command refused, " + no + " in a row"); }
            int sd = b(ACTIVE_SIDE) & 1; sideTicks[sd]++; if (sd != lastSide) { lastSide = sd; flips++; }
            int au = b(ANA_AUDIO) != 0 && ((b(w(ACTIVE) + 8) & 3) == 0 || anaPath) ? 1 : 0; if (au != audio) { audio = au; say(au != 0 ? "Ana audio open" : "Ana audio closed"); event(au != 0 ? "audio" : "mute"); }
            if (ana && b(RF_ON) != 0 && digi() && !got("RACE")) { say("INVARIANT BROKEN: the Digi flag rose during an Ana transmission"); event("RACE"); event("BROKEN"); }
            boolean stuck = b(STATE) == 2 && b(RF_ON) == 0 && b(CONFIRMED) == 0x10 && b(TYPE) != 2 && b(TYPE) != 0x13; if (!stuck) stuckSince = tick5; else if (tick5 - stuckSince == 100) { String x = "stack stuck in transmit, type " + Integer.toHexString(b(TYPE)); if ((b(w(ACTIVE) + 8) & 3) == 3) { say("STOCK BUG on D+A TX D: " + x); event("stuckD+A"); } else broken(x); }
        }
        void stack() throws Exception {
            if (b(0x20001138L) == 0) return; inStack = true;
            try { for (long f : new long[]{0x080683feL, 0x08066ddcL, 0x08066cf8L, 0x080849f4L, 0x08066c3cL, 0x08066a82L}) call(f); } finally { inStack = false; }
            if (verbose) { String z = String.format("st=%x ph=%d t=%x mode=%d live=%d conf=%x app=%d/%d/%x side=%d", b(STATE), b(PHASE), b(TYPE), b(DATA_MODE), b(LIVE), b(CONFIRMED), b(0x2000f648L), b(0x2000f64bL), b(0x2000f64cL), b(ACTIVE_SIDE)); if (!z.equals(lastZ)) { lastZ = z; println(String.format("%s %8.3fs   ~ %s", name, now(), z)); } }
        }
        /** One pass of the event task, the key task and the main loop, then 10 ms. */
        void ui() throws Exception {
            while (b(0x20000d23L) > 0) { int e = b(0x20009044L), n = b(0x20000d23L); for (int i = 0; i + 1 < n; i++) b(0x20009044L + i, b(0x20009045L + i)); b(0x20000d23L, n - 1); say("UI event " + Integer.toHexString(e)); event("ev" + Integer.toHexString(e)); nextEvent = e; call(0x0805c7faL); }
            while (b(0x2000090aL) > 0) { int head = b(0x2000090bL), k = b(0x2000662cL + head); b(0x2000090bL, (head + 1) % 10); b(0x2000090aL, b(0x2000090aL) - 1); key(k); }
            call(0x08029cbaL); sleep5(2);
        }
        /** A key handler that has not returned after 120 s of firmware time is a dead key: fail with the sleeping sites instead of waiting for ever. */
        void key(int k) throws Exception { if (k != 0x18 && k != 0x19) say("key " + Integer.toHexString(k)); event("key" + Integer.toHexString(k)); b(0x200001b0L, k); long keep = limit; if (keep == Long.MAX_VALUE) waits.clear(); limit = Math.min(limit, tick5 + 120 * 200);
            try { call(k == 0x18 ? 0x0802aa84L : k == 0x19 ? 0x08028c32L : 0x08010f0aL); } finally { limit = keep; } b(0x200001b0L, 0); }
        void idle(double seconds) throws Exception { long end = tick5 + Math.round(seconds * 200); while (tick5 < end) ui(); }
        void until(double t) throws Exception { while (now() < t - 1e-9) ui(); }
        boolean waitFor(double seconds, BooleanSupplier c) throws Exception { long end = tick5 + Math.round(seconds * 200); while (tick5 < end) { if (c.getAsBoolean()) return true; ui(); } return c.getAsBoolean(); }

        // ---------- power on ----------
        void powerOn(Cfg c) throws Exception {
            cfg = c; mem(RAM, new byte[RAMSZ]); mem(RAM, ramInit); mem(0x40000000L, new byte[0x30000]); mem(0xE000E000L, new byte[0x1000]);
            for (int i = 0; i < 13; i++) reg("r" + i, 0); reg("sp", 0x20015000L); reg("lr", 0); for (String f : new String[]{"NG", "ZR", "CY", "OV"}) reg(f, 0);
            log.clear(); events.clear(); marks.clear(); sem.clear(); spi.clear(); chip.clear(); tick5 = 0; depth = 0; nextEvent = -1; chipMode = 0; wantMode = -1; modeAt = deafTo = 0; limit = Long.MAX_VALUE; inStack = inTimer = running = ana = false; audio = 0; stuckSince = 0; hotText = "on my way"; lastZ = ""; air = null;
            b(0x2000130aL, 1); long fake = 0x10000100L;
            for (long g : new long[]{0x20000074L, 0x2000037cL, 0x20000384L, 0x2000093cL, 0x20000948L, 0x2000098cL, 0x20000ac4L, 0x20000b94L, 0x20000be8L, 0x20000c10L, 0x20000d3cL, 0x20000d40L, 0x20000e24L, 0x20000ee8L, 0x20000eecL, 0x20000ef0L, 0x20000f2cL, 0x20001018L, 0x20001044L, 0x20001074L, 0x20001078L, 0x2000116cL, 0x20001170L, 0x20001338L, 0x20000988L, 0x20000bf4L, 0x20000be4L, 0x20000de8L}) { w(g, fake); fake += 0x20; }
            if (real) { mem(0x20008134L, Arrays.copyOfRange(settings, 0, 0xf0)); mem(0x20008224L, Arrays.copyOfRange(settings, 0xf0, 0x160)); mem(0x2000a5acL, Arrays.copyOfRange(settings, 0x160, 0x266)); b(SUB_ON, 0); b(0x2000a5b9L, 0); }   // Fixed Location Beacon off: the real position is sent
            mem(CH_A, record(c.type, c.freq, c.aprs, c.confirm)); if (c.subType >= 0) { mem(CH_B, record(c.subType, c.subFreq, c.subAprs, c.confirm)); b(SUB_ON, 1); b(0x200003a6L, 1); b(0x20003e95L, 1); b(0x20008154L, 1); }
            report = record(1, c.freq, false, c.confirm); mem(REPORT, report); h(0x2000a5ecL, 1); mem(0x2000a5fcL, bcd(c.peer)); b(0x2000a61cL, 0);      // Digi report channel 1: D-Digital, private to the other radio
            mem(0x2000a965L, ",015857.000,A,4807.0380,N,01131.0000,E,0.00,121.37,010126,,,A*6E\r\n".getBytes("US-ASCII"));
            byte[] contact = new byte[100]; System.arraycopy(bcd(c.peer), 0, contact, 0x23, 4); spi.put(0x2680000L, contact); b(0x20000b84L, 1);
            b(0x200011c7L, 2); b(0x20001138L, 1); b(0x20001086L, 1); h(0x20001060L, 800); if (!real) { b(0x2000813dL, 3); b(0x2000813eL, 3); } b(SMS_FORMAT, c.smsFormat); if (c.digiMonitor >= 0) b(0x2000817dL, c.digiMonitor);                                          // DMR, stack running, light on, battery good
            b(0x20007aecL, 0); mem(0x20007b0fL, bcd(c.peer)); mem(0x20004edcL, bcd(c.own)); mem(0x20004efcL, bcd(c.own)); mem(0x20004915L, bcd(c.own));
            call(0x0806310aL); running = true; call(0x08016112L); long end = tick5 + 100; while (tick5 < end) ui(); events.clear(); marks.clear(); txFreqs.clear(); flips = 0; sideTicks[0] = sideTicks[1] = 0;
        }
        byte[] record(int type, int freq, boolean aprs, boolean confirm) { byte[] x = new byte[0x80]; if (real) System.arraycopy(settings, 0x266, x, 0, 0x40); if (!cfg.tone) { x[9] = 0; x[0x19] = 0; } for (int i = 0; i < 4; i++) x[i] = (byte) (freq >> (24 - 8 * i)); x[8] = (byte) (x[8] & ~3 | type); x[0x20] = 1; x[0x21] = (byte) ((aprs ? 0x20 : 0) | (confirm ? 2 : 0)); x[0x35] = 2; return x; }

        // ---------- what the user does ----------
        /** A key press lights the display (FUN_080629a0). With the display dark the key handler spends the next key, an internal result key included, on waking it (F94). */
        void wake() throws Exception { call(0x080629a0L); }
        boolean sms(String text) throws Exception {           // menu: Digi SMS to the other radio's contact, Send
            wake(); say("MENU Digi SMS '" + text + "'"); byte[] s = text.getBytes("US-ASCII"); mem(0x20006490L, new byte[256]); mem(0x20006490L, s); h(0x200008b2L, s.length);
            b(SCREEN, 0x0d); menu(1, 0); return !events.contains("refused");
        }
        boolean callTip() throws Exception { wake(); say("MENU Digi Call Tip"); int row = b(0x20000b4eL), i = 0; while (b(0x080aed5aL + row * 7 + i) != 0) i++; mem(0x20007a47L, bcd(cfg.peer)); b(SCREEN, 0x0d); w(0x20000ad4L, i); b(0x20000b4dL, 0); menu(0, 0); return !events.contains("refused"); }
        private void menu(int page, int item) throws Exception { w(0x20007f2cL, page); w(0x20007f30L, item); w(0x20007f34L, 0); w(0x20007f38L, 0); w(0x20007f3cL, 0); w(0x20007f40L, 0); events.remove("refused"); call(0x08054356L); }
        /** A short press of PF1 (0x15), PF2 (0x16), PF3 (0x17), P1 (0x13) or P2 (0x14) the way the key scanner reports it: one event down, one event up. */
        void tap(int k, double hold) throws Exception { long down = k >= 0x15 ? 0x20000922L : 0x20000900L; b(down, 1); key(k); idle(hold); b(down, 0); key(k); }
        void home() { b(SCREEN, 0); }                          // Exit key back to the main screen
        void beacon() throws Exception { say("beacon timer due"); b(0x2000081fL, 1); h(0x20000e76L, 1); }
        void press() throws Exception { say("PTT down"); key(0x18); }
        void release() throws Exception { say("PTT up"); key(0x19); }
        void monitor(boolean on) throws Exception { say("PF1 Monitor " + (on ? "on" : "off")); call(on ? 0x080132d6L : 0x08013344L); }
        void hotKey(int what) throws Exception { wake(); mem(0x20008604L + 6 * 12, new byte[]{0, 0, 1, (byte) what, 0, 0, 0, 0, 0}); say("HOT KEY " + (what == 3 ? "Hot Text" : "Call Tip")); call(0x0805de58L, 1); }
        String text() { StringBuilder sb = new StringBuilder(); for (int i = 0; i < 400; i += 2) { int c = h(RX_TEXT + i); if (c == 0) break; sb.append((char) c); } return sb.toString(); }
        boolean standby() { return b(STATE) == 0 && b(SENDING) == 0 && b(RF_ON) == 0 && b(0x20000d00L) == 0 && (b(WORK_MODE) < 3 || b(CONFIRMED) == 0x10); }
        boolean got(String e) { return events.contains(e); }
        int count(String e) { return Collections.frequency(events, e); }
    }

    /** The air: every 10 ms both radios meet here. Frames carry a frequency; a radio hears what is sent on its active channel while it is not transmitting. */
    class World {
        final List<Radio> radios = new ArrayList<>(); final Map<Radio, Tx> tx = new HashMap<>(); final Map<Radio, Ear> ears = new HashMap<>(); final List<Flying> sky = new ArrayList<>();
        volatile long cutFrom = Long.MAX_VALUE, cutTo = 0, cut2From = Long.MAX_VALUE, cut2To = 0; Phaser bar; volatile Throwable err; volatile int finished; long now; int missed;
        class Tx { boolean burst; int idle, blocks, freq; final ArrayDeque<byte[]> q = new ArrayDeque<>(); final java.util.zip.CRC32 crc = new java.util.zip.CRC32(); }
        class Ear { Radio from; long since; }
        record Flying(long at, Radio from, byte[] frame) { }
        World(Radio... rs) { for (Radio r : rs) { radios.add(r); r.air = this; tx.put(r, new Tx()); ears.put(r, new Ear()); } }
        void frame(Radio r, byte[] f) { synchronized (tx) { tx.get(r).q.add(f.clone()); } }
        void rearm(Radio r) { Ear e = ears.get(r); e.from = null; }
        boolean hears(Radio r) { Ear e = ears.get(r); return e.from != null && now - e.since >= rssiDelay; }
        /** DCS match bit of the RF chip: both records use the same code, and the Ana receiver has listened to it long enough. */
        boolean tone(Radio r) { Radio o = ears.get(r).from; if (o == null || !o.ana) return false; long me = r.w(ACTIVE), he = o.w(ACTIVE); if ((o.b(he + 9) & 3) != 2 || o.h(he + 0xe) != r.h(me + 0xc)) return false;
            return now - Math.max(ears.get(r).since, (r.b(me + 8) & 3) == 0 ? 0 : r.anaPath ? r.anaSince : now) >= toneDelay; }
        boolean onAir(Radio o) { return tx.get(o).burst || o.ana; }
        int txFreq(Radio o) { return tx.get(o).burst ? tx.get(o).freq : o.freq(); }
        void tick(Radio r) throws Exception { if (bar == null) return; if (err != null) throw new Exception("other radio failed"); int p = bar.arrive(); if (p >= 0) bar.awaitAdvanceInterruptibly(p, 120, TimeUnit.SECONDS); }
        // a frame handed to the chip is heard 70 ms later (end of its burst), the chip asks for the next one after 60 ms and reports the end 80 ms after the last one
        void process() {
            now++;
            for (Radio r : radios) { Tx x = tx.get(r); byte[] f = x.q.poll();
                if (f != null) { if (!x.burst) { x.burst = true; x.freq = r.freq(); } x.idle = 0; checksum(x, f); sky.add(new Flying(now + 7, r, f)); }
                else if (x.burst) { x.idle++; if (x.idle == 6) r.ev(0x400, 0); if (x.idle == 8) { x.burst = false; r.ev(1, 10); } } }
            for (Radio r : radios) { Ear e = ears.get(r); Radio src = null; if (r.b(RF_ON) == 0 && !tx.get(r).burst && !(now >= cutFrom && now < cutTo || now >= cut2From && now < cut2To)) for (Radio o : radios) if (o != r && onAir(o) && txFreq(o) == r.freq() && (tx.get(o).burst || !strict || r.chipMode == 0x10)) src = o;
                if (src != e.from) { if (src == null) r.ev(2, 0x0d); e.from = src; e.since = now; }
                if (src != null) { long age = now - e.since; if (age == carrierDelay) r.ev(2, 0x10); if (age == carrierDelay + 1 && tx.get(src).burst) r.ev(0x8000, 1); } }
            for (Iterator<Flying> it = sky.iterator(); it.hasNext(); ) { Flying x = it.next(); if (x.at > now) continue; it.remove();
                for (Radio r : radios) if (r != x.from) { Ear e = ears.get(r); if (e.from == x.from && now - e.since >= carrierDelay + 1) { byte[] d = Arrays.copyOf(x.frame, 29); r.chip.add(new Radio.Ev(r.tick5, 0x40, d)); } else missed++; } }
        }
        /** The chip computes the 32-bit checksum of the last data block. */
        void checksum(Tx x, byte[] f) { int t = f[0] & 0xf; if (t == 6) { x.crc.reset(); x.blocks = f[10] & 0x7f; return; } if (t != 7 && t != 8 && t != 10) return;
            if (x.blocks > 0 && --x.blocks == 0) { x.crc.update(f, 2, f.length - 6); long v = x.crc.getValue(); for (int i = 0; i < 4; i++) f[f.length - 4 + i] = (byte) (v >> (8 * i)); } else x.crc.update(f, 2, f.length - 2); }
        void run(Script... scripts) throws Exception {
            finished = 0; err = null; List<Thread> ts = new ArrayList<>();
            bar = new Phaser(radios.size()) { protected boolean onAdvance(int phase, int left) { try { process(); } catch (Throwable e) { if (err == null) err = e; } return false; } };
            for (int i = 0; i < radios.size(); i++) { Radio r = radios.get(i); Script sc = i < scripts.length ? scripts[i] : null;
                Thread th = new Thread(() -> { try { if (sc != null) sc.run(r); synchronized (this) { finished++; } while (finished < radios.size() && err == null) r.ui(); } catch (Throwable e) { if (err == null) err = e; } finally { bar.arriveAndDeregister(); } }, r.name); r.thread = th; ts.add(th); }
            for (Thread th : ts) th.start(); for (Thread th : ts) th.join(); bar = null; if (err != null) throw new Exception(err);
        }
    }

    // ---------- helpers ----------
    static byte[] bcd(int v) { String x = String.format("%08d", v); byte[] o = new byte[4]; for (int i = 0; i < 4; i++) o[i] = (byte) ((x.charAt(2 * i) - '0') << 4 | (x.charAt(2 * i + 1) - '0')); return o; }
    static String hex(byte[] d) { StringBuilder sb = new StringBuilder(); for (byte x : d) sb.append(String.format("%02x", x)); return sb.toString(); }
    /** Calls what the call instruction at this address calls: the stock function or the patch. */
    static long via(Radio r, long site, long... args) throws Exception { int h1 = r.h(site), h2 = r.h(site + 2), s = h1 >> 10 & 1, i1 = ~((h2 >> 13 & 1) ^ s) & 1, i2 = ~((h2 >> 11 & 1) ^ s) & 1;
        long off = (long) s << 24 | (long) i1 << 23 | (long) i2 << 22 | (long) (h1 & 0x3ff) << 12 | (long) (h2 & 0x7ff) << 1; if (s == 1) off -= 1L << 25; return r.call(site + 4 + off, args); }
    byte[] stockImg, img, ramInit; byte[] settings; boolean real; int toneDelay = 20;
    boolean verbose, rfTrace, chipTrace, stock, reRaise = true, strict = false; int rssiDelay = 1, carrierDelay = 5, chipLag = 0; int pass, fail; Radio A, B; final List<Radio> all = Collections.synchronizedList(new ArrayList<>()); String section = "";
    void check(String what, boolean ok) { if (ok) pass++; else fail++; println((ok ? "PASS " : "FAIL ") + section + what); }
    void info(String s) { println("     " + section + s); }
    World both(Cfg a, Cfg b) throws Exception { A.powerOn(a.ids(1234501, 1234502)); B.powerOn(b.ids(1234502, 1234501)); return new World(A, B); }
    World both() throws Exception { return both(new Cfg(), new Cfg()); }
    boolean ok(Radio r) { return !r.got("BROKEN"); }
    void dump(Radio r) { for (String l : r.log) println("     " + l); }

    @Override
    public void run() throws Exception {
        String[] a = getScriptArgs(); stockImg = Files.readAllBytes(Paths.get(a[1])); ramInit = Files.readAllBytes(Paths.get(a[2])); stock = a[0].equals("stock"); img = stock ? stockImg : Files.readAllBytes(Paths.get(a[0])); verbose = a.length > 4;
        Thread dog = new Thread(() -> { try { while (true) { Thread.sleep(500); for (Radio r : new ArrayList<>(all)) if (r.inRun && System.currentTimeMillis() - r.lastHook > 20000) { r.t.setSuspended(true); r.lastHook = System.currentTimeMillis(); } } } catch (InterruptedException e) { } }); dog.setDaemon(true); dog.start();
        rfTrace = a[3].contains("regs"); chipTrace = a[3].contains("chip"); Path sf = Paths.get(a[2]).getParent().resolve("settings.bin"); settings = Files.exists(sf) ? Files.readAllBytes(sf) : null; A = new Radio("A", img); B = new Radio("B", img); all.add(A); all.add(B);
        for (String s : a[3].split(",")) {
            long t = System.currentTimeMillis(); section = s + ": "; real = s.startsWith("real_"); if (real) s = s.substring(5); chipLag = s.startsWith("slow_") ? Integer.getInteger("lag", 10) : 0; if (chipLag > 0) s = s.substring(5); strict = s.startsWith("strict_") || s.startsWith("harsh_"); reRaise = !s.startsWith("harsh_"); if (strict) s = s.substring(s.indexOf('_') + 1);
            try { getClass().getDeclaredMethod("t_" + s).invoke(this); } catch (java.lang.reflect.InvocationTargetException e) { Throwable c = e.getCause(); String why = ""; while (c != null) { why += " < " + c.getMessage(); c = c.getCause(); } check("ran to the end (" + why + ")", false); println("     A " + A.state()); println("     B " + B.state()); }
            info(String.format("%.1f s", (System.currentTimeMillis() - t) / 1000.0));
        }
        println("RESULT " + (stock ? "stock" : "patched") + " pass=" + pass + " fail=" + fail);
    }

    // ---------- scenarios ----------
    void t_sms() throws Exception {
        World w = both(); w.run(r -> { r.sms("halo"); r.idle(5); }, r -> r.idle(5));
        check("the menu lets an A+D TX A channel send a Digi SMS", !A.got("refused")); check("the other radio shows the text '" + B.text() + "'", B.got("ev1d") && B.text().equals("halo")); check("the sender shows success", A.got("sent-ok"));
        check("both are back in standby", A.standby() && B.standby()); check("nothing illegal was sent " + A.events + " " + B.events, ok(A) && ok(B));
    }
    void t_calltip() throws Exception {
        World w = both(); w.run(r -> { r.callTip(); r.idle(5); }, r -> r.idle(5));
        check("the menu lets an A+D TX A channel send a Digi Call Tip", !A.got("refused")); check("the other radio rings", B.got("popup4a")); check("the sender shows success", A.got("sent-ok"));
        check("both are back in standby", A.standby() && B.standby()); check("nothing illegal was sent " + A.events + " " + B.events, ok(A) && ok(B));
    }
    void t_pf2() throws Exception {
        World w = both(); w.run(r -> { r.hotKey(4); r.idle(5); }, r -> r.idle(5));
        check("PF2 Digi Call Tip rings the other radio " + A.events + " " + B.events, B.got("popup4a")); check("PF2 Digi Call Tip shows success", A.got("sent-ok")); check("standby, nothing illegal", A.standby() && B.standby() && ok(A) && ok(B));
        w = both(); w.run(r -> { r.hotKey(3); r.idle(2); }, r -> r.idle(2)); check("a Hot Text key still refuses, as stock " + A.events, A.events.isEmpty() && B.events.isEmpty() && A.standby());
    }
    void t_gps() throws Exception {
        World w = both(); w.run(r -> { r.beacon(); r.idle(3); }, r -> r.idle(3));
        check("the other radio gets the position " + A.events + " " + B.events, B.got("position")); check("the beacon goes out on the report channel", A.got("data4")); check("both are back in standby", A.standby() && B.standby()); check("nothing illegal was sent", ok(A) && ok(B));
    }

    /** One busy half hour in short: every message type in both directions on the one channel. */
    void mix(Cfg a, Cfg b, String label) throws Exception {
        World w = both(a, b); int n = 0, good = 0; StringBuilder bad = new StringBuilder();
        String[] plan = {"gps A", "sms B", "gps B", "sms A", "tip B", "gps A", "sms A", "tip A", "sms B", "gps B", "gps A", "tip B", "sms A"};
        for (String step : plan) { Radio from = step.endsWith("A") ? A : B, to = from == A ? B : A; String what = step.substring(0, 3), text = "msg " + n; A.events.clear(); B.events.clear(); A.home(); B.home(); n++;
            Script send = r -> { if (what.equals("gps")) r.beacon(); else if (what.equals("sms")) r.sms(text); else r.callTip(); r.idle(4); }; w.run(from == A ? send : r -> r.idle(4), from == B ? send : r -> r.idle(4));
            boolean arrived = what.equals("gps") ? to.got("position") : what.equals("sms") ? to.got("ev1d") && to.text().equals(text) && from.got("sent-ok") : to.got("popup4a") && from.got("sent-ok");
            if (arrived && A.standby() && B.standby() && ok(A) && ok(B)) good++; else bad.append(" [" + step + " A" + A.events + " B" + B.events + "]"); }
        check(label + " " + good + "/" + n + " messages arrived" + bad, good == n);
    }
    void t_mix() throws Exception { mix(new Cfg(), new Cfg(), "both A+D TX A:"); }
    void t_mixdigital() throws Exception { mix(new Cfg().type(1), new Cfg().type(1), "both D-Digital:"); mix(new Cfg().type(2), new Cfg().type(1), "A+D TX A with D-Digital:"); }
    /** Same formats on two D-Digital channels with Digi APRS RX off: the case stock supports. */
    void t_formatsref() throws Exception { for (int f : new int[]{0, 1, 2}) { World w = both(new Cfg().type(1).aprs(false).format(f), new Cfg().type(1).aprs(false).format(f)); w.run(r -> { r.sms("halo"); r.idle(6); }, r -> r.idle(6));
        check("D-Digital, APRS RX off, format " + f + ": " + A.events + " " + B.events + " '" + B.text() + "'", B.got("ev1d") && B.text().equals("halo") && A.got("sent-ok")); } }
    void t_format1() throws Exception { World w = both(new Cfg().format(1), new Cfg().format(1)); w.run(r -> { r.sms("halo"); r.idle(3); }, r -> r.idle(3)); check("H-SMS " + A.events + " " + B.events + " '" + B.text() + "'", B.got("ev1d")); }
    void t_format2() throws Exception { World w = both(new Cfg().format(2), new Cfg().format(2)); w.run(r -> { r.sms("halo"); r.idle(3); }, r -> r.idle(3)); check("DMR Standard " + A.events + " " + B.events + " '" + B.text() + "'", B.got("ev1d")); }
    void t_formats() throws Exception { for (int f : new int[]{1, 2}) mix(new Cfg().format(f), new Cfg().format(f), "SMS Format " + (f == 1 ? "H-SMS" : "DMR Standard") + ":"); }
    void t_noconfirm() throws Exception { World w = both(new Cfg().confirm(false), new Cfg().confirm(false)); w.run(r -> { r.sms("halo"); r.idle(4); }, r -> r.idle(4)); check("SMS without confirmation arrives " + A.events + " " + B.events + " '" + B.text() + "'", B.got("ev1d") && B.text().equals("halo")); check("standby", A.standby() && B.standby() && ok(A) && ok(B)); }
    void t_long() throws Exception { for (int len : new int[]{1, 2, 15, 60, 99}) { StringBuilder sb = new StringBuilder(); for (int i = 0; i < len; i++) sb.append((char) ('a' + i % 26)); World w = both(); w.run(r -> { r.sms(sb.toString()); r.idle(6); }, r -> r.idle(6)); check(len + " characters arrive (got " + B.text().length() + ")", B.got("ev1d") && B.text().equals(sb.toString()) && A.got("sent-ok") && A.standby() && B.standby() && ok(A) && ok(B)); } }
    void t_stranger() throws Exception { World w = both(); A.mem(0x20000000L + 0x7b0f, bcd(1234503)); byte[] c = new byte[100]; System.arraycopy(bcd(1234503), 0, c, 0x23, 4); A.spi.put(0x2680000L, c); w.run(r -> { r.sms("not you"); r.idle(3); r.until(4); }, r -> r.idle(4)); check("an SMS for somebody else is not shown and not answered " + B.events, !B.got("ev1d") && !B.got("data5")); B.events.clear(); w.run(r -> r.idle(40), r -> { r.idle(1); r.idle(39); }); World v = w; A.home(); v.run(r -> { r.beacon(); r.idle(3); }, r -> r.idle(3)); check("a position after it still arrives", B.got("position")); }

    /** Presses PTT on the radio under test a moment after the given event and says what goes out. */
    interface Before { void run(World w) throws Exception; }
    Map<String, Before> moments() { Map<String, Before> m = new LinkedHashMap<>();
        m.put("in standby", w -> w.run(r -> r.idle(1), r -> r.idle(1)));
        m.put("after a received Digi GPS", w -> w.run(r -> { r.beacon(); r.waitFor(3, () -> B.got("position")); }, r -> r.waitFor(3, () -> r.got("position"))));
        m.put("after a received Digi SMS", w -> w.run(r -> { r.sms("halo"); r.waitFor(6, () -> B.got("ev1d")); }, r -> r.waitFor(6, () -> r.got("ev1d"))));
        m.put("after a received Digi Call Tip", w -> w.run(r -> { r.callTip(); r.waitFor(6, () -> B.got("popup4a")); }, r -> r.waitFor(6, () -> r.got("popup4a"))));
        m.put("after its own Digi GPS", w -> w.run(r -> r.waitFor(4, () -> A.got("position")), r -> { r.beacon(); r.waitFor(4, () -> A.got("position")); }));
        m.put("after its own Digi SMS", w -> w.run(r -> r.waitFor(6, () -> B.got("sent-ok")), r -> { r.sms("halo"); r.waitFor(6, () -> r.got("sent-ok")); r.home(); }));
        m.put("after its own Digi Call Tip", w -> w.run(r -> r.waitFor(6, () -> B.got("sent-ok")), r -> { r.callTip(); r.waitFor(6, () -> r.got("sent-ok")); r.home(); }));
        return m; }
    void t_ptt() throws Exception {
        for (double wait : new double[]{0.05, 0.5, 1.5, 4}) for (var e : moments().entrySet()) {
            World w = both(); e.getValue().run(w); B.events.clear(); double[] t0 = {0};
            w.run(r -> r.idle(wait + 2.5), r -> { r.idle(wait); t0[0] = r.now(); r.press(); r.idle(1.5); r.release(); r.idle(0.5); });
            double on = B.when("anaVoice", t0[0]), bad = B.when("digiVoice", t0[0]);
            check(String.format("PTT %.2f s %s is Ana voice, on air after %.0f ms %s", wait, e.getKey(), on < 0 ? -1 : (on - t0[0]) * 1000, B.events), on >= 0 && on - t0[0] < 1.0 && bad < 0 && ok(B) && B.b(RF_ON) == 0); }
    }
    /** The other radio talks right after a Digi event: the speaker must open. */
    void t_voice() throws Exception {
        for (double wait : new double[]{0.05, 0.5, 1.5, 4}) for (var e : moments().entrySet()) {
            World w = both(); e.getValue().run(w); A.home(); B.home(); B.events.clear(); double[] t0 = {0};
            w.run(r -> { r.idle(wait); r.press(); r.idle(6); t0[0] = r.when("anaVoice", r.now() - 6.5); r.release(); r.idle(0.5); }, r -> r.idle(wait + 7));
            double open = B.when("audio", t0[0]); double late = (open - t0[0]) * 1000; worst.merge(e.getKey(), open < 0 ? 1e9 : late, Math::max);
            double off = A.when("off", t0[0]), mute = B.when("mute", Math.max(open, 0)); boolean cut = open >= 0 && mute >= 0 && mute < off - 0.02;
            check(String.format("Ana voice %.2f s %s is heard, speaker opens after %.0f ms%s %s", wait, e.getKey(), open < 0 ? -1 : late, cut ? ", then CUT" : "", B.events), open >= 0 && late < 1000 && !cut && ok(B)); }
    }
    final Map<String, Double> worst = new TreeMap<>();
    void t_beaconvoice() throws Exception { for (double wait : new double[]{0.05, 1, 2, 2.7}) { World w = both(); moments().get("after its own Digi GPS").run(w); A.home(); B.home(); B.events.clear(); w.run(r -> { r.idle(wait); r.press(); r.idle(6); r.release(); r.idle(0.5); }, r -> r.idle(wait + 7)); check(String.format("Ana voice %.2f s after the own beacon is heard %s", wait, B.events), B.count("audio") == 1 && B.got("mute")); } }
    /** Does stock itself depend on the chip reporting a continuing carrier again after RX was re-armed? D+A TX D in standby is the stock case. */
    void t_reraise() throws Exception {
        for (int type : new int[]{3, 2}) for (boolean again : new boolean[]{true, false}) { reRaise = again; World w = both(new Cfg().type(0), new Cfg().type(type));
            w.run(r -> { r.idle(0.2); r.press(); r.idle(4); r.release(); r.idle(0.5); }, r -> r.idle(5)); reRaise = true;
            info("type " + type + ", chip reports again = " + again + ": " + B.events); }
    }

    /** PTT pressed at any moment around an incoming Digi burst. */
    void sweep(String what, double from, double to, double step) throws Exception {
        int n = 0, good = 0; double slowest = 0; StringBuilder bad = new StringBuilder();
        for (double off = from; off < to; off += step) { World w = both(); final double o = off; double[] t0 = {0};
            w.run(r -> { if (what.equals("gps")) r.beacon(); else if (what.equals("sms")) r.sms("a somewhat longer message"); else r.callTip(); r.idle(4); }, r -> { long end = r.tick5 + Math.round(o * 200); while (r.tick5 < end) { if (end - r.tick5 < 4) r.sleep5((int) (end - r.tick5)); else r.ui(); } t0[0] = r.now(); r.press(); r.idle(2.5); r.release(); r.idle(0.5); });
            double on = B.when("anaVoice", t0[0]); n++; boolean g = on >= 0 && on - t0[0] < 2.0 && ok(B) && B.when("digiVoice", 0) < 0 && B.b(RF_ON) == 0; if (g) { good++; slowest = Math.max(slowest, on - t0[0]); } else bad.append(String.format(" [+%.3f s %s]", o, B.events)); }
        check(String.format("PTT at %d moments around an incoming Digi %s: %d clean Ana transmissions, slowest start %.2f s%s", n, what, good, slowest, bad.length() > 900 ? bad.substring(0, 900) + " ..." : bad), good == n);
    }
    void t_sweep() throws Exception { sweep("gps", 0.0, 1.3, 0.05); sweep("sms", 0.0, 1.7, 0.05); sweep("tip", 0.0, 0.6, 0.05); }
    /** PTT around the two acks of a received SMS: the voice is clean and the text still arrives, at the latest with the next try. */
    void t_delivery() throws Exception { int n = 0, good = 0; StringBuilder bad = new StringBuilder(); double late = 0;
        for (double off = 0.55; off < 1.75; off += 0.04) { World w = both(); final double o = off; double[] t0 = {0};
            w.run(r -> { r.sms("please read"); r.idle(14); }, r -> { r.idle(o); t0[0] = r.now(); r.press(); r.idle(1.5); r.release(); r.idle(14 - o - 1.5); });
            double on = B.when("anaVoice", t0[0]), shown = B.when("ev1d", 0); n++; boolean g = on >= 0 && on - t0[0] < 1 && ok(B) && ok(A) && B.got("ev1d") && B.text().equals("please read") && B.count("ev1d") == 1 && A.got("sent-ok") && A.standby() && B.standby();
            if (g) { good++; late = Math.max(late, shown - 0.5); } else bad.append(String.format(" [+%.2f s A%s B%s]", o, A.events, B.events)); }
        check(String.format("PTT at %d moments around the acks: %d clean and delivered exactly once, latest after %.1f s%s", n, good, late, bad.length() > 900 ? bad.substring(0, 900) : bad), good == n); }
    void t_race() throws Exception { sweep("gps", 0.30, 0.50, 0.005); }

    void t_retry() throws Exception {
        World w = both(new Cfg(), new Cfg().freq(0x15000000)); double[] t = new double[1]; w.run(r -> { double s = r.now(); r.sms("anyone?"); r.waitFor(50, () -> r.got("send-failed") || r.got("sent-ok")); t[0] = r.now() - s; r.home(); r.idle(1); r.press(); r.idle(1); r.release(); r.idle(0.5); }, r -> r.idle(52));
        check(String.format("5 tries when nobody answers (%d), then 'failed' after %.1f s", A.count("data4"), t[0]), A.count("data4") == 5 && A.got("send-failed")); check("PTT works afterwards, in Ana " + A.events, A.got("anaVoice") && ok(A) && A.standby());
    }
    void t_busy() throws Exception {
        World w = both(); w.run(r -> { r.idle(2); r.sms("now"); r.idle(5); }, r -> { r.press(); r.idle(5); r.release(); r.idle(2); });
        check("a new Digi SMS is refused while Ana voice is heard " + A.events, A.got("refused") && !A.got("data4")); check("the voice is not interrupted", A.count("audio") == 1 && A.count("mute") == 1 && A.when("mute", 0) - A.when("audio", 0) > 4);
        w = both(); w.run(r -> { r.sms("later"); r.waitFor(40, () -> r.got("sent-ok") || r.got("send-failed")); r.idle(1); }, r -> { r.press(); r.idle(17); r.release(); r.idle(15); });
        check("a pending Digi SMS waits for the end of the voice and then arrives " + A.events + " " + B.events, B.got("ev1d") && B.text().equals("later") && A.got("sent-ok")); check("the voice is not interrupted by the retries", A.count("audio") == 1);
    }
    /** Both send an SMS, the second one a little later. */
    void cross(Cfg a, Cfg b, String label) throws Exception { for (double off : new double[]{0, 0.1, 0.3, 0.6, 1.0, 1.5}) { World w = both(a, b); w.run(r -> { r.sms("from A"); r.idle(45); }, r -> { r.idle(0.01); r.until(0.53 + off); r.sms("from B"); r.idle(45); });
        String res = (B.got("ev1d") && B.text().equals("from A") ? "A->B ok " : "A->B LOST ") + (A.got("ev1d") && A.text().equals("from B") ? "B->A ok" : "B->A LOST"); info(String.format("%s offset %.1f s: %s  A%s B%s", label, off, res, A.events, B.events)); check(label + " ends in standby, nothing illegal", A.standby() && B.standby() && ok(A) && ok(B)); } }
    void t_cross() throws Exception { cross(new Cfg(), new Cfg(), "A+D TX A"); }
    void t_crossref() throws Exception { cross(new Cfg().type(1).aprs(false), new Cfg().type(1).aprs(false), "D-Digital, APRS RX off"); }
    /** Does an incoming Digi burst reach the speaker? */
    void t_silent() throws Exception { for (int type : new int[]{1, 2}) for (String what : new String[]{"gps", "sms", "tip"}) { if (type == 1 && !what.equals("gps")) continue;
        World w = both(new Cfg(), new Cfg().type(type)); w.run(r -> { if (what.equals("gps")) r.beacon(); else if (what.equals("sms")) r.sms("halo"); else r.callTip(); r.idle(4); }, r -> r.idle(4));
        double open = B.when("audio", 0), mute = B.when("mute", 0); check(KIND[type] + ": an incoming Digi " + what + " is silent " + B.events + (open >= 0 ? String.format(" (speaker open for %.0f ms)", (mute - open) * 1000) : ""), open < 0); } }
    void t_one() throws Exception { World w = both(); w.run(r -> { r.idle(0.3); r.press(); r.idle(3); r.release(); r.idle(0.5); }, r -> r.idle(3.5)); info("" + B.events); }
    void t_hoptrace() throws Exception { World w = both(new Cfg(), new Cfg().sub(2)); w.run(r -> { r.idle(0.3); r.press(); r.idle(1.5); r.release(); r.idle(0.2); }, r -> { r.idle(0.3); for (int i = 0; i < 60; i++) { r.ui(); info(String.format("%.3f side=%d d08=%d 34=%d 35=%d 37=%d cba=%d c9b=%d d06=%d app=%d/%d st=%d 115e=%d hears=%b conf=%x", r.now(), r.b(ACTIVE_SIDE), r.b(0x20000d08L), r.b(0x20000034L), r.b(0x20000035L), r.b(0x20000037L), r.h(0x20000cbaL), r.b(0x20000c9bL), r.h(0x20000d06L), r.b(0x2000f648L), r.b(0x2000f64bL), r.b(STATE), r.b(0x2000115eL), w.hears(r), r.b(CONFIRMED))); } }); }
    /** How fast must the chip report a carrier so that stock catches Ana voice and Digi GPS while hopping? */
    void t_calib() throws Exception { for (int d : new int[]{2, 3, 4, 5, 6, 8, 10}) { carrierDelay = d; int voice = 0, gps = 0, gps1 = 0, n = 0; for (double ph = 0; ph < 0.24; ph += 0.03) { final double x = ph; n++;
            World w = both(new Cfg(), new Cfg().sub(2)); w.run(r -> { r.idle(0.3 + x); r.press(); r.idle(3); r.release(); r.idle(0.2); }, r -> r.idle(1)); if (B.got("audio")) voice++;
            w = both(new Cfg(), new Cfg().sub(2)); w.run(r -> { r.idle(0.3 + x); r.beacon(); r.idle(2); }, r -> r.idle(1)); if (B.got("position")) gps++;
            w = both(new Cfg(), new Cfg()); w.run(r -> { r.idle(0.3 + x); r.beacon(); r.idle(2); }, r -> r.idle(1)); if (B.got("position")) gps1++; }
        info(String.format("carrier reported after %3d ms: both VFOs on: %d/%d Ana calls heard, %d/%d Digi GPS received; one VFO: %d/%d Digi GPS", d * 10, voice, n, gps, n, gps1, n)); } carrierDelay = 5; }
    /** Every register the firmware writes to the RF chip, per case, for a comparison outside. */
    void t_regs() throws Exception { for (int type : new int[]{1, 2}) for (String what : new String[]{"sms", "tip", "gps", "ptt"}) { World w = both(new Cfg().type(type), new Cfg().type(type));
        w.run(r -> { r.idle(0.5); r.rfLog.clear(); if (what.equals("sms")) r.sms("halo"); else if (what.equals("tip")) r.callTip(); else if (what.equals("gps")) r.beacon(); else { r.press(); r.idle(1.5); r.release(); } r.idle(4); }, r -> { r.idle(0.5); r.rfLog.clear(); r.idle(4); });
        for (Radio r : new Radio[]{A, B}) for (String x : r.rfLog) println("REG " + type + " " + what + " " + (r == A ? "sender" : "receiver") + " " + x); info(type + " " + what + " " + A.events + " " + B.events); } }
    /** The complete parameter state of the baseband chip at the start of every Digi burst. Every parameter on A+D TX A must have the value it has on D-Digital or D+A TX D, the types on which stock sends Digi data. */
    void t_chip() throws Exception { for (String what : new String[]{"sms", "tip", "gps"}) { Map<Integer, List<Map<String, TreeMap<Integer, String>>>> seen = new TreeMap<>();
        for (int type : stock ? new int[]{1, 3} : new int[]{1, 3, 2}) { boolean gps = type == 2 || what.equals("gps"); World w = both(new Cfg().type(type).aprs(gps), new Cfg().type(type).aprs(gps));
            w.run(r -> { r.idle(0.5); r.chipSnaps.clear(); if (what.equals("sms")) r.sms("halo"); else if (what.equals("tip")) r.hotKey(4); else r.beacon(); r.idle(4); }, r -> { r.idle(0.5); r.chipSnaps.clear(); r.idle(4); });
            List<Map<String, TreeMap<Integer, String>>> two = new ArrayList<>(); for (Radio r : new Radio[]{A, B}) two.add(new LinkedHashMap<>(r.chipSnaps)); seen.put(type, two);
            if (verbose) for (int i = 0; i < 2; i++) two.get(i).forEach((k, v) -> println("CHIP " + type + " " + what + " " + k + " " + v)); }
        if (stock) { info(what + ": " + seen.get(3).get(0).keySet() + " " + seen.get(3).get(1).keySet()); continue; }
        for (int who = 0; who < 2; who++) { int n = 0, same = 0; StringBuilder diff = new StringBuilder(), only3 = new StringBuilder(); Map<String, TreeMap<Integer, String>> m = seen.get(2).get(who), d = seen.get(1).get(who), x = seen.get(3).get(who);
            for (String k : m.keySet()) for (int id : m.get(k).keySet()) { String v = m.get(k).get(id), v1 = d.containsKey(k) ? d.get(k).get(id) : null, v3 = x.containsKey(k) ? x.get(k).get(id) : null; n++; if (v.equals(v1) || v.equals(v3)) same++; else diff.append(String.format("  [%s] %03x: %s, D-Digital %s, D+A TX D %s", k, id, v, v1, v3)); if (!v.equals(v1) && v.equals(v3) && only3.indexOf(String.format("%03x", id)) < 0) only3.append(String.format(" %03x=%s (D-Digital %s)", id, v, v1)); }
            String label = "Digi " + what + ", " + (who == 0 ? "sender" : "receiver"); if (m.isEmpty()) { info(label + " sends nothing back"); continue; }
            check(String.format("%s: %d bursts %s, %d of %d chip parameters as on a channel where stock sends Digi data; as on D+A TX D only:%s%s", label, m.size(), m.keySet(), same, n, only3, diff), n > 0 && same == n && m.keySet().equals(d.keySet())); } } }
    /** Somebody else talks in Ana on the frequency without our tone: the speaker stays shut (real settings: the channel has a tone squelch), and everything works again afterwards. */
    void t_notone() throws Exception { World w = both(new Cfg().tone(false), new Cfg()); w.run(r -> { r.idle(0.5); r.press(); r.idle(3); r.release(); r.idle(1); r.sms("after"); r.idle(5); }, r -> r.idle(9.5));
        check("Ana voice without the tone " + (real ? "stays silent" : "(no tone squelch set) is heard") + ", a Digi SMS after it arrives " + A.events + " " + B.events, B.got("audio") != real && B.got("ev1d") && B.text().equals("after")); }
    /** What the other channel types do, as a log to compare between the two images (bench/compare_log.py). No A+D TX A channel on either radio. */
    void t_regress() throws Exception { int[][] pairs = {{0, 0}, {1, 1}, {3, 3}, {1, 3}, {3, 1}, {0, 3}, {3, 0}}; boolean keep = verbose; verbose = false;
        for (int[] p : pairs) for (boolean gps : new boolean[]{false, true}) for (int format : gps ? new int[]{0} : new int[]{0, 1, 2}) {
            World w = both(new Cfg().type(p[0]).aprs(gps).format(format), new Cfg().type(p[1]).aprs(gps).format(format)); logs(true);
            w.run(r -> { r.idle(0.3); r.press(); r.idle(1.2); r.release(); r.idle(4); r.sms("one"); r.idle(5); r.home(); r.callTip(); r.idle(5); r.home(); r.beacon(); r.idle(4); r.hotKey(4); r.idle(5); },
                  r -> { r.idle(5.5); r.press(); r.idle(0.2); r.release(); r.idle(8); r.sms("two"); r.idle(14.8); });
            String tag = "LOG " + p[0] + p[1] + (gps ? "g" : "-") + format + " "; for (Radio r : new Radio[]{A, B}) for (String x : r.log) println(tag + x); info(tag + A.events + " " + B.events); }
        verbose = keep; }
    void logs(boolean on) { A.log.clear(); B.log.clear(); }
    /** After anything that went before, one of each must still work in both directions. */
    String alive(World w) throws Exception { StringBuilder bad = new StringBuilder(); for (Radio from : new Radio[]{A, B}) for (String what : new String[]{"sms", "gps", "tip", "ptt"}) { Radio to = from == A ? B : A; boolean good = false; int tries = to.b(SUB_ON) != 0 ? 12 : 1;
            for (int k = 0; k < tries && !good; k++) { final double extra = k * 0.037; A.home(); B.home(); A.events.clear(); B.events.clear(); String text = "t" + what + k;
                Script s = r -> { r.idle(0.2 + extra); if (what.equals("sms")) r.sms(text); else if (what.equals("gps")) r.beacon(); else if (what.equals("tip")) r.callTip(); else { r.press(); r.idle(2); r.release(); } r.idle(1); r.waitFor(40, () -> r.b(SENDING) == 0); r.idle(2); };
                w.run(from == A ? s : r -> r.idle(3.2), from == B ? s : r -> r.idle(3.2));
                good = ok(A) && ok(B) && (what.equals("sms") ? to.got("ev1d") && to.text().equals(text) && from.got("sent-ok") : what.equals("gps") ? to.got("position") : what.equals("tip") ? to.got("popup4a") && from.got("sent-ok") : from.got("anaVoice") && to.got("audio")); }
            if (!good) bad.append(" [" + what + " from " + from.name + ": A" + A.events + " B" + B.events + "]"); }
        return bad.toString(); }
    /** The signal drops for a while, at every point of an exchange. */
    void cut(String what, double from, double to, double step, double len) throws Exception { cut(what, from, to, step, len, 2); }
    void cut(String what, double from, double to, double step, double len, int type) throws Exception { int n = 0, good = 0, late = 0, twice = 0, again = 0; StringBuilder bad = new StringBuilder();
        for (double at = from; at < to; at += step) { World w = both(new Cfg().type(type).aprs(type != 1), new Cfg().type(type).aprs(type != 1)); n++; w.cutFrom = Math.round((0.5 + at) * 100); w.cutTo = w.cutFrom + Math.round(len * 100);
            w.run(r -> { r.idle(0.5); if (what.equals("sms")) r.sms("cut"); else if (what.equals("gps")) r.beacon(); else if (what.equals("tip")) r.callTip(); else { r.press(); r.idle(2); r.release(); } r.idle(1); r.waitFor(45, () -> r.b(SENDING) == 0); r.idle(4); }, r -> r.idle(6));
            boolean stand = A.standby() && B.standby() && ok(A) && ok(B); if (B.count("ev1d") > 1) again++; if (B.count("popup4a") > 1) twice++; boolean told = !what.equals("sms") && !what.equals("tip") || A.got("sent-ok") == (B.got("ev1d") || B.got("popup4a")) || A.got("send-failed");
            w.cutFrom = Long.MAX_VALUE; String after = !stand ? " not in standby " + A.state() + " / " + B.state() : type == 1 ? "" : alive(w); if (stand && after.isEmpty()) good++; else bad.append(String.format(" [+%.2f%s]", at, after)); if (!told) late++; }
        check(String.format("signal lost for %.1f s at %d points of a Digi %s: %d recover, everything works afterwards%s", len, n, what, good, bad.length() > 700 ? bad.substring(0, 700) : bad), good == n); if (late > 0) info(late + " times the sender's result did not match the receiver"); if (again > 0) info(again + " times the Digi SMS was shown twice, because its last ack was lost and the sender tried again"); if (twice > 0) info(twice + " times the Digi Call Tip rang twice, because its reply was lost and the sender tried again"); }
    void t_cutsms() throws Exception { cut("sms", 0, 2.4, 0.11, 0.4); cut("sms", 0.05, 2.4, 0.31, 60); }
    void t_cutgps() throws Exception { cut("gps", 0, 1.0, 0.05, 0.3); }
    void t_cuttip() throws Exception { cut("tip", 0, 1.2, 0.09, 0.4); }
    /** The same on a D-Digital channel, to run on the stock image: what the radio's own data layer does when the signal drops. */
    void t_cutref() throws Exception { cut("tip", 0, 1.2, 0.09, 0.4, 1); cut("sms", 0, 2.4, 0.11, 0.4, 1); }
    /** A Digi Call Tip with a lost first burst, so the ack comes with the retry 7.5 s later. With `dark` the backlight goes out meanwhile (what its delay does): the result key
     *  then only wakes the display and the send never ends (F94). Then PTT is pressed with the send still pending, and once more after Exit. Type 1 runs on the stock image. */
    class Dark { boolean shown, pttPending, pttAfterExit; int pending, afterPtt;
        String outcome(boolean dark) { return String.format("backlight %s when the ack arrives: A shows success %b, sending byte %d", dark ? "off" : "on", shown, pending); }
        String ptt() { return String.format("PTT with the send still pending: %s, sending byte afterwards %d; PTT after Exit: %s", pttPending ? "talks" : "dead", afterPtt, pttAfterExit ? "talks" : "dead"); } }
    Dark darkResult(int type, boolean dark) throws Exception { final Dark d = new Dark(); final String voice = type == 2 ? "anaVoice" : "digiVoice";
        World w = both(new Cfg().type(type).aprs(type != 1), new Cfg().type(type).aprs(type != 1)); w.cutFrom = 50; w.cutTo = 240;
        w.run(r -> { r.idle(0.5); r.callTip(); r.idle(2); if (dark) r.call(0x0807cd00L); r.waitFor(30, () -> r.b(SENDING) == 0); r.idle(2);
                d.shown = r.got("sent-ok"); d.pending = r.b(SENDING);
                int v0 = r.count(voice); r.press(); r.idle(2); r.release(); r.idle(1); int first = r.count(voice) - v0; d.pttPending = first > 0; d.afterPtt = r.b(SENDING);
                if (r.b(SENDING) != 0) { r.wake(); r.home(); r.key(0xe); r.idle(1); } r.press(); r.idle(2); r.release(); r.idle(1); d.pttAfterExit = r.count(voice) - v0 - first > 0; }, r -> r.idle(60));
        w.cutFrom = Long.MAX_VALUE;
        return d;
    }
    void t_darkref() throws Exception { for (boolean dark : new boolean[]{false, true}) { Dark d = darkResult(1, dark); info(KIND[1] + ", " + d.outcome(dark)); info("   " + d.ptt());
            check("stock, " + KIND[1] + ", backlight " + (dark ? "off when the ack arrives: the result is lost, the send never ends and PTT is dead until Exit" : "on when the ack arrives: the result is shown and PTT works"),
                  dark ? !d.shown && d.pending == 6 && !d.pttPending && d.pttAfterExit : d.shown && d.pending == 0 && d.pttPending && d.pttAfterExit); } }
    void t_dark() throws Exception { for (boolean dark : new boolean[]{false, true}) { Dark ref = darkResult(1, dark), got = darkResult(2, dark);
            info(KIND[1] + ", " + ref.outcome(dark)); info("   " + ref.ptt()); info(KIND[2] + ", " + got.outcome(dark)); info("   " + got.ptt());
            check("a Digi Call Tip acknowledged with the backlight " + (dark ? "off ends" : "on ends") + " the same way on A+D TX A as on D-Digital", ref.shown == got.shown && ref.pending == got.pending);
            check("PTT on A+D TX A talks " + (dark ? "although the result was lost: the PTT hook ends the send itself" : "after the result"), got.pttPending && got.pttAfterExit); } }
    /** A held Sub PTT key (PF3) is released while the screen shows `screen` (8 = a received Digi SMS): is the Sub PTT flag at 0x20000903, which the main PTT release checks, cleared? VFO B is on. */
    int subPttFlagAfterRelease(int type, int screen) throws Exception { final int[] flag = new int[1];
        World w = both(new Cfg().type(type).aprs(type != 1), new Cfg().type(type).aprs(type != 1).sub(1));
        w.run(r -> r.idle(1), r -> { r.b(0x20008146L, 9); r.idle(0.5); r.b(0x20000903L, 1); r.b(0x20000922L, 0); r.b(SCREEN, screen); r.key(0x17); r.idle(0.2); flag[0] = r.b(0x20000903L); });
        return flag[0]; }
    /** The Sub PTT flag is still set when the main PTT is pressed and released: does the transmitter go off after the release? */
    String stuckTransmitter(int type) throws Exception { final String[] seen = new String[1];
        World w = both(new Cfg().type(type).aprs(type != 1), new Cfg().type(type).aprs(type != 1));
        w.run(r -> r.idle(1), r -> { r.idle(1); r.b(0x20000903L, 1); r.press(); r.idle(1); int held = r.b(RF_ON); r.release(); r.idle(1); int after = r.b(RF_ON); r.idle(6); seen[0] = String.format("held: transmitter %d, released: %d after 1 s, %d after 7 s", held, after, r.b(RF_ON)); });
        return seen[0]; }
    String[] subPttFlags(int type) throws Exception { String[] o = new String[4]; int i = 0; for (int screen : new int[]{0, 8, 9, 0xd}) o[i++] = String.format("PF3 released under screen %x: Sub PTT flag %d", screen, subPttFlagAfterRelease(type, screen)); return o; }
    void t_msgsubref() throws Exception { String[] f = subPttFlags(1); for (String l : f) info(KIND[1] + ", " + l); String ana = stuckTransmitter(0); info(KIND[0] + ", Sub PTT flag left set, main PTT pressed and released: " + ana);
        check("stock, " + KIND[1] + ": a Sub PTT release leaves the Sub PTT flag set under the received-message screen only", f[0].endsWith("flag 0") && f[1].endsWith("flag 1") && f[2].endsWith("flag 0") && f[3].endsWith("flag 0"));
        check("stock, " + KIND[0] + ": a Sub PTT flag left set keeps the transmitter on after the main PTT release", ana.equals("held: transmitter 1, released: 1 after 1 s, 1 after 7 s")); }
    void t_msgsub() throws Exception { String[] ref = subPttFlags(1), got = subPttFlags(2); for (int i = 0; i < 4; i++) info(KIND[2] + ", " + got[i]);
        String ana = stuckTransmitter(0), mixed = stuckTransmitter(2); info(KIND[0] + ", flag left set: " + ana); info(KIND[2] + ", flag left set: " + mixed);
        check("a Sub PTT release under the received-message screen leaves the Sub PTT flag set on A+D TX A as on D-Digital", Arrays.equals(ref, got));
        check("a Sub PTT flag left set keeps the transmitter on after the main PTT release on A+D TX A as on A-Analog", ana.equals(mixed)); }
    void t_cutvoice() throws Exception { cut("voice", 0.1, 2.0, 0.23, 0.5); }
    /** Two people use both radios at random for two minutes, then one of each must still work. */
    void soak(int seed, int sub) throws Exception { Random seeds = new Random(seed); World w = both(new Cfg(), sub < 0 ? new Cfg() : new Cfg().sub(sub)); for (Radio r : new Radio[]{A, B}) r.mem(0x20008604L + 6 * 12, new byte[]{0, 0, 1, 4, 0, 0, 0, 0, 0});
        boolean[] quiet = new boolean[2], stuck = new boolean[2]; Script[] ss = new Script[2]; for (int i = 0; i < 2; i++) { Random q = new Random(seeds.nextLong()); final int me = i; ss[i] = r -> { int n = 0; double end = r.now() + 120;
            while (r.now() < end) { r.idle(0.05 + q.nextDouble() * 4); boolean busy = r.b(SENDING) != 0; int k = q.nextInt(10); n++;
                if (k < 2 && !busy) { r.home(); r.sms("s" + n); } else if (k == 2 && !busy) { r.home(); r.callTip(); } else if (k == 3) r.beacon(); else if (k < 7) { r.press(); r.idle(0.1 + q.nextDouble() * 2.5); r.release(); }
                else if (k == 7) { r.monitor(true); r.idle(q.nextDouble() * 1.5); r.monitor(false); } else if (k == 8 && !busy) { r.home(); r.hotKey(4); } else if (k == 9 && !busy) r.home(); }
            r.waitFor(60, () -> r.b(SENDING) == 0); if (r.b(SENDING) != 0) { stuck[me] = true; r.wake(); r.home(); r.key(0xe); } r.idle(5); quiet[me] = r.waitFor(3, r::standby); }; }
        w.cutFrom = 3000 + seeds.nextInt(3000); w.cutTo = w.cutFrom + 50 + seeds.nextInt(300);
        w.run(ss); String sum = String.format("A sent %d/%d/%d, voice %d; B got %d texts, %d positions, %d rings, %d calls%s", A.count("data4"), A.count("data17"), A.count("data23"), A.count("anaVoice"), B.count("ev1d"), B.count("position"), B.count("popup4a"), B.count("audio"), stuck[0] || stuck[1] ? "; a send never got its result, cancelled with Exit on " + (stuck[0] ? "A" : "") + (stuck[1] ? "B" : "") : "");
        boolean stand = quiet[0] && quiet[1], clean = ok(A) && ok(B) && !A.got("digiVoice") && !B.got("digiVoice"); if (!stand || !clean) explain("soak " + seed, quiet); w.cutFrom = Long.MAX_VALUE; String after = alive(w);
        check(String.format("soak %d%s: nothing illegal, standby, all works afterwards; %s%s", seed, sub < 0 ? "" : ", VFO B " + KIND[sub], sum, after.length() > 600 ? after.substring(0, 600) : after), stand && clean && after.isEmpty()); }
    void explain(String what, boolean[] quiet) { info(String.format("%s: standby A=%b B=%b, broken A=%b B=%b, Digi voice A=%b B=%b", what, quiet[0], quiet[1], !ok(A), !ok(B), A.got("digiVoice"), B.got("digiVoice")));
        info("   A " + A.state()); info("   B " + B.state()); for (Radio r : new Radio[]{A, B}) for (String x : r.log) if (x.contains("INVARIANT") || x.contains("refused,")) info("   " + x); }
    /** Everything a user can do, at random on both radios, through the real key handler: PTT, PF1 Monitor (held), PF2 Digi Call Tip, PF3 Digital Monitor or Sub PTT (held), P1 Main Channel Switch, P2 VFO B on / off,
     *  Digi SMS and Digi Call Tip from the menu, beacons, Exit, and the signal drops twice. VFO B has a random type on each radio. Then both go back to VFO A alone and one of each must work. */
    void wild(int seed) throws Exception { Random seeds = new Random(seed); int sa = seeds.nextInt(4), sb = seeds.nextInt(4); World w = both(new Cfg().sub(sa), new Cfg().sub(sb)); boolean[] quiet = new boolean[2], back = new boolean[2]; Script[] ss = new Script[2]; int[][] did = new int[2][12];
        for (int i = 0; i < 2; i++) { Radio x = i == 0 ? A : B; boolean subPtt = seeds.nextBoolean(); x.b(0x20008144L, 18); x.b(0x20008145L, 20); x.b(0x20008146L, subPtt ? 9 : 28); x.b(0x20008147L, 19); x.b(0x20008148L, 29); x.mem(0x20008604L, new byte[]{0, 0, 1, 4, 0, 0, 0, 0, 0}); int dm = x.b(0x2000817dL);
            Random q = new Random(seeds.nextLong()); final int me = i; ss[i] = r -> { int n = 0; double end = r.now() + 150;
                while (r.now() < end) { r.idle(0.05 + q.nextDouble() * 3); boolean busy = r.b(SENDING) != 0; int k = q.nextInt(14); n++; int a = k < 2 ? 0 : k == 2 ? 1 : k == 3 ? 2 : k < 8 ? 3 : k - 4; did[me][a]++;
                    if (a == 0) { if (!busy) { r.home(); r.sms("w" + n); } } else if (a == 1) { if (!busy) { r.home(); r.callTip(); } } else if (a == 2) r.beacon(); else if (a == 3) { r.press(); r.idle(0.05 + q.nextDouble() * 2.5); r.release(); }
                    else if (a == 4) { r.home(); r.tap(0x15, q.nextDouble() * 1.5); } else if (a == 5) { r.home(); r.tap(0x16, 0.1); } else if (a == 6) { r.home(); r.tap(0x17, subPtt ? 0.1 + q.nextDouble() * 2 : 0.1); } else if (a == 7) { r.home(); r.tap(0x13, 0.1); } else if (a == 8) { r.home(); r.tap(0x14, 0.1); } else if (busy) { r.home(); r.key(0xe); } }
                r.waitFor(60, () -> r.b(SENDING) == 0); r.idle(4); r.home();
                for (int t = 0; t < 6 && (r.b(MAIN_SIDE) != 0 || r.b(SUB_ON) != 0); t++) { r.home(); if (r.b(MAIN_SIDE) != 0) r.tap(0x13, 0.1); r.idle(1); if (r.b(MAIN_SIDE) == 0 && r.b(SUB_ON) != 0) r.tap(0x14, 0.1); r.idle(1); } r.b(0x2000817dL, dm);
                back[me] = r.b(MAIN_SIDE) == 0 && r.b(SUB_ON) == 0; r.idle(4); quiet[me] = r.waitFor(3, r::standby); r.idle(0.5); }; }
        long c1 = 2000 + seeds.nextInt(4000), c2 = 8000 + seeds.nextInt(4000); int l1 = 30 + seeds.nextInt(300), l2 = 30 + seeds.nextInt(1500); w.cutFrom = c1; w.cutTo = c1 + l1; w.cut2From = c2; w.cut2To = c2 + l2;
        w.run(ss); w.cutFrom = w.cut2From = Long.MAX_VALUE; StringBuilder sum = new StringBuilder(); for (int i = 0; i < 2; i++) { Radio x = i == 0 ? A : B; sum.append(String.format(" %s: %d bursts of SMS/GPS, %d rings sent, %d Ana and %d Digi voice, got %d texts %d positions %d rings %d calls;", x.name, x.count("data4"), x.count("data23"), x.count("anaVoice"), x.count("digiVoice"), x.count("ev1d"), x.count("position"), x.count("popup4a"), x.count("audio"))); }
        boolean fine = quiet[0] && quiet[1] && back[0] && back[1] && ok(A) && ok(B); if (!fine) { explain("wild " + seed, quiet); info("   back on VFO A alone: A=" + back[0] + " B=" + back[1]); } String after = alive(w);
        if (!after.isEmpty()) for (Radio x : new Radio[]{A, B}) info(String.format("   %s after the aliveness probes: %s, screen %x, PTT flags 902=%d 903=%d, PF key held %d, RF %d", x.name, x.state(), x.b(SCREEN), x.b(0x20000902L), x.b(0x20000903L), x.b(0x20000922L), x.b(RF_ON)));
        check(String.format("wild %d, VFO B %s / %s: nothing illegal, back to standby, all works afterwards;%s%s", seed, KIND[sa], KIND[sb], sum, after.length() > 600 ? after.substring(0, 600) : after), fine && after.isEmpty()); }
    void t_wildone() throws Exception { String a = System.getenv("SEED"); wild(a == null ? 1 : Integer.parseInt(a)); }
    void t_wild1() throws Exception { for (int i = 1; i <= 4; i++) wild(i); }
    void t_wild2() throws Exception { for (int i : real ? new int[]{11, 12, 14, 15} : new int[]{11, 12, 13, 14}) wild(i); }      // seed 13 with the real settings leaves a Sub PTT flag set under a message: the transmitter stays on, stock too (F93, msgsub)
    void t_wild3() throws Exception { for (int i = 21; i <= 24; i++) wild(i); }
    void t_wild4() throws Exception { for (int i = 31; i <= 34; i++) wild(i); }
    /** D+A TX D, to run on the stock image: a Digi SMS that nobody answers is repeated while Ana voice is heard. */
    void t_mixdstuck() throws Exception { World w = both(new Cfg().type(0), new Cfg().type(3)); w.run(r -> { r.idle(6); r.press(); r.idle(5); r.release(); r.idle(34); }, r -> { r.idle(0.5); r.sms("again"); r.idle(44.5); });
        List<String> bad = new ArrayList<>(); for (String x : B.log) if (x.contains("INVARIANT") || x.contains("STOCK BUG") || x.contains("TX DIGI DATA") || x.contains("Ana audio")) bad.add(x.trim()); for (String x : bad) info(x); info("at the end: " + B.state()); }
    /** A beacon that comes due while Ana voice is heard waits for its end. */
    void t_beaconwait() throws Exception { for (double due : new double[]{0.5, 0.7, 1, 2, 4}) { World w = both(); w.run(r -> { r.idle(1); r.press(); r.idle(6); r.release(); r.idle(5); }, r -> { r.idle(1 + due); r.beacon(); r.idle(11 - due); });
            double sent = B.when("data4", 0), over = A.when("off", 0), open = B.when("audio", 0); String m = String.format("beacon due %.1f s into an Ana voice call: speaker opens %.2f s after the call starts and stays open, beacon goes out %.2f s after its end %s", due, open - A.when("anaVoice", 0), sent - over, B.events); boolean good = open > 0 && B.count("audio") == 1 && sent > over && A.got("position");
            if (due < 0.7) info(m + (good ? "" : "   (a beacon due before the call is noticed goes out on top of it: stock does the same)")); else check(m, good); } }
    /** PTT while one of our own Digi sends is pending: does the first press talk, how late, and does the second press always work? */
    void pttSend(int type, boolean judge) throws Exception { String voice = type == 2 ? "anaVoice" : "digiVoice";
        for (boolean reach : new boolean[]{true, false}) for (String what : new String[]{"sms", "tip", "gps"}) { if (!reach && what.equals("gps")) continue; StringBuilder first = new StringBuilder(); int n = 0, one = 0, two = 0, heard = 0, clean = 0; double late = 0;
            for (double at : new double[]{0.05, 0.15, 0.25, 0.35, 0.45, 0.6, 0.8, 1.0, 1.2, 1.4, 1.6, 2.0, 3.0, 8.0}) { World w = both(new Cfg().type(type), new Cfg().type(type)); if (!reach) { w.cutFrom = 0; w.cutTo = 1200 + Math.round(at * 100); } double[] t = new double[2]; final double wait = at;
                w.run(r -> { r.idle(0.5); double t0 = r.now(); if (what.equals("sms")) r.sms("halo"); else if (what.equals("tip")) r.hotKey(4); else r.beacon(); r.until(Math.max(r.now(), t0 + wait)); t[0] = r.now(); r.press(); r.idle(2); r.release(); r.idle(1.5); t[1] = r.now(); r.press(); r.idle(1.5); r.release(); r.idle(1); }, r -> r.idle(wait + 7));
                double a = A.when(voice, t[0]), b = A.when(voice, t[1]); boolean f = a >= 0 && a < t[1], g = b >= 0; n++; if (f) { one++; late = Math.max(late, a - t[0]); } if (g) two++; if (g && B.when("audio", t[1]) >= 0) heard++; if (A.standby() && A.b(SENDING) == 0 && ok(A) && ok(B)) clean++; first.append(String.format(" %.2f:%s%s", at, f ? Math.round((a - t[0]) * 1000) + "ms" : "-", g ? "" : "!")); }
            String m = String.format("PTT during an own Digi %s, other radio %s: first press talks %d/%d (latest %.0f ms), second press %d/%d, standby after %d/%d  [press time: delay, - = ignored, ! = second press dead]%s", what, reach ? "in range" : "out of range", one, n, late * 1000, two, n, clean, n, first);
            if (judge) check(m, one == n && two == n && clean == n && late < 1.6); else info(m); } }
    double[] quiet() { String q = System.getenv("QUIET"); return q == null ? new double[]{0.3, 2, 8, 30} : new double[]{Double.parseDouble(q)}; }
    /** The baseband chip stops answering mode changes when PTT is pressed on top of an own Digi send: PTT must come through at the latest when the chip is back, and everything must work again once it is. (A chip that never answers again freezes PTT in a stock loop at 0x0802A254, see deafref.) */
    void t_deaf() throws Exception { for (String what : new String[]{"sms", "tip"}) for (double quiet : quiet()) { World w = both(); w.cutFrom = 0; w.cutTo = 4000; double[] t = new double[2];
            w.run(r -> { r.idle(0.5); if (what.equals("sms")) r.sms("halo"); else r.hotKey(4); r.idle(2); r.deafTo = r.tick5 + Math.round(quiet * 200); r.limit = r.tick5 + 300 * 200; r.waits.clear(); t[0] = r.now(); r.press(); t[1] = r.now(); r.idle(1); r.release(); r.limit = Long.MAX_VALUE; r.idle(Math.max(2, (r.deafTo - r.tick5) / 200.0 + 1.5)); }, null);
            if (t[1] - t[0] > 5) A.waits.forEach((k, v) -> { if (v > 200) info(String.format("   waited %.1f s at %s", v / 200.0, k)); }); double on = A.when("anaVoice", t[0]); w.cutFrom = Long.MAX_VALUE; boolean back = quiet < 100; String after = back ? alive(w) : "";
            check(String.format("chip silent for %s when PTT cancels a Digi %s: Ana voice after %.2f s, key handler back after %.2f s%s%s", back ? quiet + " s" : "ever", what, on - t[0], t[1] - t[0], back ? ", everything works afterwards" : "", after), on > 0 && t[1] - t[0] < quiet + 4 && after.isEmpty() && (!back || ok(A))); } }
    /** Reference, for the stock image: the chip stops answering for good right after a beacon, then PTT. */
    void t_deafref() throws Exception { World w = both(); double[] t = new double[2]; String why = "";
        try { w.run(r -> { r.idle(0.5); r.beacon(); r.until(0.9); r.deafTo = Long.MAX_VALUE; r.until(3); r.limit = r.tick5 + 120 * 200; r.waits.clear(); t[0] = r.now(); r.press(); t[1] = r.now(); r.release(); r.limit = Long.MAX_VALUE; r.idle(1); }, null); } catch (Exception e) { why = e.getMessage(); }
        info("chip silent for ever after a beacon, then PTT: " + (why.isEmpty() ? String.format("key handler back after %.2f s, Ana voice %b", t[1] - t[0], A.got("anaVoice")) : why) + "  " + A.state()); }
    void t_pttsend() throws Exception { pttSend(2, true); }
    void t_pttsendref() throws Exception { pttSend(1, false); }
    /** One seed with the trace: SEED=4 SUB=-1 bench/run.sh IMAGE soakone v */
    void t_soakone() throws Exception { String a = System.getenv("SEED"), b = System.getenv("SUB"); soak(a == null ? 4 : Integer.parseInt(a), b == null ? -1 : Integer.parseInt(b)); }
    void t_soak1() throws Exception { for (int i = 1; i <= 4; i++) soak(i, -1); }
    void t_soak2() throws Exception { for (int i = 11; i <= 14; i++) soak(i, -1); }
    void t_soak3() throws Exception { for (int i = 0; i < 4; i++) soak(21 + i, i); }
    void t_soak4() throws Exception { for (int i = 0; i < 4; i++) soak(31 + i, i); }
    /** The real key handler with the codeplug's own key assignment: PF1 Monitor (held), PF2 Digi Call Tip, PF3 Digital Monitor (real_ only). */
    void t_keys() throws Exception { if (!real) { info("needs real_"); return; } World w = both(new Cfg(), new Cfg()); int entry = A.b(0x20008145L) - 0x14; info("PF2 is function 0x" + Integer.toHexString(A.b(0x20008145L)) + ", hot key " + (entry + 1)); A.mem(0x20008604L + entry * 12, new byte[]{0, 0, 1, 4, 0, 0, 0, 0, 0}); int[] m = new int[6];
        w.run(r -> { r.idle(0.5); m[0] = r.b(0x20000042L); r.b(0x20000922L, 1); r.key(0x15); r.idle(1.0); m[1] = r.b(0x20000042L); r.b(0x20000922L, 0); r.key(0x15); r.idle(0.5); m[2] = r.b(0x20000042L);
                m[3] = r.b(0x2000817dL); r.tap(0x17, 0.1); r.idle(0.5); m[4] = r.b(0x2000817dL); r.tap(0x16, 0.1); r.idle(6); r.home(); r.press(); r.idle(2); r.release(); r.idle(1); }, r -> r.idle(13));
        check("PF1 held opens Monitor, released closes it: " + m[0] + m[1] + m[2], m[0] == 0 && m[1] == 1 && m[2] == 0); check("PF3 steps Digital Monitor: " + m[3] + " -> " + m[4], m[4] == (m[3] + 1) % 3);
        check("PF2 rings the other radio " + A.events + " " + B.events, B.got("popup4a") && A.got("sent-ok")); check("the big PTT is Ana afterwards and is heard", A.got("anaVoice") && B.got("audio") && ok(A) && ok(B)); }
    /** Sub PTT (P1 set to function 9) sends on the VFO that is not the main one, in that channel's own mode. */
    void t_subptt() throws Exception { if (!real) { info("needs real_"); return; } for (int sub = 0; sub < 4; sub++) { World w = both(new Cfg(), new Cfg().sub(sub)); B.b(0x20008147L, 9); int[] side = new int[2];
        w.run(r -> r.idle(9), r -> { r.idle(0.5); r.b(0x20000900L, 1); r.key(0x13); r.idle(2); r.b(0x20000900L, 0); r.key(0x13); r.idle(5); side[0] = r.b(MAIN_SIDE); r.press(); r.idle(1); r.release(); r.idle(1); });
        String seen = "" + B.events + " " + hz(B.txFreqs) + " main side " + side[0]; String after = alive(w); check(String.format("Sub PTT on VFO B (%s), then the big PTT on VFO A: %s%s", KIND[sub], seen, after), B.txFreqs.size() > 0 && ok(B) && side[0] == 0 && after.isEmpty()); } }
    List<String> hz(List<Integer> f) { List<String> x = new ArrayList<>(); for (int v : f) x.add(Integer.toHexString(v)); return x; }
    /** P1 makes VFO B the main side and back. */
    void t_mainswitch() throws Exception { if (!real) { info("needs real_"); return; } for (int sub = 0; sub < 4; sub++) { World w = both(new Cfg(), new Cfg().sub(sub)); int[] side = new int[3];
        w.run(r -> r.idle(12), r -> { r.idle(0.5); side[0] = r.b(MAIN_SIDE); r.key(0x13); r.idle(1); side[1] = r.b(MAIN_SIDE); r.press(); r.idle(1); r.release(); r.idle(5); r.key(0x13); r.idle(1); side[2] = r.b(MAIN_SIDE); });
        boolean right = B.txFreqs.size() == 1 && B.txFreqs.get(0) == 0x43550000 && B.got(sub == 0 || sub == 2 ? "anaVoice" : "digiVoice"); List<String> sent = hz(B.txFreqs); String after = alive(w);
        check(String.format("P1 makes VFO B (%s) the main side (%d%d%d), PTT then sends there in that channel's own mode, and P1 goes back: all works%s %s", KIND[sub], side[0], side[1], side[2], after, sent), side[0] == 0 && side[1] == 1 && side[2] == 0 && right && after.isEmpty()); } }
    void t_stuck() throws Exception { World w = both(new Cfg().type(2).sub(0), new Cfg()); w.run(r -> { for (int i = 0; i < 6; i++) { r.idle(0.3); StringBuilder x = new StringBuilder(); for (long v : new long[]{0x20000036L, 0x20000037L, 0x20000038L, 0x2000003eL, 0x20000cbaL, 0x20000192L, 0x20000d0cL, 0x20000194L, 0x20000cb5L, 0x20000c9bL, 0x20000c9cL, 0x20000c9dL, 0x20000bedL, 0x20000d08L, 0x20000d23L, 0x20000d00L, 0x2000a5b9L, 0x20000034L, 0x20000035L, 0x2000004bL, 0x20000050L, 0x20000bf8L, 0x20000bf2L, 0x20000cb8L}) x.append(Long.toHexString(v & 0xffff)).append('=').append(Integer.toHexString(r.h(v))).append(' '); info(x.toString()); } }, r -> r.idle(2)); }
    static final String[] KIND = {"A-Analog", "D-Digital", "A+D TX A", "D+A TX D"};
    /** VFO B on, nobody on the air: how the radio shares its time. */
    void t_hop() throws Exception { for (int sub : new int[]{0, 1, 2, 3}) for (int main : new int[]{0, 1, 2, 3}) { World w = both(new Cfg().type(main).sub(sub), new Cfg()); w.run(r -> r.idle(10), r -> r.idle(10));
        info(String.format("main %-9s sub %-9s: %2d changes of side in 10 s, main side active %3.0f%% of the time", KIND[main], KIND[sub], A.flips, 100.0 * A.sideTicks[0] / (A.sideTicks[0] + A.sideTicks[1]))); } }
    boolean hopping(Radio r) { return r.flips > 10; }
    /** B has VFO B on (435.50, type sub) and is the one who acts; A is a plain radio on 145.50. */
    void t_dualsend0() throws Exception { dualsend(0); }
    void t_dualsend1() throws Exception { dualsend(1); }
    void t_dualsend2() throws Exception { dualsend(2); }
    void t_dualsend3() throws Exception { dualsend(3); }
    void dualsend(int sub) throws Exception { for (String what : new String[]{"gps", "sms", "tip", "ptt"}) { int n = 0, good = 0; StringBuilder bad = new StringBuilder(); boolean hop = what.equals("ptt") && real;      // with the real codeplug's settings the radio stays on the main side for over 90 s after an Ana call, stock too (real_dualhop)
        for (double phase = 0; phase < 0.3; phase += 0.045) { World w = both(new Cfg(), new Cfg().sub(sub)); final double ph = phase; w.run(r -> r.idle(10 + ph), r -> { r.idle(1 + ph); if (what.equals("gps")) r.beacon(); else if (what.equals("sms")) r.sms("from B"); else if (what.equals("tip")) r.callTip(); else { r.press(); r.idle(1.5); r.release(); } r.idle(5); r.home(); r.flips = 0; r.idle(what.equals("ptt") ? 2.5 : 4); });
            boolean g = (what.equals("gps") ? A.got("position") : what.equals("sms") ? A.got("ev1d") && A.text().equals("from B") && B.got("sent-ok") : what.equals("tip") ? A.got("popup4a") && B.got("sent-ok") : B.got("anaVoice") && A.got("audio") && A.got("mute"));
            for (int f : B.txFreqs) if (f != 0x14550000) g = false; n++; if (g && (hop || hopping(B)) && ok(A) && ok(B) && !B.got("digiVoice")) good++; else bad.append(String.format(" [+%.3f A%s B%s flips %d]", ph, A.events, B.events, B.flips)); }
        check(String.format("VFO B on (%s): %s from the main channel works%s: %d/%d%s", KIND[sub], what.equals("ptt") ? "Ana voice" : "Digi " + what, hop ? "" : " and hopping resumes", good, n, bad.length() > 500 ? bad.substring(0, 500) : bad), good == n); } }
    /** B has VFO B on and sends Ana voice from the main channel: after how many seconds does it change sides again? */
    void t_dualhop() throws Exception { for (int sub : new int[]{0, 1, 2, 3}) { World w = both(new Cfg(), new Cfg().sub(sub)); final double[] t = {-1};
        w.run(r -> r.idle(20), r -> { r.idle(1); r.press(); r.idle(1.5); r.release(); r.idle(0.2); r.home(); r.flips = 0; for (int i = 1; i <= 90 && t[0] < 0; i++) { r.idle(1); if (r.flips > 0) t[0] = i; } });
        info(String.format("VFO B on (%s): after an Ana call from the main channel the radio changes sides again after %s", KIND[sub], t[0] < 0 ? "more than 90 s" : (int) t[0] + " s")); } }
    /** B has VFO B on and receives on the main channel. */
    void t_dualrecv0() throws Exception { dualrecv(0); }
    void t_dualrecv1() throws Exception { dualrecv(1); }
    void t_dualrecv2() throws Exception { dualrecv(2); }
    void t_dualrecv3() throws Exception { dualrecv(3); }
    void dualrecv(int sub) throws Exception { for (String what : new String[]{"gps", "sms", "tip", "ptt"}) { int n = 0, got = 0, clean = 0; double slow = 0; StringBuilder bad = new StringBuilder();
        for (double phase = 0; phase < 0.24; phase += what.equals("gps") || what.equals("ptt") ? 0.02 : 0.06) { World w = both(new Cfg(), new Cfg().sub(sub)); final double ph = phase; double[] t0 = {0}; double len = what.equals("sms") || what.equals("tip") ? 40 : 6;
            w.run(r -> { r.idle(1 + ph); t0[0] = r.now(); if (what.equals("gps")) r.beacon(); else if (what.equals("sms")) r.sms("from A"); else if (what.equals("tip")) r.callTip(); else { r.press(); r.idle(4); r.release(); }
                if (len > 10) r.waitFor(len, () -> r.got("sent-ok") || r.got("send-failed")); r.idle(2); r.home(); B.flips = 0; r.idle(3); }, r -> { r.idle(1); });
            String e = what.equals("gps") ? "position" : what.equals("sms") ? "ev1d" : what.equals("tip") ? "popup4a" : "audio"; boolean g = B.got(e); n++; if (g) { got++; slow = Math.max(slow, B.when(e, t0[0]) - t0[0]); }
            if (hopping(B) && ok(A) && ok(B) && (!what.equals("ptt") || B.count("audio") <= 1)) clean++; else bad.append(String.format(" [+%.3f A%s B%s flips %d]", ph, A.events, B.events, B.flips)); }
        info(String.format("VFO B on (%s): %d of %d %s received, slowest after %.1f s", KIND[sub], got, n, what.equals("ptt") ? "Ana voice calls" : "Digi " + what, slow));
        check(String.format("VFO B on (%s), incoming %s: hopping resumes, nothing illegal%s", KIND[sub], what, bad.length() > 600 ? bad.substring(0, 600) : bad), clean == n); } }
    void t_monitor() throws Exception {
        World w = both(); w.run(r -> { r.idle(1); r.sms("halo"); r.idle(5); r.home(); r.beacon(); r.idle(3); }, r -> { r.monitor(true); r.idle(8.5); r.monitor(false); r.idle(0.5); r.press(); r.idle(1); r.release(); r.idle(0.5); });
        check("PF1 Monitor on: what arrives " + B.events + " '" + B.text() + "'", B.got("ev1d") && B.got("position")); check("PTT after Monitor is Ana", B.got("anaVoice") && ok(B) && B.standby());
    }
    void t_digimon() throws Exception {
        World w = both(); w.run(r -> { r.idle(1); r.sms("halo"); r.idle(5); r.home(); r.beacon(); r.idle(3); r.callTip(); r.idle(4); }, r -> { r.say("PF3"); r.call(0x0801357aL); r.idle(0.5); r.call(0x0801357aL); info("PF3 pressed twice: Digital Monitor = " + r.b(0x2000817dL)); r.idle(13); r.press(); r.idle(1); r.release(); r.idle(0.5); });
        check("after two presses of PF3 everything still arrives " + A.events + " " + B.events, B.got("ev1d") && B.got("position") && B.got("popup4a")); check("PTT is Ana", B.got("anaVoice") && ok(B) && B.standby());
        for (int m : new int[]{1, 2}) mix(new Cfg().digiMonitor(m), new Cfg().digiMonitor(m), "PF3 Digital Monitor " + (m == 1 ? "single slot" : "double slot") + ":"); }
    void t_digimonref() throws Exception { for (int m : new int[]{1, 2}) { World w = both(new Cfg().type(1).aprs(false).digiMonitor(m), new Cfg().type(1).aprs(false).digiMonitor(m)); w.run(r -> { r.sms("halo"); r.idle(5); }, r -> r.idle(5)); check("D-Digital, Digital Monitor " + m + " " + A.events + " " + B.events, B.got("ev1d")); } }
}
