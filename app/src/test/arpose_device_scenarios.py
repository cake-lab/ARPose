#!/usr/bin/env python3
"""Device scenarios for the Mounted Recorder (section 7 items 2, 5, 10) against a phone on adb.

    adb reverse tcp:8775 tcp:8775
    python arpose_device_scenarios.py --adb <path-to-adb>

Drives the phone with adb (power button, taps, force-stop) while acting as the Orin.
The app must already be launched in mounted mode with --es server ws://127.0.0.1:8775/arpose.
"""
import argparse
import asyncio
import json
import subprocess
import time

import websockets

SESSION = "U_DEV_" + time.strftime("%H%M%S") + "_s01"  # unique per run: no clash with files from earlier runs
results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(f"  [{'PASS' if ok else 'FAIL'}] {name} {detail}", flush=True)


class Orin:
    def __init__(self, ws):
        self.ws, self.seq, self.waiters, self.hb, self.msgs = ws, 0, {}, [], []

    async def reader(self):
        try:
            async for raw in self.ws:
                m = json.loads(raw)
                self.msgs.append(m)
                if m.get("type") == "ack" and m.get("seq") in self.waiters:
                    f = self.waiters[m["seq"]]
                    if not f.done():
                        f.set_result(m)
                elif m.get("type") == "heartbeat":
                    self.hb.append(m)
                elif m.get("type") == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
                    r = time.perf_counter_ns()
                    await self.ws.send(json.dumps({"type": "time_sync", "v": 1, "id": m["id"],
                                                   "t_orin_recv_ns": r, "t_orin_send_ns": time.perf_counter_ns()}))
        except websockets.ConnectionClosed:
            pass

    async def cmd(self, action, timeout=20, **kw):
        self.seq += 1
        f = asyncio.get_event_loop().create_future()
        self.waiters[self.seq] = f
        await self.ws.send(json.dumps({"type": "command", "v": 1, "seq": self.seq, "action": action, **kw}))
        return await asyncio.wait_for(f, timeout)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", required=True)
    ap.add_argument("--port", type=int, default=8775)
    args = ap.parse_args()

    def adb(*a):
        return subprocess.run([args.adb, "shell", *a], capture_output=True, text=True).stdout.strip()

    conns = None

    async def handler(ws):
        o = Orin(ws)
        t = asyncio.ensure_future(o.reader())
        await conns.put(o)
        await ws.wait_closed()
        t.cancel()

    async def run():
        nonlocal conns
        conns = asyncio.Queue()
        async with websockets.serve(handler, "0.0.0.0", args.port):
            print("waiting for the phone...", flush=True)
            o = await asyncio.wait_for(conns.get(), 120)
            await asyncio.sleep(3)

            print("scenario: lifecycle (screen off/on) + touch lock during a run")
            await o.cmd("begin_session", session_id=SESSION)
            a = await o.cmd("reset_origin")
            s = await o.cmd("start_recording", run_id=f"{SESSION}_r1", session_id=SESSION)
            check("run started", s.get("ok"), s.get("file", ""))
            await asyncio.sleep(5)
            rows_before_off = o.hb[-1]["rows"]
            adb("input", "keyevent", "KEYCODE_SLEEP")
            await asyncio.sleep(6)
            adb("input", "keyevent", "KEYCODE_WAKEUP")
            adb("wm", "dismiss-keyguard")
            await asyncio.sleep(8)
            h = o.hb[-1]
            check("same run still active after screen off/on", h["recording"] and h["run_id"] == f"{SESSION}_r1")
            check("rows kept growing after resume", h["rows"] > rows_before_off + 60, f"({rows_before_off} -> {h['rows']})")
            print(f"    heartbeat after resume: tracking={h['tracking']} session_broken={h['session_broken']} fps={h['fps']}")
            for _ in range(20):
                adb("input", "tap", "540", "1400")
                adb("input", "keyevent", "KEYCODE_BACK")
            await asyncio.sleep(3)
            h2 = o.hb[-1]
            check("20 taps + back presses did not stop or change the run", h2["recording"] and h2["run_id"] == f"{SESSION}_r1")
            e1 = await o.cmd("stop_recording", run_id=f"{SESSION}_r1")
            check("stop ack has rows and sha256", e1.get("ok") and e1.get("rows", 0) > 0 and bool(e1.get("sha256")),
                  f"(rows={e1.get('rows')}, dropped={e1.get('dropped')}, jumps={e1.get('jumps')})")
            lst = await o.cmd("list_files")
            names = [f["name"] for f in lst.get("files", [])]
            check("exactly one file for run r1 (no second file)", sum(1 for n in names if f"{SESSION}_r1" in n) == 1)

            print("scenario: crash recovery (force-stop during a run)")
            await o.cmd("end_session", session_id=SESSION)
            await o.cmd("begin_session", session_id=SESSION + "b")
            await o.cmd("reset_origin")
            s2 = await o.cmd("start_recording", run_id=f"{SESSION}b_crash", session_id=SESSION + "b")
            crash_file = s2.get("file")
            await asyncio.sleep(6)
            rows_at_kill = o.hb[-1]["rows"]
            adb("am", "force-stop", "com.harsh.arpose")
            await asyncio.sleep(2)
            adb("am", "start", "-n", "com.harsh.arpose/.MainActivity", "--es", "mode", "mounted",
                "--es", "server", f"ws://127.0.0.1:{args.port}/arpose")
            o2 = await asyncio.wait_for(conns.get(), 90)
            await asyncio.sleep(6)  # pending-file recovery runs at start
            lst2 = await o2.cmd("list_files")
            f = next((x for x in lst2.get("files", []) if x["name"] == crash_file), None)
            check("crashed run's file is visible (IS_PENDING cleared) after restart", f is not None, crash_file or "")
            if f:
                check("rows lost to the crash <= ~1 s (flush interval)", f.get("rows", 0) >= rows_at_kill - 45,
                      f"(heartbeat rows at kill={rows_at_kill}, file rows={f.get('rows')})")
            bad = results.count(False)
            print(f"\nRESULT: {'ALL PASS' if not bad else str(bad) + ' FAILED'}", flush=True)

    asyncio.run(run())


if __name__ == "__main__":
    main()
