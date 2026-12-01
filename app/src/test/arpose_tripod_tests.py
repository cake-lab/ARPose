#!/usr/bin/env python3
"""Still-phone (tripod) tests: 10 x calib_sample, preflight, and a 5-run one-world drift check.

    adb reverse tcp:8775 tcp:8775
    python arpose_tripod_tests.py
Launch the app in mounted mode pointing at ws://127.0.0.1:8775/arpose (phone on a tripod, scene lit, not moving).
"""
import asyncio
import json
import math
import time

import websockets

SESSION = "U_TRI_s01"
results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(f"  [{'PASS' if ok else 'FAIL'}] {name} {detail}", flush=True)


class Orin:
    def __init__(self, ws):
        self.ws, self.seq, self.waiters, self.hb, self.mon = ws, 0, {}, [], []

    async def reader(self):
        try:
            async for raw in self.ws:
                m = json.loads(raw)
                t = m.get("type")
                if t == "ack" and m.get("seq") in self.waiters:
                    f = self.waiters[m["seq"]]
                    if not f.done():
                        f.set_result(m)
                elif t == "heartbeat":
                    self.hb.append(m)
                elif t == "pose_monitor":
                    self.mon.append(m)
                elif t == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
                    r = time.perf_counter_ns()
                    await self.ws.send(json.dumps({"type": "time_sync", "v": 1, "id": m["id"],
                                                   "t_orin_recv_ns": r, "t_orin_send_ns": time.perf_counter_ns()}))
        except websockets.ConnectionClosed:
            pass

    async def cmd(self, action, timeout=30, **kw):
        self.seq += 1
        f = asyncio.get_event_loop().create_future()
        self.waiters[self.seq] = f
        await self.ws.send(json.dumps({"type": "command", "v": 1, "seq": self.seq, "action": action, **kw}))
        return await asyncio.wait_for(f, timeout)


async def main():
    q = asyncio.Queue()

    async def handler(ws):
        o = Orin(ws)
        t = asyncio.ensure_future(o.reader())
        await q.put(o)
        await ws.wait_closed()
        t.cancel()

    async with websockets.serve(handler, "0.0.0.0", 8775):
        print("waiting for the phone...", flush=True)
        o = await asyncio.wait_for(q.get(), 120)
        await asyncio.sleep(5)
        h = o.hb[-1]
        print(f"phone state: tracking={h['tracking']} failure={h['failure']} fps={h['fps']} battery={h.get('battery')} thermal={h.get('thermal')}")
        await o.cmd("begin_session", session_id=SESSION)
        r = await o.cmd("reset_origin")
        check("reset_origin succeeds (tracking)", r.get("ok"), r.get("error", ""))
        if not r.get("ok"):
            print("phone is not tracking - point it at a lit, textured scene and rerun")
            return

        print("11. ten calibration samples (500 ms):")
        stds, oks = [], []
        for i in range(10):
            a = await o.cmd("calib_sample", id=f"c{i:02d}", duration_ms=500)
            stds.append(a.get("std_mm")); oks.append(a.get("ok"))
            print(f"    c{i:02d} n={a.get('n')} std_mm={a.get('std_mm')} std_deg={a.get('std_deg')} ok={a.get('ok')}", flush=True)
        check("every std_mm <= 1 and ok", all(s is not None and s <= 1.0 for s in stds) and all(oks),
              f"(max std_mm={max(s for s in stds if s is not None):.2f})")

        print("preflight:")
        await asyncio.sleep(3)
        p = await o.cmd("preflight")
        for k in ("tracking_ok", "fps_ok", "battery_ok", "thermal_ok", "storage_ok", "sync_ok", "session_ok", "drift_ok"):
            print(f"    {k}: {p.get(k)}")
        print(f"    still_drift_mm={p.get('still_drift_mm')} fps={p.get('fps')} sync_rtt_ms={p.get('sync_rtt_ms')} failed={p.get('failed')}")
        check("preflight overall ok", p.get("extra", p).get("failed") == [] if "failed" in p else False, f"failed={p.get('failed')}")

        print("7. one world over five 10 s runs (phone not moved); pose monitor at 10 Hz:")
        await o.cmd("set_monitor", hz=10)
        uids, origins, ends = set(), set(), []
        first_p = None
        rows = 0
        for k in range(1, 6):
            s = await o.cmd("start_recording", run_id=f"{SESSION}_h{k}_p1_r1", session_id=SESSION)
            if first_p is None and o.mon:
                first_p = o.mon[-1]["p"]
            await asyncio.sleep(10)
            e = await o.cmd("stop_recording", run_id=f"{SESSION}_h{k}_p1_r1")
            rows += e.get("rows", 0)
            ends.append((e.get("rows"), e.get("dropped"), e.get("jumps"), e.get("max_jump_mm")))
            print(f"    run {k}: rows={e.get('rows')} dropped={e.get('dropped')} jumps={e.get('jumps')} max_jump_mm={e.get('max_jump_mm')}", flush=True)
        await o.cmd("set_monitor", hz=0)
        last_p = o.mon[-1]["p"]
        drift = math.dist(first_p, last_p) * 1000 if first_p else float("nan")
        check("camera position at end of run 5 within 10 mm of start of run 1", drift <= 10.0, f"(drift={drift:.2f} mm)")
        check("no dropped rows in any run", all(x[1] == 0 for x in ends))
        check("each run >= 250 rows", all(x[0] >= 250 for x in ends))
        end = await o.cmd("end_session", session_id=SESSION)
        check("end_session lists 5 runs", len(end.get("runs", [])) == 5, f"(total rows={end.get('rows')})")
        bad = results.count(False)
        print(f"\nRESULT: {'ALL PASS' if not bad else str(bad) + ' FAILED'}", flush=True)


asyncio.run(main())
