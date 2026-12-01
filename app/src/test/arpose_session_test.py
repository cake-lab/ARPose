#!/usr/bin/env python3
"""Section 7 test 8: pause/resume inside a trajectory session.

Power-button off/on (activity pause/resume) once DURING a run and once BETWEEN runs. ARCore's Session object should
survive (pause/resume keeps the world), so: session_broken stays false, every start is accepted, and all run files
carry the same arcore_session_uid and origin. If ARCore did recreate its session, the test reports SESSION BROKEN
behaviour instead (session_lost on the next start) - both outcomes are valid ARCore behaviour; the test says which.

    adb reverse tcp:8775 tcp:8775
    python arpose_session_test.py --adb <adb> --pull-dir <dir>
"""
import argparse
import asyncio
import json
import os
import subprocess
import time

import websockets

ap = argparse.ArgumentParser()
ap.add_argument("--adb", required=True)
ap.add_argument("--pull-dir", required=True)
ap.add_argument("--port", type=int, default=8775)
args = ap.parse_args()
SESSION = "U_SB_" + time.strftime("%H%M%S") + "_s01"
results = []


def adb(*a):
    return subprocess.run([args.adb, *a], capture_output=True, text=True).stdout.strip()


def check(name, ok, detail=""):
    results.append(ok)
    print(f"  [{'PASS' if ok else 'FAIL'}] {name} {detail}", flush=True)


def power_cycle(off=5):
    adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    time.sleep(off)
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")


async def main():
    q = asyncio.Queue()
    st = {"ws": None, "hb": [], "acks": {}}

    async def handler(ws):
        async def reader():
            try:
                async for raw in ws:
                    m = json.loads(raw)
                    if m.get("type") == "heartbeat":
                        st["hb"].append(m)
                    elif m.get("type") == "ack" and m.get("seq") in st["acks"]:
                        f = st["acks"][m["seq"]]
                        if not f.done():
                            f.set_result(m)
                    elif m.get("type") == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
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
        await asyncio.wait_for(q.get(), 120)
        await asyncio.sleep(5)
        b = await cmd("begin_session", session_id=SESSION)
        uid0 = b.get("arcore_session_uid")
        o = await cmd("reset_origin")
        check("session open with an origin", b.get("ok") and o.get("ok"), f"uid={uid0}")
        if not o.get("ok"):
            print("phone is not tracking - point it at a lit, textured scene and rerun")
            return

        print("pause/resume DURING a run (power button off 5 s):")
        r1 = f"{SESSION}_h1_p1_r1"
        await cmd("start_recording", run_id=r1, session_id=SESSION)
        await asyncio.sleep(4)
        power_cycle()
        await asyncio.sleep(12)
        h = st["hb"][-1]
        broken_after_run_pause = h.get("session_broken")
        print(f"    heartbeat: recording={h.get('recording')} session_broken={broken_after_run_pause} tracking={h.get('tracking')}")
        check("run kept recording across pause/resume", h.get("recording") and h.get("run_id") == r1)
        e1 = await cmd("stop_recording", run_id=r1)
        check("stop ack ok", e1.get("ok"), f"(rows={e1.get('rows')}, dropped={e1.get('dropped')})")

        print("pause/resume BETWEEN runs (idle, session open):")
        power_cycle()
        await asyncio.sleep(12)
        h = st["hb"][-1]
        broken = h.get("session_broken")
        print(f"    heartbeat: session_id={h.get('session_id')} session_broken={broken} tracking={h.get('tracking')}")
        r2 = f"{SESSION}_h2_p1_r1"
        s2 = await cmd("start_recording", run_id=r2, session_id=SESSION)
        if broken:
            check("SESSION BROKEN path: next start refused with session_lost", s2.get("error") == "session_lost", f"(error={s2.get('error')})")
            print("    ARCore recreated its session on resume: the robot must call begin_session again before more runs.")
            return
        check("session NOT broken: ARCore kept the same world across pause/resume", broken is False)
        check("next run start accepted", s2.get("ok"), s2.get("error", ""))
        await asyncio.sleep(5)
        e2 = await cmd("stop_recording", run_id=r2)
        end = await cmd("end_session", session_id=SESSION)
        check("end_session lists both runs", len(end.get("runs", [])) == 2)

        print("file headers:")
        os.makedirs(args.pull_dir, exist_ok=True)
        heads = {}
        for run in (r1, r2):
            lst = await cmd("list_files")
            name = next(f["name"] for f in lst["files"] if run in f["name"])
            adb("pull", f"/sdcard/Documents/AR Trajectories/{name}", os.path.join(args.pull_dir, name))
            with open(os.path.join(args.pull_dir, name), encoding="utf8") as fh:
                heads[run] = json.loads(fh.readline().lstrip("# "))
                body = fh.read()
            ev = [l for l in body.splitlines() if l.startswith("#EVENT")]
            print(f"    {name}: uid={heads[run]['arcore_session_uid']} epoch={heads[run]['origin_epoch']} events={len(ev)}")
            check(f"{run}: no session_broken event", not any("session_broken" in l for l in ev))
        a, bb = heads[r1], heads[r2]
        check("both headers: same arcore_session_uid, same origin, epoch 0",
              a["arcore_session_uid"] == bb["arcore_session_uid"] == uid0 and a["origin"] == bb["origin"] and a["origin_epoch"] == bb["origin_epoch"] == 0)
        bad = results.count(False)
        print(f"\nRESULT: {'ALL PASS' if not bad else str(bad) + ' FAILED'}", flush=True)


asyncio.run(main())
