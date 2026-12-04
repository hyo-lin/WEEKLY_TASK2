#!/usr/bin/env python3
"""노드 상태·Pod·엔드포인트·이벤트 변화를 밀리초 시각과 함께 기록한다 (#55). master 에서 실행, Ctrl+C 로 종료.

사용: python3 watch_cluster.py --out run1-cluster.log
"""
import argparse, subprocess, threading, time
from datetime import datetime

p = argparse.ArgumentParser()
p.add_argument("--out", required=True)
a = p.parse_args()

WATCHES = {
    "node": ["kubectl", "get", "nodes", "--watch"],
    "pod": ["kubectl", "get", "pods", "-A", "-o", "wide", "--watch"],
    "endpoints": ["kubectl", "get", "endpointslices", "-A", "--watch"],
    "event": ["kubectl", "get", "events", "-A", "--watch-only"],
}
lock = threading.Lock()


def follow(tag, command, out):
    while True:   # API 서버가 watch 를 끊으면 다시 연다
        proc = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
        for line in proc.stdout:
            ms = time.time_ns() // 1_000_000
            iso = datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="milliseconds")
            with lock:
                out.write(f"{ms} {iso} [{tag}] {line}")
                out.flush()
        proc.wait()
        time.sleep(1)


with open(a.out, "x") as out:
    for tag, command in WATCHES.items():
        threading.Thread(target=follow, args=(tag, command, out), daemon=True).start()
    print("기록 중", a.out)
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        pass
