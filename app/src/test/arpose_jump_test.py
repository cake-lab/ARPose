#!/usr/bin/env python3
"""Section 7 test 9: provoke an ARCore map correction (jump) by walking away and back.

Run on the PC, launch the app in mounted mode pointing at this PC over Wi-Fi, unplug the phone, then walk ~3 m away
and back in a direction with few visual features (blank wall, plain corridor, dark room).

    python arpose_jump_test.py [--lead 30] [--seconds 150]
Result (also written to arpose_jump_test_result.json next to this script): jumps flagged, max step in mm, farthest
distance from the start, tracking-lost time. "No jump happened" is a valid outcome; the report says so.
"""
import argparse
import asyncio
import json
import math
import os
import time

import websockets

ap = argparse.ArgumentParser()
ap.add_argument("--port", type=int, default=8775)
ap.add_argument("--lead", type=int, default=30, help="seconds between connect and run start (time to unplug)")
ap.add_argument("--seconds", type=int, default=150, help="run length")
args = ap.parse_args()
SESSION = "U_JMP_" + time.strftime("%H%M%S") + "_s01"
RUN = SESSION + "_r1"


async def main():
    q = asyncio.Queue()
    st = {"ws": None, "hb": [], "mon": [], "acks": {}}

    async def handler(ws):
        async def reader():
            try:
                async for raw in ws:
                    m = json.loads(raw)
                    t = m.get("type")
                    if t == "heartbeat":
                        st["hb"].append(m)
                    elif t == "pose_monitor":
                        st["mon"].append((time.time(), m))
                    elif t == "ack" and m.get("seq") in st["acks"]:
                        f = st["acks"][m["seq"]]
                        if not f.done():
                            f.set_result(m)
                    elif t == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
                        r = time.perf_counter_ns()
                        await ws.send(json.dumps({"type": "time_sync", "v": 1, "id": m["id"],
                                                  "t_orin_recv_ns": r, "t_orin_send_ns": time.perf_counter_ns()}))
            except websockets.ConnectionClosed:
                pass
        t = asyncio.ensure_future(reader())
        st["ws"] = ws
        await q.put(ws)
        await ws.wait_closed()
        t.cancel()

    seq = 0

    async def cmd(action, **kw):
        nonlocal seq
        seq += 1
        st["acks"][seq] = asyncio.get_event_loop().create_future()
        await st["ws"].send(json.dumps({"type": "command", "v": 1, "seq": seq, "action": action, **kw}))
        return await asyncio.wait_for(st["acks"][seq], 30)

    async with websockets.serve(handler, "0.0.0.0", args.port):
        print("waiting for the phone...", flush=True)
        await asyncio.wait_for(q.get(), 300)
        print(f"phone connected. You have {args.lead} s to unplug it and stand where you will start.", flush=True)
        await asyncio.sleep(args.lead)
        await cmd("begin_session", session_id=SESSION)
        o = await cmd("reset_origin")
        if not o.get("ok"):
            print("reset_origin failed (", o.get("error"), ") - the phone must see a lit, textured scene at the start", flush=True)
            return
        await cmd("set_monitor", hz=10)
        s = await cmd("start_recording", run_id=RUN, session_id=SESSION)
        print(f"RUN STARTED ({args.seconds} s): {s.get('file')}  -> walk ~3 m away and back now", flush=True)
        t0 = time.time()
        start_p = None
        far = 0.0
        jumps = []
        lost_s = 0.0
        last_t = None
        while time.time() - t0 < args.seconds:
            await asyncio.sleep(1)
            tail = [m for ts, m in st["mon"] if ts >= time.time() - 1.2]
            for m in tail:
                if start_p is None and m.get("p"):
                    start_p = m["p"]
                if m.get("p") and start_p:
                    far = max(far, math.dist(m["p"], start_p))
                if m.get("jump") == 1 and (not jumps or jumps[-1] != m["t_arcore_ns"]):
                    jumps.append(m["t_arcore_ns"])
            h = st["hb"][-1] if st["hb"] else {}
            if h.get("tracking") != "TRACKING":
                lost_s += 1
            print(f"  t={int(time.time() - t0):3d}s tracking={h.get('tracking')} ({h.get('failure')}) rows={h.get('rows')} "
                  f"jumps={h.get('jumps')} farthest={far:.2f} m", flush=True)
        await cmd("set_monitor", hz=0)
        e = await cmd("stop_recording", run_id=RUN)
        result = {"run_id": RUN, "file": e.get("file"), "rows": e.get("rows"), "dropped": e.get("dropped"),
                  "jumps": e.get("jumps"), "max_jump_mm": e.get("max_jump_mm"), "farthest_m": round(far, 2),
                  "tracking_not_ok_s": lost_s, "sha256": e.get("sha256")}
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "arpose_jump_test_result.json"), "w") as fh:
            json.dump(result, fh, indent=1)
        print("\nRESULT:", json.dumps(result), flush=True)
        if far < 2.0:
            print("NOTE: the phone only got %.2f m from the start - the walk was shorter than ~3 m, so no jump was provoked." % far)
        elif not e.get("jumps"):
            print("No jump was flagged (a valid outcome: ARCore did not need a map correction). max_jump_mm =", e.get("max_jump_mm"))
        else:
            print(f"{e.get('jumps')} jump(s) flagged, largest {e.get('max_jump_mm')} mm")
        print("DONE", flush=True)


asyncio.run(main())
