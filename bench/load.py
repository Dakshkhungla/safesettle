#!/usr/bin/env python3
"""A small closed-loop load generator: N workers, fixed duration, latency percentiles.

Deliberately boring and dependency-free so anyone can re-run it and get the same shape of
number. It reports what it measured and nothing it did not.
"""
import argparse, json, random, statistics, threading, time, urllib.error, urllib.request

def one_get(url):
    start = time.perf_counter()
    try:
        with urllib.request.urlopen(url, timeout=10) as r:
            r.read()
            return (time.perf_counter() - start) * 1000, r.status
    except urllib.error.HTTPError as e:
        return (time.perf_counter() - start) * 1000, e.code
    except Exception:
        return (time.perf_counter() - start) * 1000, 0

def one_post(url, body, key):
    start = time.perf_counter()
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method="POST", headers={
        "Content-Type": "application/json", "Idempotency-Key": key})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            r.read()
            return (time.perf_counter() - start) * 1000, r.status
    except urllib.error.HTTPError as e:
        return (time.perf_counter() - start) * 1000, e.code
    except Exception:
        return (time.perf_counter() - start) * 1000, 0

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", required=True)
    ap.add_argument("--mode", choices=["read", "transfer"], required=True)
    ap.add_argument("--concurrency", type=int, default=50)
    ap.add_argument("--duration", type=int, default=30)
    ap.add_argument("--accounts", type=int, default=8)
    ap.add_argument("--amount", type=int, default=1000)
    args = ap.parse_args()

    latencies, statuses = [], []
    lock = threading.Lock()
    stop = threading.Event()

    def worker(seed):
        rnd = random.Random(seed)
        local_lat, local_status = [], []
        while not stop.is_set():
            if args.mode == "read":
                account = rnd.randint(1, 2)
                ms, code = one_get(f"{args.url}/api/v1/accounts/{account}/balance")
            else:
                a = rnd.randint(1, args.accounts)
                b = rnd.randint(1, args.accounts)
                while b == a:
                    b = rnd.randint(1, args.accounts)
                ms, code = one_post(f"{args.url}/api/v1/transfers",
                                    {"fromAccountId": a, "toAccountId": b,
                                     "amountMinor": args.amount, "currency": "INR"},
                                    f"bench-{seed}-{time.time_ns()}")
            local_lat.append(ms)
            local_status.append(code)
        with lock:
            latencies.extend(local_lat)
            statuses.extend(local_status)

    threads = [threading.Thread(target=worker, args=(i,), daemon=True) for i in range(args.concurrency)]
    started = time.perf_counter()
    for t in threads:
        t.start()
    time.sleep(args.duration)
    stop.set()
    for t in threads:
        t.join(timeout=15)
    elapsed = time.perf_counter() - started

    latencies.sort()
    def pct(p):
        if not latencies:
            return None
        idx = min(len(latencies) - 1, int(round((p / 100) * (len(latencies) - 1))))
        return round(latencies[idx], 1)

    counts = {}
    for code in statuses:
        counts[str(code)] = counts.get(str(code), 0) + 1
    errors = sum(c for k, c in counts.items() if not k.startswith("2"))
    print(json.dumps({
        "mode": args.mode,
        "concurrency": args.concurrency,
        "duration_s": round(elapsed, 1),
        "requests": len(latencies),
        "throughput_rps": round(len(latencies) / elapsed, 1),
        "p50_ms": pct(50),
        "p99_ms": pct(99),
        "max_ms": round(latencies[-1], 1) if latencies else None,
        "status_counts": counts,
        "error_rate_pct": round(100.0 * errors / max(1, len(latencies)), 2),
    }))

if __name__ == "__main__":
    main()
