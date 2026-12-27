#!/usr/bin/env bash
# RDS 지표를 CloudWatch에서 읽어 node-exporter가 읽는 파일로 적는다(LLD-0234 11절). 운영 서버에서 root로 실행한다.
#   sudo bash prod-rds-metrics.sh install <RDS 주소>   이 파일과 5분 타이머를 설치한다. 주소는 스택 출력 RdsEndpoint
#   sudo widyu-prod-rds-metrics collect <RDS 주소>     지금 한 번 읽는다(타이머가 부르는 명령)
set -euo pipefail

INSTALLED=/usr/local/sbin/widyu-prod-rds-metrics
# node-exporter가 읽는 위치(docker-compose.prod.yml). 시험할 때만 바꾼다.
METRICS_DIR="${METRICS_DIR:-/var/lib/widyu-metrics}"

usage() { sed -n '2,4s/^# \{0,1\}//p' "$0" >&2; exit 2; }

[[ $# -eq 2 && "$2" =~ ^([a-z][a-z0-9-]*)\.[a-z0-9]+\.([a-z0-9-]+)\.rds\.amazonaws\.com$ ]] || usage
db="${BASH_REMATCH[1]}"
region="${BASH_REMATCH[2]}"

install_timer() {
  # 릴리스 폴더는 배포 뒤 지워지므로 고정된 위치에 복사해 둔다.
  install -o root -g root -m 755 "$0" "$INSTALLED"
  install -d -m 755 "$METRICS_DIR"
  cat > /etc/systemd/system/widyu-prod-rds-metrics.service <<UNIT
[Unit]
Description=WIDYU RDS metrics from CloudWatch
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
ExecStart=$INSTALLED collect $1
TimeoutStartSec=2min
UNIT
  cat > /etc/systemd/system/widyu-prod-rds-metrics.timer <<'UNIT'
[Unit]
Description=WIDYU RDS metrics every 5 minutes

[Timer]
OnCalendar=*:0/5
Persistent=true

[Install]
WantedBy=timers.target
UNIT
  systemctl daemon-reload
  systemctl enable --now widyu-prod-rds-metrics.timer
  systemctl start widyu-prod-rds-metrics.service
  systemctl list-timers widyu-prod-rds-metrics.timer --no-pager
}

collect() {
  local file="$METRICS_DIR/widyu_rds.prom" queries now
  # 실패하면 옛 값을 남기지 않는다. 멈춘 값이 정상으로 보이는 것보다 빈 그래프가 낫다.
  trap 'rm -f "$METRICS_DIR/widyu_rds.prom" "$METRICS_DIR/widyu_rds.prom.tmp"' ERR
  queries=$(python3 - "$db" <<'PY'
import json, sys
metrics = {
    "cpu_percent": "CPUUtilization",
    "free_memory_bytes": "FreeableMemory", "free_storage_bytes": "FreeStorageSpace",
    "connections": "DatabaseConnections",
    "read_latency_seconds": "ReadLatency", "write_latency_seconds": "WriteLatency",
}
print(json.dumps([{"Id": key, "MetricStat": {
    "Metric": {"Namespace": "AWS/RDS", "MetricName": name,
               "Dimensions": [{"Name": "DBInstanceIdentifier", "Value": sys.argv[1]}]},
    "Period": 60, "Stat": "Average"}} for key, name in metrics.items()]))
PY
)
  now=$(date +%s)
  # CloudWatch 값은 몇 분 늦게 도착한다. 10분을 읽어 가장 최근 값만 쓴다.
  aws cloudwatch get-metric-data --region "$region" --output json --scan-by TimestampDescending \
    --start-time "$((now - 600))" --end-time "$now" --metric-data-queries "$queries" |
    python3 -c '
import json, sys
values = {r["Id"]: r["Values"][0] for r in json.load(sys.stdin)["MetricDataResults"] if r["Values"]}
if not values:
    sys.exit("CloudWatch returned no RDS data.")
for key, value in values.items():
    print(f"# TYPE widyu_rds_{key} gauge\nwidyu_rds_{key} {value}")
' > "$file.tmp"
  chmod 644 "$file.tmp"
  mv -f "$file.tmp" "$file"
}

case "$1" in
  install) install_timer "$2" ;;
  collect) collect ;;
  *) usage ;;
esac
