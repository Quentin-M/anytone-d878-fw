#!/usr/bin/env python3
"""par.py stock|IMAGE SCENARIO|SUITE...   runs the scenarios in parallel (4 workers, one Ghidra project copy each) and prints the logs in order.

Suites: all (neutral settings, must be green on the patched image), real (a real codeplug's settings, needs work/settings.bin, must be green),
red (must be red on the stock image: what the patch adds). Exit code 1 as soon as one check failed."""
import concurrent.futures as cf, os, queue, shutil, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WORKERS = int(os.environ.get("WORKERS", 4))
SUITES = {
    "all": """sms calltip pf2 gps mix mixdigital formats noconfirm long stranger ptt pttsend voice strict_voice harsh_voice beaconvoice harsh_beaconvoice
              sweep race delivery retry busy cross monitor digimon silent hop dualsend0 dualsend1 dualsend2 dualsend3 dualrecv0 dualrecv1 dualrecv2 dualrecv3
              cutsms cutgps cuttip cutvoice soak1 soak2 soak3 soak4""".split(),
    "real": """real_sms real_calltip real_pf2 real_gps real_mix real_mixdigital real_formats real_noconfirm real_long real_stranger real_ptt real_pttsend real_voice
               real_strict_voice real_harsh_voice real_beaconvoice real_harsh_beaconvoice real_sweep real_race real_delivery real_retry real_busy real_cross real_monitor
               real_digimon real_notone real_keys real_subptt real_mainswitch real_dualsend0 real_dualsend1 real_dualsend2 real_dualsend3 real_soak1 real_soak3""".split(),
    "red": "sms calltip pf2 mix busy pttsend".split(),
}
scenarios = [s for a in sys.argv[2:] for s in SUITES.get(a, [a])]
free = queue.Queue()
for i in range(1, WORKERS + 1):
    copy = f"work/ghidra-{i}"
    if not os.path.isdir(f"{ROOT}/{copy}"):
        shutil.copytree(f"{ROOT}/work/ghidra", f"{ROOT}/{copy}", ignore=shutil.ignore_patterns("*.lock*"))
    free.put(copy)


def run(scenario):
    project = free.get()
    try:
        return scenario, subprocess.run([ROOT + "/bench/run.sh", sys.argv[1], scenario], env={**os.environ, "GHIDRA_PROJECT": project},
                                        capture_output=True, text=True).stdout
    finally:
        free.put(project)


ok = bad = 0
with cf.ThreadPoolExecutor(WORKERS) as ex:
    for s, out in ex.map(run, scenarios):
        res = [l for l in out.splitlines() if l.startswith("RESULT")]
        if res:
            print("\n".join(l for l in out.splitlines() if not l.startswith("RESULT")), flush=True)
            ok += int(res[-1].split("pass=")[1].split()[0]); bad += int(res[-1].split("fail=")[1].split()[0])
        else:
            print(f"NO RESULT {s}\n{out[-1500:]}", flush=True); bad += 1
print(f"TOTAL {sys.argv[1]}: pass={ok} fail={bad}")
sys.exit(bad > 0)
