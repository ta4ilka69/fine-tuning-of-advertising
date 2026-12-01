"""Publication safety tests using a loopback HTTP server and disposable files only."""

from contextlib import redirect_stdout, redirect_stderr
from copy import deepcopy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch


BACKEND = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("prompt_rollout", BACKEND / "scripts/rollout-prompts.py")
ROLLOUT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ROLLOUT)
TOKEN = "not-a-real-admin-session-test-token-487"
IDS = {"avito": "11111111-1111-4111-8111-111111111111",
       "cian": "22222222-2222-4222-8222-222222222222",
       "telegram": "33333333-3333-4333-8333-333333333333"}


def bundle():
    return {"version": "test-v1", "channels": {
        key: {"instruction": f"Новый промпт {key}.", "checklist": [f"Новое правило {key}"]}
        for key in IDS}}


def snapshots():
    return [{"id": value, "name": f"Своя площадка {key}", "description": "Описание владельца",
             "limits": {"titleLimit": 73 if key == "cian" else None, "textLimit": 2301},
             "number": 7, "instruction": "Авторский старый промпт.",
             "checklist": ["Своё правило"], "isActive": key != "cian"} for key, value in IDS.items()]


class FakeAdmin:
    def __init__(self):
        self.channels = {item["id"]: item for item in snapshots()}
        self.requests = []
        self.puts = []
        self.get_count = 0
        self.on_get = None
        self.after_put = None
        self.fail_put = None
        self.fail_status = 409
        self.write_before_failure = False
        self.redirect = None
        self.get_error = None
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def reply(self, status, body):
                data = json.dumps(body, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                owner.requests.append(("GET", self.path, self.headers.get("Cookie"), self.headers.get("Origin")))
                owner.get_count += 1
                if owner.redirect:
                    self.send_response(302)
                    self.send_header("Location", owner.redirect)
                    self.end_headers()
                    return
                if owner.get_error:
                    self.reply(owner.get_error, {"title": "Server accidentally echoed " + TOKEN})
                    return
                if owner.on_get:
                    owner.on_get(owner.get_count, owner.channels)
                self.reply(200, {"items": deepcopy(list(owner.channels.values()))})

            def do_PUT(self):
                owner.requests.append(("PUT", self.path, self.headers.get("Cookie"), self.headers.get("Origin")))
                payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                channel_id = self.path.rsplit("/", 1)[-1]
                owner.puts.append((channel_id, deepcopy(payload)))
                current = owner.channels[channel_id]
                if payload["expectedNumber"] != current["number"]:
                    self.reply(409, {"code": "VERSION_CONFLICT"})
                    return
                should_fail = owner.fail_put == len(owner.puts)
                if not should_fail or owner.write_before_failure:
                    updated = {**current, **{key: payload[key] for key in (
                        "name", "description", "limits", "isActive", "instruction", "checklist")},
                               "number": current["number"] + 1}
                    owner.channels[channel_id] = updated
                if should_fail:
                    self.reply(owner.fail_status, {"title": "Untrusted provider body " + TOKEN})
                    return
                if owner.after_put:
                    owner.after_put(len(owner.puts), owner.channels)
                self.reply(200, deepcopy(owner.channels[channel_id]))

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.base_url = f"http://127.0.0.1:{self.server.server_port}"
        self.thread = threading.Thread(target=lambda: self.server.serve_forever(poll_interval=0.01), daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)


class PromptRolloutTests(unittest.TestCase):
    def setUp(self):
        self.api_server = FakeAdmin()
        self.addCleanup(self.api_server.close)
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.bundle = bundle()
        self.bundle_path = self.directory / "bundle.json"
        self.bundle_path.write_text(json.dumps(self.bundle, ensure_ascii=False), encoding="utf-8")
        self.plan_path = self.directory / "reviewed-plan.json"
        self.api = ROLLOUT.AdminApi(self.api_server.base_url, TOKEN)

    def make_plan(self, keys=("avito", "cian", "telegram")):
        return ROLLOUT.build_plan(self.api_server.base_url, self.bundle,
                                  {key: IDS[key] for key in keys}, deepcopy(list(self.api_server.channels.values())))

    def apply(self, plan):
        return ROLLOUT.apply_plan(plan, ROLLOUT.plan_digest(plan), self.api, self.bundle)

    def cli(self, arguments):
        stdout, stderr = io.StringIO(), io.StringIO()
        with patch.dict(os.environ, {"ADTUNE_ADMIN_SESSION": TOKEN}), redirect_stdout(stdout), redirect_stderr(stderr):
            status = ROLLOUT.main(arguments)
        self.assertNotIn(TOKEN, stdout.getvalue() + stderr.getvalue())
        return status, stdout.getvalue(), stderr.getvalue()

    def test_cli_preview_reads_only_and_keeps_auth_out_of_review_file(self):
        before = deepcopy(self.api_server.channels)
        status, output, _ = self.cli(["plan", "--base-url", self.api_server.base_url,
            "--bundle", str(self.bundle_path), "--channel", "cian=" + IDS["cian"], "--out", str(self.plan_path)])
        self.assertEqual(status, 0)
        self.assertIn("Plan SHA256:", output)
        self.assertEqual(self.api_server.puts, [])
        self.assertEqual(self.api_server.channels, before)
        self.assertTrue(all(item[0] == "GET" for item in self.api_server.requests))
        self.assertNotIn(TOKEN, self.plan_path.read_text(encoding="utf-8"))
        self.assertEqual(len(json.loads(self.plan_path.read_text(encoding="utf-8"))["operations"]), 1)

    def test_cli_apply_only_selected_channel_preserves_custom_metadata(self):
        before = deepcopy(self.api_server.channels)
        plan = self.make_plan(("cian",))
        self.plan_path.write_text(json.dumps(plan, ensure_ascii=False), encoding="utf-8")
        status, _, _ = self.cli(["apply", "--plan", str(self.plan_path), "--bundle", str(self.bundle_path),
                                 "--approve-plan-sha256", ROLLOUT.plan_digest(plan)])
        self.assertEqual(status, 0)
        self.assertEqual(len(self.api_server.puts), 1)
        updated = self.api_server.channels[IDS["cian"]]
        for key in ("name", "description", "limits", "isActive"):
            self.assertEqual(updated[key], before[IDS["cian"]][key])
        self.assertEqual(updated["number"], 8)
        self.assertEqual(updated["instruction"], self.bundle["channels"]["cian"]["instruction"])
        self.assertEqual(self.api_server.channels[IDS["avito"]], before[IDS["avito"]])
        for _, path, cookie, origin in self.api_server.requests:
            self.assertTrue(path.startswith("/api/v1/admin/channels"))
            self.assertEqual(cookie, "session=" + TOKEN)
            self.assertEqual(origin, self.api_server.base_url)

    def test_unchanged_target_is_noop_without_new_version(self):
        self.api_server.channels[IDS["cian"]].update(self.bundle["channels"]["cian"])
        before = deepcopy(self.api_server.channels)
        plan = self.make_plan(("cian",))
        self.assertEqual(plan["operations"], [])
        self.assertEqual(self.apply(plan), [])
        self.assertEqual(self.api_server.puts, [])
        self.assertEqual(self.api_server.channels, before)

    def test_all_targets_are_revalidated_before_first_write(self):
        plan = self.make_plan()
        self.api_server.channels[IDS["telegram"]]["number"] += 1
        with self.assertRaises(ROLLOUT.RolloutError):
            self.apply(plan)
        self.assertEqual(self.api_server.puts, [])

    def test_same_version_metadata_or_prompt_change_is_not_overwritten(self):
        for field, value in (("description", "Другой администратор"), ("instruction", "Чужой промпт"),
                              ("limits", {"titleLimit": 999, "textLimit": None})):
            with self.subTest(field=field):
                self.api_server.channels = {item["id"]: item for item in snapshots()}
                plan = self.make_plan(("cian",))
                self.api_server.channels[IDS["cian"]][field] = value
                with self.assertRaises(ROLLOUT.RolloutError):
                    self.apply(plan)
                self.assertEqual(self.api_server.puts, [])

    def test_modified_review_file_or_bundle_cannot_use_old_approval(self):
        plan = self.make_plan()
        approved = ROLLOUT.plan_digest(plan)
        tampered = deepcopy(plan)
        tampered["operations"].reverse()
        with self.assertRaises(ROLLOUT.RolloutError):
            ROLLOUT.apply_plan(tampered, approved, self.api, self.bundle)
        changed_bundle = deepcopy(self.bundle)
        changed_bundle["channels"]["cian"]["instruction"] = "Изменено после проверки."
        with self.assertRaises(ROLLOUT.RolloutError):
            ROLLOUT.apply_plan(plan, approved, self.api, changed_bundle)
        self.assertEqual(self.api_server.puts, [])

    def test_changed_target_between_writes_stops_and_reports_confirmed_remaining(self):
        plan = self.make_plan()
        def modify_second(count, channels):
            if count == 1:
                channels[IDS["cian"]]["description"] = "Позднее изменение"
        self.api_server.after_put = modify_second
        with self.assertRaises(ROLLOUT.ApplyError) as failure:
            self.apply(plan)
        self.assertEqual(failure.exception.applied, [IDS["avito"]])
        self.assertEqual(failure.exception.remaining, [IDS["cian"], IDS["telegram"]])
        self.assertIsNone(failure.exception.uncertain)
        self.assertEqual(len(self.api_server.puts), 1)

    def test_partial_http_conflict_stops_without_retry_or_rollback(self):
        self.api_server.fail_put = 2
        self.api_server.fail_status = 409
        with self.assertRaises(ROLLOUT.ApplyError) as failure:
            self.apply(self.make_plan())
        self.assertEqual(failure.exception.applied, [IDS["avito"]])
        self.assertEqual(failure.exception.remaining, [IDS["cian"], IDS["telegram"]])
        self.assertIsNone(failure.exception.uncertain)
        self.assertEqual([channel for channel, _ in self.api_server.puts], [IDS["avito"], IDS["cian"]])
        self.assertEqual(self.api_server.channels[IDS["avito"]]["number"], 8)
        self.assertEqual(self.api_server.channels[IDS["telegram"]]["number"], 7)

    def test_server_error_after_write_is_reported_as_uncertain_and_never_retried(self):
        self.api_server.fail_put = 2
        self.api_server.fail_status = 500
        self.api_server.write_before_failure = True
        with self.assertRaises(ROLLOUT.ApplyError) as failure:
            self.apply(self.make_plan())
        self.assertEqual(failure.exception.applied, [IDS["avito"]])
        self.assertEqual(failure.exception.uncertain, IDS["cian"])
        self.assertEqual(failure.exception.remaining, [IDS["cian"], IDS["telegram"]])
        self.assertEqual(len(self.api_server.puts), 2)
        self.assertEqual(self.api_server.channels[IDS["cian"]]["number"], 8)

    def test_redirect_never_forwards_session_to_another_origin(self):
        target = FakeAdmin()
        self.addCleanup(target.close)
        self.api_server.redirect = target.base_url + "/stolen-cookie"
        with self.assertRaises(ROLLOUT.ApiError):
            self.api.list_channels()
        self.assertEqual(target.requests, [])

    def test_http_errors_do_not_print_cookie_or_untrusted_response_body(self):
        self.api_server.get_error = 403
        status, _, stderr = self.cli(["plan", "--base-url", self.api_server.base_url,
            "--bundle", str(self.bundle_path), "--channel", "cian=" + IDS["cian"], "--out", str(self.plan_path)])
        self.assertEqual(status, 1)
        self.assertIn("HTTP 403", stderr)
        self.assertNotIn("Server accidentally echoed", stderr)
        self.assertFalse(self.plan_path.exists())

    def test_metadata_that_server_would_trim_is_rejected_before_write(self):
        self.api_server.channels[IDS["cian"]]["description"] = " custom "
        with self.assertRaises(ROLLOUT.RolloutError):
            self.make_plan(("cian",))
        self.assertEqual(self.api_server.puts, [])

    def test_preview_never_overwrites_existing_review_file(self):
        self.plan_path.write_text("keep my reviewed file", encoding="utf-8")
        status, _, _ = self.cli(["plan", "--base-url", self.api_server.base_url,
            "--bundle", str(self.bundle_path), "--channel", "cian=" + IDS["cian"], "--out", str(self.plan_path)])
        self.assertEqual(status, 1)
        self.assertEqual(self.plan_path.read_text(encoding="utf-8"), "keep my reviewed file")
        self.assertEqual(self.api_server.puts, [])


if __name__ == "__main__":
    unittest.main()
