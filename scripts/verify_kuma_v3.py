"""Exercise auth, Socket.IO monitor writes and statistics on an isolated local v3 QA server."""

from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import hmac
import http.cookiejar
import json
import os
import struct
import time
import urllib.parse
import urllib.request


class Probe:
    def __init__(self, base: str):
        parsed = urllib.parse.urlparse(base)
        if parsed.hostname not in ("127.0.0.1", "localhost"):
            raise ValueError("This destructive QA probe requires an isolated localhost server")
        self.base = base.rstrip("/")
        self.cookies = http.cookiejar.CookieJar()
        self.http = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))
        self.sid = ""
        self.ack = 0
        self.events: dict[str, list] = {}

    def request(self, path: str, payload=None, raw=False):
        body = None if payload is None else (payload if raw else json.dumps(payload)).encode()
        request = urllib.request.Request(self.base + path, data=body)
        request.add_header("Content-Type", "text/plain;charset=UTF-8" if raw else "application/json")
        request.add_header("Origin", self.base)
        with self.http.open(request, timeout=35) as response:
            result = response.read(1_048_576).decode()
        return result if raw else json.loads(result)

    def socket_path(self):
        return "/socket.io/?EIO=4&transport=polling&sid=" + self.sid

    def packets(self):
        packets = self.request(self.socket_path(), raw=True).split("\x1e")
        for packet in packets:
            if packet == "2":
                self.request(self.socket_path(), "3", raw=True)
            elif packet.startswith("42["):
                event = json.loads(packet[2:])
                self.events.setdefault(event[0], []).append(event[1:])
        return packets

    def connect(self, authenticated=True):
        opening = self.request("/socket.io/?EIO=4&transport=polling", raw=True)
        assert opening.startswith("0"), "Expected Engine.IO handshake"
        self.sid = json.loads(opening[1:])["sid"]
        self.request(self.socket_path(), "40", raw=True)
        deadline = time.monotonic() + 30
        self.events.clear()
        if not authenticated:
            self.packets()
            return
        while "session" not in self.events and time.monotonic() < deadline:
            self.packets()
        assert "session" in self.events, "Socket did not authenticate from session cookie"

    def event(self, name, *args):
        self.ack += 1
        prefix = "43" + str(self.ack)
        self.request(self.socket_path(), "42" + str(self.ack) + json.dumps([name, *args]), raw=True)
        for _ in range(20):
            for packet in self.packets():
                if packet.startswith(prefix + "["):
                    result = json.loads(packet[len(prefix):])[0]
                    assert result.get("ok"), f"{name} failed"
                    return result
        raise AssertionError(f"{name} did not acknowledge")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:3003")
    parser.add_argument("--username", default="ursa_qa")
    args = parser.parse_args()
    password = os.environ["URSA_QA_PASSWORD"]
    probe = Probe(args.url)
    assert probe.request("/api/auth/ok")["ok"]
    login = probe.request("/api/auth/sign-in/username", {"username": args.username, "password": password})
    assert login.get("token") and not login.get("twoFactorRedirect"), "Use a fresh QA account without 2FA"
    assert probe.request("/api/auth/get-session").get("session"), "Session validation failed"
    probe.connect()
    assert probe.event("getMonitorList")["ok"]
    monitor = {
        "type": "manual", "name": "URSA v3 temporary compatibility probe", "interval": 60,
        "retryInterval": 60, "resendInterval": 0, "maxretries": 0, "active": False,
        "notificationIDList": {}, "conditions": [], "timeout": 48, "manual_status": 1,
        "accepted_statuscodes": ["200-299"], "kafkaProducerBrokers": [],
        "kafkaProducerSaslOptions": {"mechanism": "None"}, "rabbitmqNodes": [],
        "method": "GET", "url": "", "parent": None,
    }
    monitor_id = probe.event("add", monitor)["monitorID"]
    try:
        saved = probe.event("getMonitor", monitor_id)["monitor"]
        saved["description"] = "Round-trip verification"
        probe.event("editMonitor", saved)
        probe.event("resumeMonitor", monitor_id)
        probe.event("getMonitorBeats", monitor_id, 1)
        probe.event("getMonitorChartData", monitor_id, 24)
        maintenance = probe.event("addMaintenance", {
            "title": "URSA temporary compatibility probe", "strategy": "manual", "active": False,
            "description": "", "timezoneOption": "SAME_AS_SERVER", "intervalDay": 1,
            "cron": "30 3 * * *", "durationMinutes": 60, "dateRange": [None, None],
            "timeRange": [{"hours": 2, "minutes": 0}, {"hours": 3, "minutes": 0}],
            "weekdays": [], "daysOfMonth": [],
        })["maintenanceID"]
        try:
            probe.event("addMonitorMaintenance", maintenance, [{"id": monitor_id}])
            probe.event("resumeMaintenance", maintenance)
            probe.event("pauseMaintenance", maintenance)
        finally:
            probe.event("deleteMaintenance", maintenance)
        notification = probe.event("addNotification", {
            "name": "URSA temporary compatibility probe", "type": "webhook", "isDefault": False,
            "applyExisting": False, "webhookURL": "https://example.invalid/ursa-qa",
            "httpMethod": "post", "webhookContentType": "json",
        }, None)["id"]
        probe.event("deleteNotification", notification)
        slug = "ursa-v3-compatibility-probe"
        probe.event("addStatusPage", "URSA temporary compatibility probe", slug)
        try:
            incident = probe.event("postIncident", slug, {
                "title": "QA", "content": "Temporary compatibility check", "style": "primary",
            })["incident"]["id"]
            probe.event("editIncident", slug, incident, {"title": "Identified", "content": "QA", "style": "danger"})
            probe.event("unpinIncident", slug)
            probe.event("getIncidentHistory", slug, None)
            probe.event("resolveIncident", slug, incident)
            probe.event("deleteIncident", slug, incident)
        finally:
            probe.event("deleteStatusPage", slug)
        probe.event("pauseMonitor", monitor_id)
        probe.connect()
        assert probe.event("getMonitor", monitor_id)["monitor"]["description"] == "Round-trip verification"
    finally:
        probe.event("deleteMonitor", monitor_id, False)
    saved_cookies = copy.deepcopy(list(probe.cookies))
    probe.request("/api/auth/sign-out", {})
    for cookie in saved_cookies:
        probe.cookies.set_cookie(cookie)
    assert probe.request("/api/auth/get-session") is None, "Revoked session remained valid"
    probe.cookies.clear()
    credentials = {"username": args.username, "password": password}
    probe.request("/api/auth/sign-in/username", credentials)
    time.sleep(35)  # Respect the production auth rate limit across the recovery checks.
    factor = probe.request("/api/auth/two-factor/enable", {"password": password})
    secret = urllib.parse.parse_qs(urllib.parse.urlparse(factor["totpURI"]).query)["secret"][0]
    key = base64.b32decode(secret + "=" * (-len(secret) % 8), casefold=True)

    def totp():
        digest = hmac.new(key, struct.pack(">Q", int(time.time()) // 30), hashlib.sha1).digest()
        offset = digest[-1] & 15
        return f"{(struct.unpack('>I', digest[offset:offset + 4])[0] & 0x7fffffff) % 1_000_000:06d}"

    probe.request("/api/auth/two-factor/verify-totp", {"code": totp()})
    probe.request("/api/auth/sign-out", {})
    assert probe.request("/api/auth/sign-in/username", credentials).get("twoFactorRedirect")
    probe.request("/api/auth/two-factor/verify-backup-code", {"code": factor["backupCodes"][0]})
    assert probe.request("/api/auth/get-session").get("session"), "Backup recovery failed"
    probe.request("/api/auth/sign-out", {})
    time.sleep(35)
    assert probe.request("/api/auth/sign-in/username", credentials).get("twoFactorRedirect")
    probe.request("/api/auth/two-factor/verify-totp", {"code": totp()})
    probe.connect()
    probe.request("/api/auth/two-factor/disable", {"password": password})
    probe.request("/api/auth/sign-out", {})
    print("v3 login, session, socket reconnect, monitor CRUD and statistics endpoints passed.")
    print("v3 maintenance, notification and incident writes passed.")
    print("v3 session revocation, TOTP challenge and backup-code recovery passed.")


if __name__ == "__main__":
    main()
