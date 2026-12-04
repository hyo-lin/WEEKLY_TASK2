#!/usr/bin/env python3
"""measure.py 의 CSV 를 요약한다 (#55). 장애 주입 시각 이후의 요청만 계산한다.

사용: python3 summarize.py run1.csv --inject <epoch_ms> [--mark notready=<epoch_ms> ...] [--db-view-count N]
--db-view-count 를 주면 조회수 유실(실행 전체의 성공 상세 수 - DB 값)도 계산한다. 실험용 새 게시글이어야 한다.
"""
import argparse, csv
from datetime import datetime

p = argparse.ArgumentParser()
p.add_argument("csv")
p.add_argument("--inject", type=int, required=True)
p.add_argument("--mark", action="append", default=[], help="이름=epoch_ms. 구간 경계")
p.add_argument("--db-view-count", type=int)
a = p.parse_args()

with open(a.csv, newline="") as f:
    rows = [dict(r, start_ms=int(r["start_ms"]), status=int(r["status"]), latency_ms=int(r["latency_ms"]))
            for r in csv.DictReader(f)]
rows.sort(key=lambda r: r["start_ms"])
after = [r for r in rows if r["start_ms"] >= a.inject]


def rel(ms):
    return f"+{(ms - a.inject) / 1000:.1f}s"


def at(ms):
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="milliseconds") + f" ({rel(ms)})"


recovered = {}
for kind in ("list", "detail"):
    mine = [r for r in after if r["kind"] == kind]
    failed = [r for r in mine if r["status"] != 200]
    print(f"\n== {kind}: 주입 이후 {len(mine)}건, 실패 {len(failed)}건")
    if not failed:
        continue
    first, last = failed[0]["start_ms"], failed[-1]["start_ms"]
    back = next((r["start_ms"] for r in mine if r["start_ms"] > last and r["status"] == 200), None)
    print("첫 실패      ", at(first))
    print("마지막 실패  ", at(last))
    if back is None:
        print("복구 안 됨 (마지막 실패 뒤에 성공한 요청이 없음)")
    else:
        recovered[kind] = back
        print("복구(이후 실패 없음)", at(back))
        print(f"중단 시간(첫 실패 -> 복구) {(back - first) / 1000:.1f}s, 주입 -> 복구 {(back - a.inject) / 1000:.1f}s")
    kinds = {}
    for r in failed:
        key = f"status={r['status']} {r['error']}"
        kinds[key] = kinds.get(key, 0) + 1
    print("실패 유형    ", kinds)
    # 연속 실패 구간: 사이에 성공이 하나라도 있으면 나눈다
    spans, current = [], []
    for r in mine:
        if r["status"] != 200:
            current.append(r)
        elif current:
            spans.append(current)
            current = []
    if current:
        spans.append(current)
    print(f"연속 실패 구간 {len(spans)}개")
    for s in spans[:30]:
        print(f"  {rel(s[0]['start_ms'])} ~ {rel(s[-1]['start_ms'])}: {len(s)}건")

if len(recovered) == 2:
    print(f"\n상세 추가 지연(상세 복구 - 목록 복구): {(recovered['detail'] - recovered['list']) / 1000:.1f}s")

bounds = [("inject", a.inject)] + sorted(((m.split('=')[0], int(m.split('=')[1])) for m in a.mark), key=lambda x: x[1])
print("\n== 구간별 실패 수 (list / detail)")
for i, (name, start) in enumerate(bounds):
    end = bounds[i + 1][1] if i + 1 < len(bounds) else float("inf")
    n = {k: sum(1 for r in after if r["kind"] == k and r["status"] != 200 and start <= r["start_ms"] < end)
         for k in ("list", "detail")}
    label = f"{name} {rel(start)} ~ " + (rel(end) if end != float("inf") else "끝")
    print(f"  {label}: {n['list']} / {n['detail']}")
print(f"\n전체 실패(주입 이후): {sum(1 for r in after if r['status'] != 200)}건")

if a.db_view_count is not None:
    ok = sum(1 for r in rows if r["kind"] == "detail" and r["status"] == 200)
    print(f"조회수: 성공 상세 {ok}건 (실행 전체), DB {a.db_view_count}, 유실 {ok - a.db_view_count}건")
