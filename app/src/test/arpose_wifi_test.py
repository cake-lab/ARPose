#!/usr/bin/env python3
"""Section 7 test 4: Wi-Fi off for 20 s during a run. Recording must continue, the app must reconnect within 31 s
and the stop ack must carry the full row count.

The phone must reach this PC over Wi-Fi (NOT adb reverse: a USB tunnel would hide the drop):
    python arpose_wifi_test.py --adb <adb>
    adb shell am start -n com.harsh.arpose/.MainActivity --es mode mounted --es server ws://<pc-wifi-ip>:8775/arpose
"""
import argparse
import asyncio
import json
import subprocess
import time

import websockets

ap = argparse.ArgumentParser()
ap.add_argument("--adb", required=True)
ap.add_argument("--port", type=int, default=8775)
ap.add_argument("--off-seconds", type=int, default=20)
args = ap.parse_args()
SESSION = "U_WIFI_" + time.strftime("%H%M%S") + "_s01"
RUN = SESSION + "_r1"
results = []


def adb(*a):
    return subprocess.run([args.adb, "shell", *a], capture_output=True, text=True).stdout.strip()


def check(name, ok, detail=""):
    results.append(ok)
    print(f"  [{'PASS' if ok else 'FAIL'}] {name} {detail}", flush=True)


async def main():
    conns = asyncio.Queue()
    state = {"ws": None, "hb": [], "acks": {}}

    async def handler(ws):
        async def reader():
            try:
                async for raw in ws:
                    m = json.loads(raw)
                    if m.get("type") == "heartbeat":
                        state["hb"].append(m)
                    elif m.get("type") == "ack" and m.get("seq") in state["acks"]:
                        f = state["acks"][m["seq"]]
                        if not f.done():
                            f.set_result(m)
                    elif m.get("type") == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
                        r = time.perf_counter_ns()
                        await ws.send(json.dumps({"type": "time_sync", "v": 1, "id": m["id"],
                                                  "t_orin_recv_ns": r, "t_orin_send_ns": time.perf_counter_ns()}))
            except websockets.ConnectionClosed:
                pass
        t = asyncio.ensure_future(reader())
        state["ws"] = ws
        await conns.put((time.time(), ws))
        await ws.wait_closed()
        t.cancel()

    seq = 0

    async def cmd(action, **kw):
        nonlocal seq
        seq += 1
        state["acks"][seq] = asyncio.get_event_loop().create_future()
        await state["ws"].send(json.dumps({"type": "command", "v": 1, "seq": seq, "action": action, **kw}))
        return await asyncio.wait_for(state["acks"][seq], 30)

    try:
        async with websockets.serve(handler, "0.0.0.0", args.port):
            print("waiting for the phone (over Wi-Fi)...", flush=True)
            _, ws = await asyncio.wait_for(conns.get(), 180)
            print("phone connected:", ws.remote_address, flush=True)
            await asyncio.sleep(4)
            await cmd("begin_session", session_id=SESSION)
            await cmd("reset_origin")
            s = await cmd("start_recording", run_id=RUN, session_id=SESSION)
            print("run started:", s.get("file"), flush=True)
            await asyncio.sleep(10)
            rows_before = state["hb"][-1]["rows"]
            t_off = time.time()
            adb("svc", "wifi", "disable")
            print(f"Wi-Fi OFF for {args.off_seconds} s", flush=True)
            await asyncio.sleep(args.off_seconds)
            adb("svc", "wifi", "enable")
            t_on = time.time()
            print("Wi-Fi ON; waiting for the app to reconnect...", flush=True)
            try:
                t_conn, _ = await asyncio.wait_for(conns.get(), 90)
                reconnect_s = t_conn - t_on
            except asyncio.TimeoutError:
                reconnect_s = None
            check("app reconnected within 31 s of Wi-Fi coming back", reconnect_s is not None and reconnect_s <= 31,
                  f"({reconnect_s:.1f} s)" if reconnect_s is not None else "(never)")
            if reconnect_s is None:
                return
            await asyncio.sleep(5)
            h = state["hb"][-1]
            check("same run still recording after the outage", h.get("recording") and h.get("run_id") == RUN)
            check("rows kept growing while offline (>= 25 fps x outage)", h["rows"] - rows_before >= 25 * args.off_seconds,
                  f"({rows_before} -> {h['rows']})")
            e = await cmd("stop_recording", run_id=RUN)
            elapsed = time.time() - t_off + 10
            expected = int(elapsed * 25)
            check("stop ack has the full row count", e.get("ok") and e.get("rows", 0) >= expected,
                  f"(rows={e.get('rows')}, >= {expected} expected at 25 fps over ~{elapsed:.0f} s; dropped={e.get('dropped')})")
            lst = await cmd("list_files")
            check("exactly one file for the run", sum(1 for f in lst.get("files", []) if RUN in f["name"]) == 1)
            bad = results.count(False)
            print(f"\nRESULT: {'ALL PASS' if not bad else str(bad) + ' FAILED'}", flush=True)
    finally:
        adb("svc", "wifi", "enable")


asyncio.run(main())
