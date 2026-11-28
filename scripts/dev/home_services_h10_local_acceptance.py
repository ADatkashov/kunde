#!/usr/bin/env python3
"""Exercise H10 concurrency against an isolated local KUNDE backend and PostgreSQL.

Use a fresh test database with Booking and Partner demo seeds. The backend
must allow synthetic OTP accounts +77000000001 through +77000000003 and
+77000000432 through +77000000434. See docs/product/home-services-dev-acceptance.md.
"""
import argparse
import datetime as dt
import json
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

root = "http://127.0.0.1:18981/api/v1"
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def request(method, route, token=None, body=None, key=None, expected=(200,)):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(root + route, data=data, headers=headers, method=method)
    try:
        with opener.open(req, timeout=15) as response:
            code, data = response.status, response.read()
    except urllib.error.HTTPError as e:
        code, data = e.code, e.read()
    payload = json.loads(data) if data else None
    if code not in expected:
        error = payload.get("code") if isinstance(payload, dict) else None
        raise AssertionError(f"{method} {route.split('?')[0]}: {code} {error}; expected {expected}")
    return code, payload

def login(suffix):
    body = {"phone": "+7700000" + suffix}
    request("POST", "/auth/otp/request", body=body, expected=(202,))
    _, value = request("POST", "/auth/otp/verify", body={**body, "code": "123456"})
    return value["accessToken"]

def race(requests):
    barrier = threading.Barrier(len(requests))
    def run(call):
        barrier.wait(timeout=5)
        return call()
    with ThreadPoolExecutor(max_workers=len(requests)) as pool:
        return list(pool.map(run, requests))

def get(route, token=None):
    return request("GET", route, token)[1]

def main():
    global root
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18981, help="Local HTTP port")
    args = parser.parse_args()
    root = f"http://127.0.0.1:{args.port}/api/v1"

    owner, outsider, buyer = [login(s) for s in ("0002", "0003", "0001")]
    executors = [login(s) for s in ("0432", "0433", "0434")]
    competencies = get("/capabilities")
    assert competencies["bookingEnabled"] and competencies["homeServicesEnabled"]
    partners = get("/partner/partners", owner)
    partner = (partners if isinstance(partners, list) else partners["partners"])[0]["id"]
    partner_root = f"/partner/partners/{partner}"
    venue = next(v for v in get(partner_root + "/booking/venues", owner) if v["category"] == "CLEANING")
    service = get(partner_root + f"/booking/venues/{venue['id']}/services", owner)[0]
    masters = []
    for i, executor in enumerate(executors, 1):
        existing = next((m for m in get(partner_root + "/home-services/masters", owner)
                         if m["name"].startswith(f"Synthetic H10 race {i} ")), None)
        if existing:
            masters.append(existing)
            continue
        _, master = request("POST", partner_root + "/home-services/masters", owner,
                            {"venueId": venue["id"], "name": f"Synthetic H10 race {i} {uuid.uuid4().hex[:6]}"}, expected=(201,))
        request("POST", "/executor/home-services/link", executor, {"code": master["inviteCode"]}, expected=(204,))
        masters.append(master)

    local_day = dt.datetime.now(dt.timezone(dt.timedelta(hours=5))).date()
    for offset in range(1, 7):
        query = urllib.parse.urlencode({"venueId": venue["id"], "serviceId": service["id"], "masterId": masters[0]["id"],
                                        "date": (local_day + dt.timedelta(days=offset)).isoformat()})
        slot = next((s for s in get("/booking/slots?" + query) if s["masterId"] == masters[0]["id"]), None)
        if slot:
            break
    else:
        raise AssertionError("No synthetic time available")

    start = dt.datetime.fromisoformat(slot["startsAt"])
    _, new = request("POST", "/booking/bookings", buyer, {"venueId": venue["id"],
        "serviceId": service["id"], "masterId": masters[0]["id"], "startsAt": start.isoformat(),
        "addressText": "Алматы, синтетическая точка H10", "areaSqm": 50,
        "latitude": 43.2389, "longitude": 76.8897}, key="h10-race-" + uuid.uuid4().hex, expected=(201,))
    booking = new["id"]
    job = f"/executor/home-services/jobs/{booking}"
    order = f"/booking/bookings/{booking}"
    assignment = f"{partner_root}/home-services/assignments/{booking}"
    visit = f"/home-services/bookings/{booking}/visit"
    decision = f"/home-services/bookings/{booking}/reschedule"
    try:
        request("POST", f"{partner_root}{order}/action", owner, {"action": "CONFIRM"})
        assert any(item["id"] == booking for item in get("/executor/home-services/jobs", executors[0]))
        request("PUT", job + "/stage", executors[0], {"stage": "EN_ROUTE", "etaMinutes": 12})
        assert get(visit, buyer)["stage"] == "EN_ROUTE"
        job_version = next(item["version"] for item in get("/executor/home-services/jobs", executors[0]) if item["id"] == booking)
        request("POST", job + "/decline", executors[0], {"expectedVersion": job_version, "reason": "Synthetic decline"}, expected=(204,))
        assert get(visit, buyer)["assigned"] is False and get(visit, buyer).get("stage") is None
        request("PUT", job + "/stage", executors[0], {"stage": "ARRIVED"}, expected=(404,))
        assert all(item["id"] != booking for item in get("/executor/home-services/jobs", executors[0]))
        request("GET", assignment + "/masters", outsider, expected=(404,))
        available = {m["id"] for m in get(assignment + "/masters", owner)}
        assert {m["id"] for m in masters[1:]} <= available
        calls = [lambda master=master: request("POST", assignment, owner,
                 {"masterId": master["id"], "expectedVersion": job_version + 1, "reason": "Synthetic assignment race"},
                 expected=(204, 404, 409)) for master in masters[1:]]
        results = race(calls)
        assert [code for code, _ in results].count(204) == 1, results
        winner = 1 + next(i for i, (code, _) in enumerate(results) if code == 204)
        now = get(order, buyer)
        assert now["masterId"] == masters[winner]["id"] and get(visit, buyer)["assigned"]
        version = next(item["version"] for item in get("/executor/home-services/jobs", executors[winner]) if item["id"] == booking)
        target = start + dt.timedelta(days=7)
        request("POST", assignment + "/reschedule", owner, {"expectedVersion": version, "startsAt": target.isoformat(),
                                                            "reason": "Synthetic reschedule race"}, expected=(204,))
        proposal = get(visit, buyer)["reschedule"]
        assert dt.datetime.fromisoformat(get(order, buyer)["startsAt"]) == start
        request("POST", decision, outsider, {"expectedVersion": proposal["version"], "accepted": True}, expected=(404,))
        results = race([lambda accepted=accepted: request("POST", decision, buyer,
                                                                 {"expectedVersion": proposal["version"], "accepted": accepted},
                                                                 expected=(204, 409)) for accepted in (True, False)])
        assert sorted(code for code, _ in results) == [204, 409]
        expected_start = target if results[0][0] == 204 else start
        end = get(order, buyer)
        assert dt.datetime.fromisoformat(end["startsAt"]) == expected_start
        assert end["priceMinor"] == now["priceMinor"] and get(visit, buyer).get("reschedule") is None
        print("PASS local HTTP/PG: linked Executor, decline, assignment revocation and ETA reset, partner isolation,"
              " concurrent reassignment and contested reschedule consent, unchanged price.")
    finally:
        request("POST", order + "/cancel", buyer)


if __name__ == "__main__":
    main()
