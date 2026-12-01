"""Preview and explicitly publish versioned prompts through the existing admin API.

No channel discovery by name, database access or automatic rollback. Authentication
is read only from ADTUNE_ADMIN_SESSION; plans and output never contain the cookie.
"""

import argparse
import difflib
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from urllib import error, parse, request
from uuid import UUID


class RolloutError(RuntimeError):
    pass


class ApiError(RolloutError):
    def __init__(self, message, uncertain=False):
        super().__init__(message)
        self.uncertain = uncertain


class ApplyError(RolloutError):
    def __init__(self, message, applied, remaining, uncertain=None):
        self.applied = applied
        self.remaining = remaining
        self.uncertain = uncertain
        super().__init__(f"{message}; confirmed={applied}; remaining={remaining}; "
                         f"uncertain={uncertain}. Create and review a fresh plan before retrying.")


def canonical_digest(value):
    data = json.dumps(value, ensure_ascii=False, sort_keys=True,
                      separators=(",", ":"), allow_nan=False).encode("utf-8")
    return hashlib.sha256(data).hexdigest()


def plan_digest(plan):
    return canonical_digest(plan)


def normalize_base_url(value):
    if not isinstance(value, str):
        raise RolloutError("base-url must be a string")
    try:
        url = parse.urlsplit(value)
    except ValueError as exc:
        raise RolloutError("Invalid base-url") from exc
    if (url.scheme not in ("http", "https") or not url.hostname or url.username
            or url.password or url.query or url.fragment or url.path not in ("", "/")):
        raise RolloutError("base-url must be an HTTP(S) origin without credentials, path or query")
    if url.scheme == "http" and url.hostname not in ("localhost", "127.0.0.1", "::1"):
        raise RolloutError("Plain HTTP is allowed only for loopback; otherwise use HTTPS")
    try:
        url.port
    except ValueError as exc:
        raise RolloutError("Invalid base-url port") from exc
    return f"{url.scheme}://{url.netloc}"


def channel_uuid(value):
    try:
        return str(UUID(value))
    except (ValueError, TypeError, AttributeError) as exc:
        raise RolloutError("Channel selection requires a UUID") from exc


def replacement(value):
    if (not isinstance(value, dict) or set(value) != {"instruction", "checklist"}
            or not isinstance(value["instruction"], str) or not value["instruction"].strip()
            or value["instruction"] != value["instruction"].strip()
            or not isinstance(value["checklist"], list) or not value["checklist"]
            or any(not isinstance(item, str) or not item.strip() or item != item.strip()
                   for item in value["checklist"])):
        raise RolloutError("Bundle entries require a trimmed instruction and nonempty checklist")
    return value


def snapshot(value):
    fields = {"id", "name", "description", "limits", "number", "instruction", "checklist", "isActive"}
    if not isinstance(value, dict) or set(value) != fields:
        raise RolloutError("Unexpected admin channel snapshot fields")
    channel_uuid(value["id"])
    if (type(value["number"]) is not int or value["number"] < 1
            or type(value["isActive"]) is not bool
            or any(not isinstance(value[key], str) for key in ("name", "description", "instruction"))
            or not isinstance(value["checklist"], list)
            or any(not isinstance(item, str) for item in value["checklist"])):
        raise RolloutError("Invalid admin channel snapshot values")
    limits = value["limits"]
    if (not isinstance(limits, dict) or set(limits) != {"titleLimit", "textLimit"}
            or any(item is not None and (type(item) is not int or item < 1)
                   for item in limits.values())):
        raise RolloutError("Invalid admin channel limits")
    return value


def validate_bundle(bundle):
    if (not isinstance(bundle, dict) or set(bundle) != {"version", "channels"}
            or not isinstance(bundle["version"], str) or not bundle["version"].strip()
            or not isinstance(bundle["channels"], dict) or not bundle["channels"]):
        raise RolloutError("Invalid versioned prompt bundle")
    for key, entry in bundle["channels"].items():
        if not isinstance(key, str) or not re.fullmatch(r"[a-z][a-z0-9_-]*", key):
            raise RolloutError("Invalid bundle key")
        replacement(entry)


def channel_map(channels):
    result = {}
    for item in channels:
        snapshot(item)
        key = channel_uuid(item["id"])
        if key in result:
            raise RolloutError("Duplicate channel UUID in admin response")
        result[key] = item
    return result


def require_preservable_metadata(before):
    # ChannelInput.parse strips these fields. Refuse legacy SQL values that the
    # existing API would silently normalize instead of promising preservation.
    if (not before["name"].strip() or before["name"] != before["name"].strip()
            or before["description"] != before["description"].strip()):
        raise RolloutError("Selected channel metadata would be normalized by the API; "
                           "resolve it separately before publishing prompts")


def build_plan(base_url, bundle, mappings, current_channels):
    validate_bundle(bundle)
    if not mappings:
        raise RolloutError("Select channels explicitly using bundle-key=UUID")
    current = channel_map(current_channels)
    operations, skipped, selected = [], [], set()
    for key, value in sorted(mappings.items()):
        channel_id = channel_uuid(value)
        if key not in bundle["channels"] or channel_id not in current or channel_id in selected:
            raise RolloutError("Unknown bundle key/channel UUID or duplicate selected UUID")
        selected.add(channel_id)
        before = current[channel_id]
        candidate = bundle["channels"][key]
        if all(before[field] == candidate[field] for field in candidate):
            skipped.append({"bundleKey": key, "channelId": channel_id, "reason": "unchanged"})
            continue
        require_preservable_metadata(before)
        operations.append({"bundleKey": key, "channelId": channel_id,
                           "expectedNumber": before["number"], "before": before,
                           "beforeSha256": canonical_digest(before), "replacement": candidate})
    return {"format": 1, "baseUrl": normalize_base_url(base_url),
            "bundleVersion": bundle["version"], "bundleSha256": canonical_digest(bundle),
            "operations": operations, "skipped": skipped}


def update_payload(operation):
    before = operation["before"]
    return {**{key: before[key] for key in ("name", "description", "limits", "isActive")},
            **operation["replacement"], "expectedNumber": operation["expectedNumber"]}


def validate_plan(plan, bundle):
    validate_bundle(bundle)
    if (not isinstance(plan, dict) or set(plan) != {"format", "baseUrl", "bundleVersion", "bundleSha256", "operations", "skipped"}
            or type(plan["format"]) is not int or plan["format"] != 1
            or plan["baseUrl"] != normalize_base_url(plan["baseUrl"])
            or plan["bundleVersion"] != bundle["version"]
            or plan["bundleSha256"] != canonical_digest(bundle)
            or not isinstance(plan["operations"], list) or not isinstance(plan["skipped"], list)):
        raise RolloutError("Plan format, origin or bundle changed; create a fresh preview")
    seen_ids, seen_keys = set(), set()
    for operation in plan["operations"]:
        if not isinstance(operation, dict) or set(operation) != {"bundleKey", "channelId", "expectedNumber", "before", "beforeSha256", "replacement"}:
            raise RolloutError("Invalid plan operation")
        before = snapshot(operation["before"])
        require_preservable_metadata(before)
        key, channel_id = operation["bundleKey"], operation["channelId"]
        if (key not in bundle["channels"] or channel_id != channel_uuid(before["id"])
                or operation["expectedNumber"] != before["number"]
                or type(operation["expectedNumber"]) is not int
                or operation["beforeSha256"] != canonical_digest(before)
                or operation["replacement"] != bundle["channels"][key]
                or channel_id in seen_ids or key in seen_keys):
            raise RolloutError("Plan snapshot, selection or replacement changed")
        seen_ids.add(channel_id)
        seen_keys.add(key)
    for entry in plan["skipped"]:
        if (not isinstance(entry, dict) or set(entry) != {"bundleKey", "channelId", "reason"}
                or entry["bundleKey"] not in bundle["channels"] or entry["reason"] != "unchanged"
                or entry["channelId"] != channel_uuid(entry["channelId"])
                or entry["channelId"] in seen_ids or entry["bundleKey"] in seen_keys):
            raise RolloutError("Invalid unchanged selection in plan")
        seen_ids.add(entry["channelId"])
        seen_keys.add(entry["bundleKey"])


def apply_plan(plan, approved_digest, api, bundle):
    validate_plan(plan, bundle)
    if approved_digest != plan_digest(plan):
        raise RolloutError("Approval digest does not match the reviewed plan")
    if getattr(api, "base_url", plan["baseUrl"]) != plan["baseUrl"]:
        raise RolloutError("API origin differs from reviewed plan")
    operations = plan["operations"]
    applied = []

    def check(operation, current):
        item = current.get(operation["channelId"])
        if item is None or canonical_digest(item) != operation["beforeSha256"]:
            raise RolloutError("Current channel snapshot changed; no blind overwrite allowed")

    # Validate every selected channel before making the first write.
    current = channel_map(api.list_channels())
    for operation in operations:
        check(operation, current)
    for index, operation in enumerate(operations):
        channel_id = operation["channelId"]
        remaining = [entry["channelId"] for entry in operations[index:]]
        try:
            check(operation, channel_map(api.list_channels()))
        except Exception as exc:
            raise ApplyError("Pre-update snapshot check failed", applied, remaining) from exc
        try:
            result = snapshot(api.update_channel(channel_id, update_payload(operation)))
            expected = {**operation["before"], **operation["replacement"],
                        "number": operation["expectedNumber"] + 1}
            if result != expected:
                raise ApiError("Unexpected update response", uncertain=True)
        except Exception as exc:
            uncertain = channel_id if not isinstance(exc, ApiError) or exc.uncertain else None
            raise ApplyError("Update failed; publication stopped", applied, remaining, uncertain) from exc
        applied.append(channel_id)
    return applied


def preview(plan):
    lines = [f"Origin: {plan['baseUrl']}", f"Bundle: {plan['bundleVersion']}"]
    for operation in plan["operations"]:
        before = operation["before"]
        lines.append(f"\n{operation['bundleKey']} = {operation['channelId']}: version {before['number']} -> {before['number'] + 1}")
        lines.append(f"Preserved: name={before['name']!r}, description={before['description']!r}, isActive={before['isActive']}, limits={before['limits']}")
        for field in ("instruction", "checklist"):
            old, new = before[field], operation["replacement"][field]
            if isinstance(old, list):
                old, new = "\n".join(old), "\n".join(new)
            lines.extend(difflib.unified_diff(old.splitlines(), new.splitlines(),
                         fromfile=f"before/{field}", tofile=f"after/{field}", lineterm=""))
    for entry in plan["skipped"]:
        lines.append(f"Unchanged, skipped: {entry['bundleKey']} = {entry['channelId']}")
    lines.append(f"\nPlan SHA256: {plan_digest(plan)}")
    return "\n".join(lines)


class NoRedirects(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class AdminApi:
    def __init__(self, base_url, session):
        self.base_url = normalize_base_url(base_url)
        if not session or not re.fullmatch(r"[A-Za-z0-9_-]+", session):
            raise RolloutError("Set ADTUNE_ADMIN_SESSION to the session token, without a Cookie prefix")
        self._session = session
        self._opener = request.build_opener(request.ProxyHandler({}), NoRedirects())

    def _request(self, method, suffix="", body=None):
        headers = {"Accept": "application/json", "Cookie": f"session={self._session}", "Origin": self.base_url}
        if body is not None:
            headers["Content-Type"] = "application/json"
        req = request.Request(self.base_url + "/api/v1/admin/channels" + suffix,
                              data=None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8"),
                              headers=headers, method=method)
        try:
            with self._opener.open(req, timeout=20) as response:
                raw = response.read(1_048_577)
                if response.status != 200 or len(raw) > 1_048_576:
                    raise ValueError("Unexpected response")
                return json.loads(raw.decode("utf-8"))
        except error.HTTPError as exc:
            code = exc.code
            exc.close()
            raise ApiError(f"Admin API returned HTTP {code}; redirects are disabled",
                           uncertain=method == "PUT" and code >= 500) from None
        except (error.URLError, OSError, ValueError) as exc:
            raise ApiError("Admin API transport or response failed",
                           uncertain=method == "PUT") from None

    def list_channels(self):
        value = self._request("GET")
        if not isinstance(value, dict) or not isinstance(value.get("items"), list):
            raise ApiError("Invalid admin channel list")
        return value["items"]

    def update_channel(self, channel_id, payload):
        return self._request("PUT", "/" + channel_uuid(channel_id), payload)


def load_json(path):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise RolloutError("Duplicate JSON key")
            result[key] = value
        return result
    try:
        return json.loads(Path(path).read_text(encoding="utf-8-sig"), object_pairs_hook=unique,
                          parse_constant=lambda _: (_ for _ in ()).throw(ValueError("Invalid JSON constant")))
    except (OSError, ValueError) as exc:
        raise RolloutError("Cannot read valid JSON input") from None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    plan_parser = commands.add_parser("plan", help="Read-only preview; explicit selections only")
    plan_parser.add_argument("--base-url", required=True)
    plan_parser.add_argument("--bundle", required=True)
    plan_parser.add_argument("--channel", action="append", required=True, metavar="KEY=UUID")
    plan_parser.add_argument("--out", required=True)
    apply_parser = commands.add_parser("apply", help="Publish exactly the reviewed plan")
    apply_parser.add_argument("--plan", required=True)
    apply_parser.add_argument("--bundle", required=True)
    apply_parser.add_argument("--approve-plan-sha256", required=True)
    args = parser.parse_args(argv)
    try:
        bundle = load_json(args.bundle)
        validate_bundle(bundle)
        if args.command == "plan":
            mappings = {}
            for selected in args.channel:
                key, separator, value = selected.partition("=")
                if not separator or key in mappings:
                    raise RolloutError("Each --channel must be a unique bundle-key=UUID")
                mappings[key] = value
            api = AdminApi(args.base_url, os.environ.get("ADTUNE_ADMIN_SESSION"))
            plan = build_plan(args.base_url, bundle, mappings, api.list_channels())
            with Path(args.out).open("x", encoding="utf-8") as output:
                json.dump(plan, output, ensure_ascii=False, indent=2, allow_nan=False)
                output.write("\n")
            print(preview(plan))
        else:
            plan = load_json(args.plan)
            validate_plan(plan, bundle)
            if plan_digest(plan) != args.approve_plan_sha256:
                raise RolloutError("Approval digest does not match the reviewed plan")
            api = AdminApi(plan["baseUrl"], os.environ.get("ADTUNE_ADMIN_SESSION"))
            applied = apply_plan(plan, args.approve_plan_sha256, api, bundle)
            print(f"Published channel UUIDs: {applied}")
        return 0
    except (RolloutError, OSError) as exc:
        print(f"Rollout stopped: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
