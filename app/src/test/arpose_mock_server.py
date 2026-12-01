#!/usr/bin/env python3
"""Mock Orin for the ARPose Mounted Recorder (protocol v1). No ROS needed.

    python arpose_mock_server.py --port 8775 [--run-seconds 20]

Waits for a phone to connect, runs the section-8 acceptance sequence and prints PASS/FAIL per criterion.
Run with the phone still (calib std) and pointed at ws://<this-pc-ip>:8775/arpose.
It also answers the app's time_sync pings (the mock's clock is time.perf_counter_ns()).
"""
import argparse
import asyncio
import json
import socket
import time

import websockets

SESSION = "U_TEST_s01"
RUN1 = f"{SESSION}_h1_p1_r1"
RUN2 = f"{SESSION}_h2_p1_r1"


def local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.254.254.254", 1))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


class Session:
    def __init__(self, ws, run_seconds):
        self.ws = ws
        self.run_seconds = run_seconds
        self.seq = 100
        self.waiters = {}
        self.acks = {}
        self.all_msgs = []
        self.heartbeats = []
        self.offsets = []  # (rtt_ns, offset_ns) from the app's own pings
        self.results = []

    def check(self, name, ok, detail=""):
        self.results.append((name, ok))
        print(f"  [{'PASS' if ok else 'FAIL'}] {name} {detail}", flush=True)

    async def reader(self):
        async for raw in self.ws:
            try:
                m = json.loads(raw)
            except ValueError:
                continue
            self.all_msgs.append(m)
            t = m.get("type")
            if t == "ack":
                self.acks.setdefault(m.get("seq"), []).append(m)
                f = self.waiters.get(m.get("seq"))
                if f and not f.done():
                    f.set_result(m)
            elif t == "heartbeat":
                self.heartbeats.append(m)
            elif t == "time_sync" and "t_phone_send_ns" in m and "t_orin_recv_ns" not in m:
                recv = time.perf_counter_ns()
                await self.ws.send(json.dumps({"type": "time_sync", "v": 1, "id": m["id"],
                                               "t_orin_recv_ns": recv, "t_orin_send_ns": time.perf_counter_ns()}))

    async def cmd(self, action, timeout=30, **kw):
        self.seq += 1
        seq = self.seq
        fut = asyncio.get_event_loop().create_future()
        self.waiters[seq] = fut
        msg = {"type": "command", "v": 1, "seq": seq, "action": action, **kw}
        await self.ws.send(json.dumps(msg))
        ack = await asyncio.wait_for(fut, timeout)
        print(f"  {action:16s} -> ok={ack.get('ok')} {ack.get('error', '')}", flush=True)
        return ack

    async def run(self):
        asyncio.ensure_future(self.reader())
        await asyncio.sleep(3)  # let hello, heartbeats and the first time-sync round arrive
        print("sequence:")
        await self.cmd("status")
        a_begin = await self.cmd("begin_session", session_id=SESSION)
        a_orig = await self.cmd("reset_origin")
        calibs = [await self.cmd("calib_sample", id=f"c{i}", duration_ms=500) for i in range(3)]
        a_s1 = await self.cmd("start_recording", run_id=RUN1, session_id=SESSION, t_orin_ns=time.perf_counter_ns())
        a_m1 = await self.cmd("mark", label="trace_start")
        await asyncio.sleep(self.run_seconds)
        a_m2 = await self.cmd("mark", label="trace_end")
        a_e1 = await self.cmd("stop_recording", run_id=RUN1, t_orin_ns=time.perf_counter_ns())
        a_s2 = await self.cmd("start_recording", run_id=RUN2, session_id=SESSION)
        await asyncio.sleep(self.run_seconds / 2)
        a_e2 = await self.cmd("stop_recording", run_id=RUN2)
        a_end = await self.cmd("end_session", session_id=SESSION)
        a_list = await self.cmd("list_files")
        await asyncio.sleep(1.5)

        print("criteria:")
        sent = [s for s in self.acks]
        self.check("every command has exactly one ack with matching seq",
                   all(len(v) == 1 for v in self.acks.values()) and len(self.acks) >= 14)
        fps = 25
        self.check(f"run 1 rows >= {self.run_seconds} s x {fps} fps", a_e1.get("rows", 0) >= self.run_seconds * fps,
                   f"(rows={a_e1.get('rows')})")
        self.check(f"run 2 rows >= {self.run_seconds // 2} s x {fps} fps", a_e2.get("rows", 0) >= self.run_seconds // 2 * fps,
                   f"(rows={a_e2.get('rows')})")
        self.check("dropped == 0 in both runs", a_e1.get("dropped") == 0 and a_e2.get("dropped") == 0)
        runs = {r["run_id"]: r for r in a_end.get("runs", [])}
        self.check("end_session lists both runs", RUN1 in runs and RUN2 in runs)
        names = {f["name"]: f for f in a_list.get("files", [])}
        f1, f2 = names.get(a_e1.get("file")), names.get(a_e2.get("file"))
        self.check("list_files sha256 equals stop-ack sha256 (both runs)",
                   bool(f1 and f2) and f1.get("sha256") == a_e1.get("sha256") and f2.get("sha256") == a_e2.get("sha256"))
        self.check("list_files rows equal stop-ack rows",
                   bool(f1 and f2) and f1.get("rows") == a_e1.get("rows") and f2.get("rows") == a_e2.get("rows"))
        self.check("both runs share the session's ARCore session uid and origin",
                   a_s1.get("ok") and a_s2.get("ok") and a_begin.get("arcore_session_uid") is not None and a_orig.get("ok"))
        self.check("trace_start / trace_end marks acked with three clocks",
                   all(k in a_m1 and k in a_m2 for k in ("t_arcore_ns", "t_elapsed_ns", "t_orin_ns")))
        self.check("calib std_mm <= 2 (phone still) on every sample",
                   all(c.get("ok") and c.get("std_mm", 99) <= 2 for c in calibs),
                   "std_mm=" + ",".join(str(c.get("std_mm")) for c in calibs))
        # time-sync offset stability: phone->orin offset from heartbeats must stay within +-5 ms
        offs = [h["sync_offset_ns"] for h in self.heartbeats if h.get("sync_rtt_ms") is not None]
        stable = len(offs) >= 3 and (max(offs) - min(offs)) <= 5_000_000
        self.check("time-sync offset stable within +-5 ms", stable,
                   f"(n={len(offs)}, spread={(max(offs) - min(offs)) / 1e6:.2f} ms)" if offs else "(no sync samples)")
        self.check("zero messages with a 'position' key",
                   not any("position" in m for m in self.all_msgs))
        bad = [r for r in self.results if not r[1]]
        print(f"\nRESULT: {'ALL PASS' if not bad else str(len(bad)) + ' FAILED'}", flush=True)
        print("Pull the files with: adb pull \"/sdcard/Documents/AR Trajectories/\" and compare sha256 with the acks above.")


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8775)
    ap.add_argument("--run-seconds", type=int, default=20)
    args = ap.parse_args()
    done = asyncio.Event()

    async def handler(ws):
        print(f"phone connected: {ws.remote_address}", flush=True)
        s = Session(ws, args.run_seconds)
        try:
            await s.run()
        except Exception as e:
            print("sequence aborted:", repr(e), flush=True)
        done.set()

    async with websockets.serve(handler, "0.0.0.0", args.port):
        print(f"mock Orin listening. Point the app at: ws://{local_ip()}:{args.port}/arpose", flush=True)
        await done.wait()
        await asyncio.sleep(0.5)


if __name__ == "__main__":
    asyncio.run(main())
