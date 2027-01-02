"""LLD-0234: 운영 관측 구성이 실제 Compose, Java 로그 문구와 어긋나지 않는지 확인한다."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

import test_prod_config

ROOT = Path(__file__).resolve().parents[2]
ALERTING = ROOT / "monitoring/grafana/alerting-prod"
JAVA = ROOT / "backend/widyu-api/src/main/java"
DASHBOARDS = ROOT / "monitoring/grafana/dashboards-prod"
RDS_METRICS = ROOT / "monitoring/rds/prod-rds-metrics.sh"


class ProductionMonitoringTest(unittest.TestCase):
    config = test_prod_config.ProductionComposeTest.config

    def test_every_production_container_has_a_log_limit_and_name_tag(self):
        services = self.config()["services"]
        for name, service in services.items():
            with self.subTest(service=name):
                options = service["logging"]["options"]
                self.assertTrue(options.get("max-size") and options.get("max-file"))
        promtail = (ROOT / "monitoring/promtail/promtail-config.prod.yml").read_text()
        collected = re.search(r'service!~"([^"]+)"', promtail).group(1).split("|")
        names = {service.get("container_name"): service for service in services.values()}
        for container in collected:
            if container == "widyu-stage0":  # 이미지가 있을 때만 켜지는 profile
                continue
            self.assertEqual(names[container]["logging"]["options"]["tag"], "{{.Name}}")

    def test_production_uses_only_production_monitoring_files(self):
        services = self.config()["services"]
        sources = [mount["source"] for name in ("grafana", "prometheus", "promtail", "loki")
                   for mount in services[name]["volumes"] if mount["type"] == "bind"]
        self.assertTrue(any(source.endswith("monitoring/grafana/alerting-prod") for source in sources))
        for source in sources:
            self.assertFalse(source.endswith(("provisioning/alerting", "provisioning/dashboards", "docker.sock")), source)
        self.assertNotIn("alert-relay", services)

    def test_discord_webhook_is_required_without_printing_it(self):
        for value in ("https://example.com/api/webhooks/1/secret-part", "http://discord.com/api/webhooks/1/secret-part"):
            with self.subTest(value=value):
                with self.assertRaisesRegex(ValueError, "DISCORD_WEBHOOK_URL") as raised:
                    test_prod_config.validator.validate(self.config(DISCORD_WEBHOOK_URL=value))
                self.assertNotIn("secret-part", str(raised.exception))

    def test_log_alerts_match_messages_in_java(self):
        rules = (ALERTING / "rules.yml").read_text()
        java = "\n".join(path.read_text() for path in JAVA.rglob("*.java"))
        for text, message in (
                ("[FCM_FAILED]", 'log.error("[FCM_FAILED] Type={} Emergency={} Related={} Recipient={} Attempts={} Reason={}"'),
                ("심박 위급 사건 열기 실패", 'log.error("심박 위급 사건 열기 실패, 심박 저장은 유지하고 복구 대기: memberId={}"'),
                ("인시던트 열기 실패", 'log.warn("인시던트 열기 실패: memberId={},'),
                ("심박 위급 사건 복구 실패", 'log.warn("심박 위급 사건 복구 실패, 다음 주기에 다시 시도: emergencyId={}, memberId={}'),
                ("심박 위급 사건 열기 만료", 'log.warn("심박 위급 사건 열기 만료, 알리지 않음: emergencyId={}, memberId={}'),
                ("heart_emergency_incident_pending_age_seconds", '"heart.emergency.incident.pending.age.seconds"'),
                ("SCHEDULER", '"[SCHEDULER] Task='), ("WS_EXCEPTION", '"[WS_EXCEPTION] Api='),
                ("websocket_work_rejected_total", '"websocket.work.rejected"'),
                ("heart_ai_request_seconds_count", '"heart.ai.request"'),
                ("fcm_credentials_failure_total", '"fcm.credentials.failure"'),
                ("[FCM_CREDENTIALS]", 'log.error("[FCM_CREDENTIALS] Reason={}'),
                ("fcm_degraded_(dropped|skipped)_total", '"fcm.degraded.dropped"'),
                ("fcm_degraded_(dropped|skipped)_total", '"fcm.degraded.skipped"')):
            with self.subTest(text=text):
                self.assertIn(text, rules)
                self.assertIn(message, java)

    def test_cpu_baseline_alert_ignores_missing_data(self):
        rule = (ALERTING / "rules.yml").read_text().split("uid: widyu-prod-cpu-baseline")[1].split("- uid:")[0]
        expr = " ".join(re.search(r"expr: >-\n(.*?)\n +- \{refId: C", rule, re.S).group(1).split())
        threshold = float(re.search(r"type: gt, params: \[(\d+)\]", rule).group(1))

        def series(cpu, mode, share, shape):
            # 1분 간격. start는 이미 쌓인 카운터에서 이어지는 구간, reset은 0부터 다시 시작하는 구간이다.
            step, value, parts = 60 * share, 50000, []
            for kind, minutes in shape:
                if kind == "gap":
                    parts.append(f"_x{minutes}")
                    value += step * minutes
                    continue
                if kind == "reset":
                    value = 0
                parts.append(f"{value:.4f}+{step:.4f}x{minutes - 1}")
                value += step * minutes
            return {"series": f'node_cpu_seconds_total{{job="node-exporter",cpu="{cpu}",mode="{mode}"}}',
                    "values": " ".join(parts)}

        # (상황, 실제 CPU, 24시간 자료의 모양, 기대하는 평균. None이면 판정하지 않는다)
        cases = (
            ("수집을 시작한 지 18시간", 3, [("gap", 361), ("start", 1080)], None),
            ("수집을 시작한 지 22시간", 25, [("gap", 121), ("start", 1320)], 25),
            ("24시간 내내 25%", 25, [("start", 1441)], 25),
            ("Prometheus만 5시간 멈춤", 3, [("start", 600), ("gap", 300), ("start", 541)], 3),
            ("서버를 5시간 끔", 3, [("start", 600), ("gap", 300), ("reset", 541)], None),
            ("10분 재부팅, 낮은 CPU", 3, [("start", 600), ("gap", 10), ("reset", 831)], 3),
            ("10분 재부팅, 높은 CPU", 25, [("start", 600), ("gap", 10), ("reset", 831)], 25),
        )
        image = self.config()["services"]["prometheus"]["image"]
        tests = []
        for name, used, shape, average in cases:
            shares = {"idle": 0.99 - used / 100, "iowait": 0.01, "user": used / 100}
            samples = [] if average is None else [{"labels": "{}", "value": average}]
            tests.append({
                "name": name, "interval": "1m",
                "input_series": [series(cpu, mode, share, shape) for cpu in (0, 1) for mode, share in shares.items()],
                "promql_expr_test": [
                    {"expr": f"round({expr})", "eval_time": "24h", "exp_samples": samples},
                    {"expr": f"round({expr}) > {threshold}", "eval_time": "24h", "exp_samples": samples if used > 20 else []}]})
        result = subprocess.run(
            ["docker", "run", "--rm", "-i", "--network", "none", "--entrypoint", "sh", image, "-c",
             "cat > /tmp/test.yml && promtool test rules /tmp/test.yml"],
            input=json.dumps({"tests": tests}), capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_certificate_metric_names_match_the_renewal_script(self):
        script = (ROOT / "scripts/ssl/prod-cert.sh").read_text()
        rules = (ALERTING / "rules.yml").read_text()
        for name in set(re.findall(r"widyu_tls_\w+", rules)):
            self.assertIn(f"\n{name} ", script)
        directory = re.search(r"METRICS_DIR:-([^}]+)}", script).group(1)
        self.assertIn(f"--collector.textfile.directory=/rootfs{directory}", self.config()["services"]["node-exporter"]["command"])

    def test_home_dashboard_is_the_provisioned_production_dashboard(self):
        grafana = self.config()["services"]["grafana"]
        mounted = {mount["target"]: mount["source"] for mount in grafana["volumes"] if mount["type"] == "bind"}
        directory = "/etc/grafana/provisioning/dashboards"
        self.assertTrue(mounted[directory].endswith("monitoring/grafana/dashboards-prod"))
        self.assertIn(f"path: {directory}/json", (DASHBOARDS / "dashboard.yml").read_text())
        home = grafana["environment"]["GF_DASHBOARDS_DEFAULT_HOME_DASHBOARD_PATH"]
        dashboard = json.loads((DASHBOARDS / Path(home).relative_to(directory)).read_text())
        for panel in dashboard["panels"]:
            for target in panel.get("targets", []):
                self.assertIn(target["datasource"]["uid"], ("prometheus", "loki"), panel["title"])

    def collect_rds(self, directory, aws):
        fake = Path(directory) / "aws"
        fake.write_text(f"#!/bin/sh\n{aws}\n")
        fake.chmod(0o755)
        return subprocess.run(
            ["bash", str(RDS_METRICS), "collect", "widyu-db.abc123.ap-northeast-2.rds.amazonaws.com"],
            env={**os.environ, "PATH": f"{directory}:{os.environ['PATH']}", "METRICS_DIR": directory},
            capture_output=True, text=True)

    def test_dashboard_uses_rds_metrics_the_script_writes(self):
        used = set(re.findall(r"widyu_rds_\w+", (DASHBOARDS / "json/production.json").read_text()))
        self.assertTrue(used)
        with tempfile.TemporaryDirectory() as directory:
            # 요청한 지표를 모두 돌려주는 대역이다. 하나는 자료가 없는 것으로 둔다.
            result = self.collect_rds(directory, """python3 - "$@" <<'PY'
import json, sys
queries = json.loads(sys.argv[sys.argv.index("--metric-data-queries") + 1])
results = [{"Id": q["Id"], "Values": [1.5, 9]} for q in queries] + [{"Id": "empty", "Values": []}]
print(json.dumps({"MetricDataResults": results}))
PY""")
            self.assertEqual(result.returncode, 0, result.stderr)
            written = (Path(directory) / "widyu_rds.prom").read_text()
        self.assertLessEqual(used, set(re.findall(r"^(widyu_rds_\w+) 1\.5$", written, re.M)))
        self.assertNotIn("empty", written)

    def test_failed_rds_collection_removes_old_values(self):
        for aws in ("exit 255", "echo '{\"MetricDataResults\": []}'"):
            with self.subTest(aws=aws), tempfile.TemporaryDirectory() as directory:
                (Path(directory) / "widyu_rds.prom").write_text("widyu_rds_cpu_percent 1\n")
                self.assertNotEqual(self.collect_rds(directory, aws).returncode, 0)
                self.assertEqual(list(Path(directory).glob("widyu_rds*")), [])


if __name__ == "__main__":
    unittest.main()
