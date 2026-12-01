import asyncio, json, socket, time
import websockets

PORT = 8765


def local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.254.254.254", 1))
        return s.getsockname()[0]
    except Exception:
        return "127.0.0.1"
    finally:
        s.close()


async def handler(ws):
    print(f"[+] connected: {ws.remote_address}", flush=True)
    last = 0.0
    poses = 0
    try:
        async for m in ws:
            try:
                d = json.loads(m)
            except ValueError:
                print(f"[?] non-JSON: {m}", flush=True)
                continue
            if "position" not in d:
                now = time.time()
                print(f"GRIPPER-ONLY {m}  (+{(now - last) * 1000:.0f} ms)", flush=True)
                last = now
            else:
                poses += 1
                if poses % 30 == 1:
                    print(f"pose #{poses}  gripper={d.get('gripper')}", flush=True)
    finally:
        print("[-] disconnected", flush=True)


async def main():
    async with websockets.serve(handler, "0.0.0.0", PORT):
        print(f"Fake bridge listening. Connect the app to: ws://{local_ip()}:{PORT}", flush=True)
        await asyncio.Future()


asyncio.run(main())
