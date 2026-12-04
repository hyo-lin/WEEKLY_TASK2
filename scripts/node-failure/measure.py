#!/usr/bin/env python3
"""master 에서 NodePort 로 목록·상세 조회를 보내고 요청마다 한 줄씩 CSV 로 남긴다 (#55). 표준 라이브러리만 사용.

환경변수: EMAIL, PASSWORD (실험용 계정), POST_ID (실험용 게시글)
사용: python3 measure.py --out run1.csv        # Ctrl+C 로 종료
"""
import argparse, csv, json, os, threading, time, urllib.error, urllib.request
from datetime import datetime

p = argparse.ArgumentParser()
p.add_argument("--base", default="http://127.0.0.1:32080")
p.add_argument("--host", default="api.mondcommunity.store", help="Ingress 규칙의 Host")
p.add_argument("--interval", type=float, default=1.0, help="초. 한 번에 목록 1건 + 상세 1건 (기본: 합쳐서 초당 2건)")
p.add_argument("--timeout", type=float, default=3.0)
p.add_argument("--out", required=True)
a = p.parse_args()

token = None
lock = threading.Lock()


def now_ms():
    return time.time_ns() // 1_000_000


def request(path, method="GET", body=None):
    headers = {"Host": a.host, "Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(a.base + path, method=method, headers=headers,
                                 data=json.dumps(body).encode() if body else None)
    with urllib.request.urlopen(req, timeout=a.timeout) as res:
        return res.status, res.read()


def login():
    global token
    body = {"email": os.environ["EMAIL"], "password": os.environ["PASSWORD"]}
    token = None
    _, data = request("/auth/token", "POST", body)
    token = json.loads(data)["data"]["access_token"]


def relogin_loop():
    """액세스 토큰(30분)이 실험 중에 만료되지 않게 10분마다 다시 받는다. 장애 중 실패하면 이전 토큰을 계속 쓴다."""
    global token
    while True:
        time.sleep(600)
        old = token
        try:
            login()
        except Exception as e:
            token = old
            print("relogin 실패:", e)


def probe(kind, path, writer, f):
    start = now_ms()
    t0 = time.monotonic()
    status, error = 0, ""
    try:
        status, _ = request(path)
    except urllib.error.HTTPError as e:
        status, error = e.code, "http"
    except Exception as e:
        reason = getattr(e, "reason", e)
        error = type(reason).__name__
    latency = int((time.monotonic() - t0) * 1000)
    iso = datetime.fromtimestamp(start / 1000).astimezone().isoformat(timespec="milliseconds")
    with lock:
        writer.writerow([start, iso, kind, status, latency, error])
        f.flush()
        if status != 200:
            print(iso, kind, status, latency, "ms", error)


post_id = os.environ["POST_ID"]
login()
threading.Thread(target=relogin_loop, daemon=True).start()
with open(a.out, "x", newline="") as f:
    writer = csv.writer(f)
    writer.writerow(["start_ms", "start_iso", "kind", "status", "latency_ms", "error"])
    print("측정 시작", a.out)
    next_at = time.monotonic()
    try:
        while True:
            # 요청이 3s 걸려도 보내는 속도가 줄지 않도록 요청마다 스레드를 쓴다. 목록과 상세는 반 주기 어긋나게 보낸다
            for kind, path in (("list", "/posts?size=10"), ("detail", "/posts/" + post_id)):
                threading.Thread(target=probe, args=(kind, path, writer, f)).start()
                next_at += a.interval / 2
                time.sleep(max(0, next_at - time.monotonic()))
    except KeyboardInterrupt:
        print("종료: 진행 중인 요청을 기다립니다")
        for t in threading.enumerate():
            if t is not threading.current_thread() and not t.daemon:
                t.join()
