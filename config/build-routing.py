"""Create a signed-routing candidate from the bundled production route inputs."""

import argparse
from datetime import datetime, timedelta
from ipaddress import ip_network
import json
from pathlib import Path
import re


root = Path(__file__).resolve().parent
assets = root.parent / "levik_vpn_android" / "app" / "src" / "main" / "assets"


def lines(filename):
    return dict.fromkeys(
        value for line in (assets / filename).read_text(encoding="utf-8").splitlines()
        if (value := line.strip()) and not value.startswith("#")
    )


def cidrs(filename, version, minimum):
    addresses = [ip_network(line) for line in lines(filename)]
    if len(addresses) < minimum or any(
        address.version != version or not address.is_global or address.prefixlen == 0
        for address in addresses
    ):
        raise ValueError(f"Invalid or incomplete CIDRs in {filename}")
    return list(map(str, addresses))


def domains():
    labels = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+")
    values = list(lines("lte_whitelist_domains.txt"))
    if len(values) < 700 or any(len(value) > 253 or not labels.fullmatch(value) for value in values):
        raise ValueError("Invalid or incomplete LTE allow-list domains")
    return values


def utc_timestamp(value):
    if not value.endswith("Z"):
        raise ValueError("The issue time must be a UTC timestamp ending in Z")
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--sequence", type=int, required=True)
parser.add_argument("--issued-at", required=True)
args = parser.parse_args()
if args.sequence < 1:
    parser.error("--sequence must be positive")
issued = utc_timestamp(args.issued_at)
document = {
    "schema": 1,
    "sequence": args.sequence,
    "keyId": "levik-config-p256-v1",
    "issuedAt": args.issued_at,
    "expiresAt": (issued + timedelta(days=180)).isoformat().replace("+00:00", "Z"),
    "ruIpv4": cidrs("ru_ipv4.cidr", 4, 1000),
    "ruIpv6": cidrs("ru_ipv6.cidr", 6, 100),
    "lteIpv4": cidrs("lte_whitelist_ipv4.cidr", 4, 25_000),
    "lteDomains": domains(),
}
print(json.dumps(document, separators=(",", ":")))
