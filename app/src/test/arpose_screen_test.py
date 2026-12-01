#!/usr/bin/env python3
"""Section 7 test 1: Mounted mode untouched for N minutes - the screen must stay on and the run must continue.

    adb reverse tcp:8775 tcp:8775
    python arpose_screen_test.py --adb <adb> [--minutes 10]
Temporarily sets the phone's screen-off timeout to 15 s (so only FLAG_KEEP_SCREEN_ON can keep it awake) and restores it.
Launch the app with: --es mode mounted --es server ws://127.0.0.1:8775/arpose
"""
import argparse
import asyncio
import json
import subprocess
import time

import websockets

ap = argparse.ArgumentParser()
ap.add_argument("--adb", required=True)
ap.add_argument("--minutes", type=float, default=10)
ap.add_argument("--port", type=int, default=8775)
ap.add_argument("--keep-timeout", action="store_true", help="do not touch the phone screen-off timeout")
ap.add_argument("--session", default="U_SCR_s01")
ap.add_argument("--lead", type=int, default=4, help="seconds between connect and run start (time to unplug)")
ap.add_argument("--no-adb", action="store_true", help="never call adb after startup (phone unplugged: battery test)")
args = ap.parse_args()
SESSION = args.session
RUN = f"{SESSION}_r1"
results = []


def adb(*a):
    return subprocess.run([args.adb, "shell", *a], capture_output=True, text=True).stdout.strip()


def check(name, ok, detail=""):
    results.append(ok)
    print(f"  [{'PASS' if ok else 'FAIL'}] {name} {detail}", flush=True)


async def main():
    q = asyncio.Queue()
    hb, acks = [], {}
    cur = {"ws": None}  # latest connection: the app may reconnect at any time

    async def handler(ws):
        async def reader():
            try:
                async for raw in ws:
                    m = json.loads(raw)
                    if m.get("type") == "heartbeat":
                        hb.append(m)
                    elif m.get("type") == "ack" and m.get("seq") in acks:
                        acks[m["seq"]].set_result(m)
                    elif m.get("type") == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
                        r = time.perf_counter_ns()
                        await ws.send(json.dumps({"type": "time_sync", "v": 1, "id": m["id"],
                                                  "t_orin_recv_ns": r, "t_orin_send_ns": time.perf_counter_ns()}))
            except websockets.ConnectionClosed:
                pass
        t = asyncio.ensure_future(reader())
        cur["ws"] = ws
        await q.put(ws)
        await ws.wait_closed()
        t.cancel()

    seq = 0

    async def cmd(ws, action, **kw):
        nonlocal seq
        seq += 1
        acks[seq] = asyncio.get_event_loop().create_future()
        await cur["ws"].send(json.dumps({"type": "command", "v": 1, "seq": seq, "action": action, **kw}))
        return await asyncio.wait_for(acks[seq], 30)

    old_timeout = "" if args.no_adb else adb("settings", "get", "system", "screen_off_timeout")
    if not args.keep_timeout:
        adb("settings", "put", "system", "screen_off_timeout", "15000")
        print(f"screen_off_timeout {old_timeout} -> 15000 ms (restored at the end)", flush=True)
    try:
        async with websockets.serve(handler, "0.0.0.0", args.port):
            print("waiting for the phone...", flush=True)
            ws = await asyncio.wait_for(q.get(), 120)
            await asyncio.sleep(args.lead)
            await cmd(ws, "begin_session", session_id=SESSION)
            await cmd(ws, "reset_origin")
            s = await cmd(ws, "start_recording", run_id=RUN, session_id=SESSION)
            print(f"run started: {s.get('file')}; leaving the phone untouched for {args.minutes} min", flush=True)
            t0 = time.time()
            awake_samples, never_stopped = [], True
            while time.time() - t0 < args.minutes * 60:
                await asyncio.sleep(30)
                if args.no_adb:  # no cable: judge by frames still flowing (the app holds FLAG_KEEP_SCREEN_ON)
                    awake = bool(hb) and hb[-1].get("fps", 0) >= 20
                else:
                    awake = "mWakefulness=Awake" in adb("dumpsys", "power")
                h = hb[-1] if hb else {}
                awake_samples.append(awake)
                if not (h.get("recording") and h.get("run_id") == RUN):
                    never_stopped = False
                print(f"  t={int(time.time() - t0):4d}s awake={awake} rows={h.get('rows')} tracking={h.get('tracking')} fps={h.get('fps')} "
                      f"thermal={h.get('thermal')} battery={h.get('battery')}", flush=True)
            e = await cmd(ws, "stop_recording", run_id=RUN)
            secs = args.minutes * 60
            check("screen stayed awake at every 30 s check", all(awake_samples), f"({sum(awake_samples)}/{len(awake_samples)})")
            check("run stayed active the whole time (same run id)", never_stopped)
            check(f"rows >= {secs:.0f} s x 25 fps", e.get("rows", 0) >= secs * 25, f"(rows={e.get('rows')}, {e.get('rows', 0) / secs:.1f} Hz)")
            check("dropped == 0", e.get("dropped") == 0, f"(jumps={e.get('jumps')}, max_jump_mm={e.get('max_jump_mm')})")
            lst = await cmd(ws, "list_files")
            check("exactly one file for the run", sum(1 for f in lst.get("files", []) if RUN in f["name"]) == 1)
            bad = results.count(False)
            print(f"\nRESULT: {'ALL PASS' if not bad else str(bad) + ' FAILED'}", flush=True)
    finally:
        if not args.keep_timeout:
            adb("settings", "put", "system", "screen_off_timeout", old_timeout or "60000")
            print(f"screen_off_timeout restored to {old_timeout}", flush=True)


asyncio.run(main())
