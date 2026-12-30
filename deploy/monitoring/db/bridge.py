"""Expose only DB aggregate gauges to the local Prometheus Docker bridge."""
import ipaddress
import json
import re
import subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

HOME = Path.home()
SSH = HOME / ".ssh"


def endpoint():
    network = json.loads(subprocess.check_output(["docker", "network", "inspect", "bunch_default",
                                                  "--format", "{{json .IPAM.Config}}"], timeout=5))[0]
    gateway = ipaddress.IPv4Address(network["Gateway"])
    subnet = ipaddress.IPv4Network(network["Subnet"])
    if gateway not in subnet or not gateway.is_private:
        raise ValueError("Expected private bridge")
    return str(gateway), subnet


def snapshot():
    host = ipaddress.IPv4Address((SSH / "bunch_metrics.host").read_text().strip())
    data = subprocess.check_output([
        "ssh", "-F", "/dev/null", "-i", str(SSH / "bunch_metrics"),
        "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes", "-o", "ConnectTimeout=3",
        "-o", "StrictHostKeyChecking=yes", "-o", f"UserKnownHostsFile={SSH}/bunch_metrics.known",
        f"bunch@{host}", "metrics"
    ], timeout=4)
    if not data or len(data) > 16384 or not all(
            re.fullmatch(rb"(?:# HELP bunch_db_\w+ .+|# TYPE bunch_db_\w+ gauge|bunch_db_\w+ [0-9.eE+-]+)", line)
            for line in data.splitlines()):
        raise ValueError("Invalid snapshot")
    return data


class Handler(BaseHTTPRequestHandler):
    timeout = 5

    def do_GET(self):
        if self.path != "/metrics":
            return self.send_error(404)
        try:
            data = snapshot()
        except (ValueError, OSError, subprocess.SubprocessError):
            return self.send_error(503)
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; version=0.0.4")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


class Bridge(HTTPServer):
    def verify_request(self, request, address):
        return ipaddress.ip_address(address[0]) in self.subnet


if __name__ == "__main__":
    gateway, allowed = endpoint()
    with Bridge((gateway, 9817), Handler) as server:
        server.subnet = allowed
        server.serve_forever()
