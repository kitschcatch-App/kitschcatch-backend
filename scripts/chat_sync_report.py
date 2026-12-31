# 채팅 재접속 측정 CSV의 표본 수를 검증하고 방식별 비교표를 출력한다.
import csv
import math
import sys
from collections import defaultdict
from pathlib import Path


def read(folder, name):
    with (folder / name).open(encoding="utf-8", newline="") as source:
        yield from csv.DictReader(source)


def percentile(values, percent):
    return sorted(values)[math.ceil(len(values) * percent / 100) - 1] / 1000


def summary(folder):
    latency = defaultdict(list)
    for row in read(folder, "latency.csv"):
        latency[int(row["history"]), row["mode"]].append(row)
    print("| 기존 이력 | 방식 | 횟수 | 반환 건수 | 본문 B | HTTP p95 ms | 동기화 p50 ms | 동기화 p95 ms |")
    print("|---:|---|---:|---:|---:|---:|---:|---:|")
    for size, count in [(100, 100), (1000, 100), (10000, 1000), (100000, 40)]:
        for mode in ("full", "delta"):
            rows = latency[size, mode]
            if [int(r["round"]) for r in rows] != list(range(count)):
                raise ValueError(f"{size} {mode} 회차 누락 또는 중복")
            returned = 5 if mode == "delta" else size + 5
            if any(int(r["rows"]) != returned for r in rows):
                raise ValueError("반환 건수 불일치")
            body = sum(int(r["bytes"]) for r in rows) / count
            http = [int(r["http_us"]) for r in rows]
            sync = [int(r["sync_us"]) for r in rows]
            print(f"| {size:,} | {mode} | {count:,} | {returned:,} | {body:,.0f} | "
                  f"{percentile(http, 95):.2f} | {percentile(sync, 50):.2f} | {percentile(sync, 95):.2f} |")

    print("\n| 기존 이력 | 방식 | SQL 횟수 | SQL 반환 행 | 실행 ms | 블록 접근 |")
    print("|---:|---|---:|---:|---:|---:|")
    db = list(read(folder, "db.csv"))
    if len(db) != 8 or {(int(r["history"]), r["mode"]) for r in db} != set(latency):
        raise ValueError("DB 측정 조합 불일치")
    for row in db:
        n = int(row["samples"])
        print(f'| {int(row["history"]):,} | {row["mode"]} | {int(row["calls"])/n:g} | '
              f'{int(row["rows"])/n:,.0f} | {float(row["exec_ms"])/n:.3f} | {int(row["blocks"])/n:,.1f} |')

    print("\n| 방식 | 재접속 횟수 | 누락 | 병합 후 중복 |")
    print("|---|---:|---:|---:|")
    delivery = list(read(folder, "delivery.csv"))
    for mode in ("late", "full", "delta"):
        rows = [r for r in delivery if r["mode"] == mode]
        if [int(r["round"]) for r in rows] != list(range(1, 1001)):
            raise ValueError(f"{mode} 재접속 회차 누락 또는 중복")
        print(f'| {mode} | {len(rows):,} | {sum(int(r["missing"]) for r in rows):,} | '
              f'{sum(int(r["duplicates"]) for r in rows):,} |')


if __name__ == "__main__":
    summary(Path(sys.argv[1]) if len(sys.argv) > 1 else Path("build/chat-benchmark"))
