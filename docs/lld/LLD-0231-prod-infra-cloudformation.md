# LLD-0231: 운영 서버의 AWS 자원을 CloudFormation 템플릿 한 장으로 만든다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1307, DB 프라이빗 서브넷 #1348, 이전 결과 #1355) |
| Issue | #1307, #1348, #1355 |
| 관련 ADR | [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md)(단일 컨테이너 배포) |
| 작성자 | Claude |
| 작성일 | 2026-12-26 |

## 1. 목적 / 배경

운영 배포 워크플로와 [운영 배포 문서](../production-deployment.md)는 Docker가 설치된 Amazon Linux 2023 서버, RDS, S3 버킷이 이미 있다고 가정한다. 이 자원을 만드는 절차는 저장소에 없다. 콘솔에서 하나씩 만들면 설정을 검토하기 어렵고 같은 구성을 다시 만들 수 없다.

[`infra/aws/production.yml`](../../infra/aws/production.yml) 한 장으로 자원을 정의한다. 2026-12-26에 이 템플릿으로 운영 스택 `widyu-prod`를 만들었다. 과정은 6.1절, 아직 확인하지 못한 것은 10절에 있다. #1348에서 DB 전용 프라이빗 서브넷을 템플릿에 더했다. 2026-12-27에 `widyu-prod`의 DB를 이 서브넷으로 옮겼다. 절차는 6.2절, 결과는 6.3절에 있다.

## 2. 범위

### In scope
- `infra/aws/production.yml`(신규): 서버, DB와 DB 전용 프라이빗 서브넷, 버킷, 보안 그룹, IAM, 예산 알림
- 서버의 첫 부팅 스크립트: 스왑, Docker, Compose, 배포 경로

### Out of scope
- `deploy-prod.yml`의 접속 방식 변경. 여기서는 필요한 AWS 자원만 꺼진 상태로 준비한다
- 앱의 S3 접근 방식 변경(4절)과 사진 서명 주소(#1312, LLD-0232)
- DNS와 인증서. 운영 도메인이 미정이고, 인증서는 서버의 certbot이 받는다
- CloudWatch 경보, 백업 복원 시험

## 3. 자원과 입력값

### 자원 24개 (기본 20개, 배포 접속용 4개는 꺼짐)

| 묶음 | 자원 | 설정 |
| --- | --- | --- |
| 서버 | EC2, 네트워크 인터페이스, 고정 IP와 연결, 보안 그룹, IAM 역할과 인스턴스 프로파일 | `t4g.medium`, 암호화된 gp3 50GB, 80과 443만 공개. 역할에는 Session Manager 권한만 있다 |
| DB | RDS, 파라미터 그룹, 서브넷 그룹, 보안 그룹과 3306 규칙 | MySQL 8.4.13, `db.t4g.small`, 암호화된 gp3 20GB(자동 확장), 단일 AZ, 백업 7일, 비공개, 삭제 방지. 서버 보안 그룹에서 오는 3306만 받는다 |
| DB 네트워크(#1348) | 프라이빗 서브넷 2개, 라우팅 표, 서브넷과 라우팅 표의 연결 2개 | 가용 영역이 다른 `/24` 두 개. 라우팅 표에 경로를 넣지 않아 VPC 안에서만 닿는다. 공인 IP를 자동으로 붙이지 않는다 |
| S3 | 버킷, 앱용 IAM 사용자 | 공개 차단 4개 모두 켬. 버전 관리 켬(#1321). 사용자 권한은 이 버킷의 객체 읽기, 쓰기, 삭제, 분할 업로드 중단과 목록 조회뿐이다 |
| 예산 | 월 예산 1개 | 실제 요금이 80%, 100%를 넘으면 메일을 보낸다. AWS 계정 전체 요금이 기준이다 |
| 배포 접속(`EnableDeploySsh=true`) | IP 목록, 22번 규칙, GitHub OIDC 공급자, 배포 역할 | 5절 |

파라미터 그룹은 `utf8mb4`, `utf8mb4_unicode_ci`, `Asia/Seoul`, `require_secure_transport=1`이다. 앱은 `MYSQL_SSL_MODE` 기본값 `REQUIRED`로 접속하므로 맞는다. MySQL 8.4의 `require_secure_transport` 기본값은 0이라 직접 켠다.

버킷에는 객체를 만료시키는 규칙이 없다. 있는 규칙은 끝나지 않은 분할 업로드의 조각을 1일 뒤 치우는 것뿐이고, 완성된 객체는 건드리지 않는다.

### 입력값

| 이름 | 기본값 | 넣는 값 |
| --- | --- | --- |
| `VpcId` | 없음 | 서울 리전의 기본 VPC |
| `ServerSubnetId` | 없음 | 기본 서브넷 하나 |
| `DbSubnetIds` | 없음 | 가용 영역이 다른 기본 서브넷 2개 이상. `DbUsePrivateSubnets=false`일 때만 DB 서브넷 그룹에 들어가지만 입력은 항상 필요하다 |
| `DbAvailabilityZone` | 없음 | DB를 둘 가용 영역. 서버 서브넷과 같은 영역을 고른다. 지정하지 않으면 RDS가 서브넷 그룹 안에서 임의로 골라 서버와 다른 영역이 될 수 있고, 만든 뒤에는 바꾸기 어렵다 |
| `DbSecondAvailabilityZone` | 없음 | DB 서브넷 그룹의 두 번째 가용 영역. `DbAvailabilityZone`과 다른 영역을 고른다. RDS는 서브넷 그룹에 가용 영역 2개 이상을 요구한다 |
| `DbPrivateSubnetCidrA` | `172.31.64.0/24` | `DbAvailabilityZone`에 만들 프라이빗 서브넷의 대역. 기본 서브넷 4개(`172.31.0.0`~`172.31.63.255`)와 겹치지 않는다 |
| `DbPrivateSubnetCidrB` | `172.31.65.0/24` | `DbSecondAvailabilityZone`에 만들 프라이빗 서브넷의 대역 |
| `DbUsePrivateSubnets` | `true` | DB 서브넷 그룹에 프라이빗 서브넷을 넣을지 정한다. 새 스택은 `true`. DB가 아직 `DbSubnetIds`에 있는 스택은 6.2절의 이전이 끝날 때까지 `false` |
| `ServerImageId` | 없음 | Amazon Linux 2023 표준 arm64 AMI ID(6절 1번) |
| `ServerKeyName` | 없음 | 미리 만든 EC2 키 페어 |
| `DbMasterPassword` | 없음 | 영문, 숫자, `_.~!#%^*+=-`로 16자 이상 41자 이하 |
| `BudgetEmail` | 없음 | 알림을 받을 이메일 |
| `BudgetExtraEmail` | 빈 값 | 예산 알림을 함께 받을 이메일 하나. 비우면 `BudgetEmail`로만 보낸다. 값을 바꾸면 `MonthlyBudget`이 교체된다 |
| `ServerInstanceType` | `t4g.medium` | 부하 검증 뒤 올릴 때 `t4g.large`, `t4g.xlarge` |
| `DbInstanceClass` | `db.t4g.small` | 올릴 때 `db.t4g.medium` |
| `DbMaxStorageGb` | 500 | DB 자동 확장 상한. 요금은 늘어난 만큼만 낸다 |
| `DbMasterUsername` | `widyuadmin` | 관리자 계정 이름 |
| `BudgetMonthlyUsd` | 150 | 월 예산(달러) |
| `EnableDeploySsh` | `false` | 배포 접속 방식을 확정한 뒤 `true` |

`ServerSubnetId`, `ServerImageId`, `ServerKeyName`, `DbMasterUsername`, `DbSecondAvailabilityZone`, `DbPrivateSubnetCidrA`, `DbPrivateSubnetCidrB`는 만든 뒤 바꾸지 않는다. 바꾸면 CloudFormation이 자원을 새로 만들려고 한다. 스택을 갱신할 때는 이 표의 기본값이 아니라 스택에 들어 있는 기존 값을 그대로 쓴다.

입력값과 출력값의 설명은 영문으로 쓴다. 한글로 쓴 설명이 CloudFormation 콘솔에서 `??`로 깨져 보였다.

## 4. 선택과 버린 대안

| 항목 | 선택 | 버린 대안과 이유 |
| --- | --- | --- |
| 네트워크 | 기본 VPC를 입력값으로 받는다. 자원이 늘지 않는다 | 새 VPC: 인터넷 게이트웨이, 서브넷 2개, 라우팅까지 약 9개가 늘고, DB를 남기려면 VPC도 남겨야 한다. 서버 한 대와 DB 한 대는 보안 그룹으로 나눠진다 |
| 서버와 DB의 서브넷(#1348) | 서버는 퍼블릭 서브넷에 두고 DB만 프라이빗 서브넷에 둔다. 외부 공개를 켜고 보안 그룹까지 잘못 열어도 인터넷에서 DB로 가는 경로가 없다 | 둘 다 퍼블릭(이전 구성): 외부 공개 꺼짐과 보안 그룹만으로 막으므로 두 설정을 실수하면 드러난다. 둘 다 프라이빗: 요청을 받을 로드 밸런서와 서버가 밖으로 나갈 NAT가 필요해 고정 비용이 는다. DB는 VPC 안의 서버하고만 통신하므로 둘 다 필요 없다 |
| 기존 DB를 옮기는 방법(#1348) | 같은 서브넷 그룹의 서브넷 목록을 바꾸고 다중 AZ 장애 조치로 옮긴다(6.2절). 인스턴스와 엔드포인트가 그대로다 | 새 서브넷 그룹을 만들어 `Database`가 가리키게 하기: `DBSubnetGroupName` 변경은 CloudFormation에서 DB 교체다. 스냅샷 복원: 인스턴스와 엔드포인트가 바뀌고 복원하는 동안의 쓰기를 따로 맞춰야 한다 |
| DB 비밀번호 | 화면에 가려지는 입력값(`NoEcho`). 사용자가 Bitwarden에서 만들어 넣는다 | RDS가 Secrets Manager로 관리: 비밀값 하나에 월 0.40달러다. 비밀값의 원본이 Bitwarden과 둘로 나뉘고, 자동 교체가 켜져 있어 `.env`의 고정 값과 어긋난다 |
| 앱의 S3 접근 | 버킷 한정 IAM 사용자만 만든다. 액세스 키는 사용자가 콘솔에서 발급한다 | 서버 역할: 장기 키가 없어지지만 앱을 고쳐야 한다. `S3Config`가 `AWS_ACCESS_KEY`, `AWS_SECRET_KEY`로 `StaticCredentialsProvider`를 만들고 `validate-prod.py`도 두 값을 필수로 본다. 컨테이너가 역할 자격 증명을 받으려면 메타데이터 홉 제한도 1에서 2로 올려야 한다. 후속으로 둔다 |
| 스택을 지울 때 DB | 그대로 남긴다(`Retain`) | 스냅샷만 남기기(`Snapshot`): 자동 백업이 이어지지 않고 복원해야 다시 쓸 수 있다. 삭제 방지가 켜져 있으면 삭제가 실패한다 |
| AMI | ID를 직접 받는다 | 최신 AMI를 가리키는 SSM 매개변수: 새 AMI가 나온 뒤 스택을 갱신하면 ID가 바뀌고, `ImageId` 변경은 서버 교체다 |
| 고정 IP | 네트워크 인터페이스에 먼저 붙이고 서버를 켠다 | 서버에 직접 연결: 부팅 도중 IP가 바뀌어 첫 부팅 스크립트의 내려받기가 끊길 수 있다 |
| Compose | GitHub 릴리스 v5.8.1을 SHA-256으로 확인해 설치한다 | `dnf`: Amazon Linux 2023 저장소에 Compose 플러그인이 없다(컨테이너에서 확인) |
| RDS 마이너 버전 | 자동 업그레이드를 끈다. 검증한 8.4.13을 유지한다 | 켜기: 템플릿의 버전과 실제가 어긋난다. 끄는 대신 보안 패치를 직접 적용해야 한다(9절) |

## 5. 배포할 때만 22번 열기 (기본 꺼짐)

보안 그룹 규칙을 넣고 빼는 권한(`ec2:AuthorizeSecurityGroupIngress`)에는 포트를 제한하는 조건 키가 없다. 이 권한을 주면 배포 역할이 모든 포트를 열 수 있다.

그래서 22번 규칙은 템플릿이 고정으로 만들고, 허용할 IP는 관리형 접두사 목록(prefix list)에서 읽게 한다. 배포 역할은 이 목록 하나의 항목만 바꿀 수 있다. 목록이 비어 있으면 아무도 22번에 접속하지 못한다.

- 역할은 `repo:GB-able/WIDYU-server:environment:production`에서 온 요청만 받는다. 이 저장소는 GitHub의 기존 주체 형식을 쓴다(저장소 OIDC 설정에서 `use_immutable_subject: false`, 2026-12-26 확인). 저장소 이름을 바꾸거나 옮기면 형식이 바뀌므로 신뢰 조건을 고쳐야 한다.
- 워크플로는 `describe-managed-prefix-lists`로 현재 버전을 읽고, `modify-managed-prefix-list`로 러너 IP `/32`를 넣었다가 끝나면 뺀다. 실패해도 빼는 단계가 돌아야 한다.
- 남는 위험: 역할은 목록에 넓은 대역도 넣을 수 있다. 이때 열리는 것은 22번뿐이고 SSH 키가 있어야 접속된다.
- 계정에 같은 GitHub OIDC 공급자가 이미 있으면 갱신이 실패한다. 켜기 전에 IAM의 자격 증명 공급자 목록을 확인한다.

## 6. 만드는 절차

콘솔 리전을 서울(ap-northeast-2)로 맞춘다. 비밀값이 나오거나 들어가는 단계는 사용자가 직접 한다.

1. EC2 콘솔의 AMI 카탈로그에서 Amazon Linux 2023 표준 이미지의 64비트(Arm) AMI ID를 복사한다. 소유자가 Amazon인지 확인하고 minimal 이미지는 고르지 않는다. AMI ID는 화면에서 눈으로 옮기지 말고, 옮긴 ID로 이미지 상세 화면이 열리는지 확인한다.
2. EC2 키 페어를 만들고 개인 키를 보관한다. 키 페어를 스택 생성 화면을 연 뒤에 만들면 목록에 안 보이니 한 단계 갔다 돌아온다.
3. CloudFormation에서 새 스택을 만들고 템플릿을 올린다. 스택 이름은 버킷 이름의 앞부분이 되므로 `widyu-prod`처럼 소문자와 하이픈만 쓴다.
4. 입력값을 넣는다. 스택 실패 옵션은 「성공적으로 프로비저닝된 리소스 보존」을 고른다. 실패해도 만들어진 DB를 두고 고친 자원만 다시 시도할 수 있다.
5. IAM 자원 생성을 허용하고 만든다. 끝나면 스택의 종료 방지를 켠다.
6. 출력값을 옮긴다. `RdsEndpoint`는 `RDS_ENDPOINT`, `S3BucketName`은 `S3_BUCKET_NAME`, `S3BaseUrl`은 `S3_BASE_URL`, `ServerPublicIp`는 DNS와 GitHub `PROD_EC2_HOST`에 넣는다. `DB_NAME`은 `widyu`, `RDS_PORT`는 3306, `AWS_REGION`은 `ap-northeast-2`다.
7. IAM 콘솔에서 `AppS3UserName` 사용자의 액세스 키를 발급해 Bitwarden의 `AWS_ACCESS_KEY`, `AWS_SECRET_KEY`에 넣는다.
8. Session Manager로 서버에 들어가 앱용 DB 계정을 만들고 `RDS_USERNAME`, `RDS_PASSWORD`에 넣는다. Flyway가 테이블을 만들므로 이 DB의 전체 권한을 준다.

```sql
CREATE USER 'widyu_app'@'%' IDENTIFIED BY '<Bitwarden에서 만든 값>';
GRANT ALL PRIVILEGES ON widyu.* TO 'widyu_app'@'%';
```

첫 부팅 스크립트가 15분 안에 성공을 알리지 않으면 스택 생성이 실패한다. 원인은 서버의 `/var/log/cloud-init-output.log`에 남는다. 스크립트는 처음 한 번만 돈다. 템플릿의 스크립트를 고쳐도 이미 있는 서버에는 적용되지 않고 서버만 재시작된다.

### 6.1 실제 생성 결과 (2026-12-26)

- 콘솔이 템플릿을 받아들였고 자원 15개가 생성됐다. 배포 접속용 4개는 꺼 둔 상태다.
- 서버의 첫 부팅 스크립트가 성공 신호를 보냈다.
- 스택의 종료 방지를 켰다.
- `DbAvailabilityZone`은 서버와 같은 영역으로 넣었다. DB 관리자 계정 이름은 기본값 대신 다른 값을 썼다.
- 첫 제출은 사람이 AMI ID를 잘못 옮겨 입력값 검증에서 거절됐다. 이때 만들어진 자원은 0개였다. 실패한 스택의 업데이트로 값만 고쳐 이어 갔다. 1번의 확인 절차는 이 일 뒤에 넣었다.

이후 입력값과 출력값의 설명을 영문으로 바꿨다. `Resources` 절은 스택을 만든 템플릿과 같다. 고친 템플릿은 2026-12-27에 DB를 옮기면서 실제 스택에 적용했다(6.3절).

### 6.2 기존 스택의 DB를 프라이빗 서브넷으로 옮기기 (#1348)

2026-12-27에 `widyu-prod`에서 이 순서대로 실행했다(결과는 6.3절). 옮기기 전 DB는 서버와 같은 가용 영역 2a의 퍼블릭 서브넷에 있었다. 스택을 두 번 변경하고 그 사이에 RDS를 직접 옮긴다. 한 번에 바꾸지 않는 이유는 두 가지다. 프라이빗 서브넷이 먼저 있어야 DB를 옮길 수 있고, DB가 쓰고 있는 서브넷은 서브넷 그룹에서 뺄 수 없다(`SubnetAlreadyInUse`).

아래에서 「2a」는 `DbAvailabilityZone`, 「2c」는 `DbSecondAvailabilityZone`이다.

| 단계 | 할 일 | 끝난 뒤 DB 위치 | 결과(2026-12-27) |
| --- | --- | --- | --- |
| 1 | 수동 스냅샷을 만든다 | 퍼블릭 2a | 완료. 152초 |
| 2 | 스택 변경 1차. `DbUsePrivateSubnets=false`, `DbSecondAvailabilityZone`은 2c, 나머지는 기존 값 | 퍼블릭 2a | 완료. 20초 |
| 3 | 서브넷 그룹을 [지금 쓰는 퍼블릭 2a, 프라이빗 2c]로 바꾼다 | 퍼블릭 2a | 완료 |
| 4 | 다중 AZ를 켠다(대기 인스턴스가 프라이빗 2c에 생긴다). 장애 조치로 재부팅한다. 다중 AZ를 끈다 | 프라이빗 2c | 완료. 켜기 5분 41초, 끄기 약 4분 |
| 5 | 서브넷 그룹을 [프라이빗 2c, 프라이빗 2a]로 바꾼다 | 프라이빗 2c | 완료 |
| 6 | 다중 AZ를 켠다(대기 인스턴스가 프라이빗 2a에 생긴다). 장애 조치로 재부팅한다. 다중 AZ를 끈다 | 프라이빗 2a | 완료. 켜기 6분 43초, 끄기 약 3분 |
| 7 | 스택 변경 최종. `DbUsePrivateSubnets=true`, 나머지는 기존 값 | 프라이빗 2a | 완료. 즉시 끝남 |

3번과 5번의 서브넷 ID는 스택 출력 `DbPrivateSubnetIdA`(2a), `DbPrivateSubnetIdB`(2c)에서 읽는다.

```bash
DB=<DB 인스턴스 식별자>; GROUP=<DB 서브넷 그룹 이름>

# 1번
aws rds create-db-snapshot --db-instance-identifier "$DB" --db-snapshot-identifier <스냅샷 이름>
aws rds wait db-snapshot-available --db-snapshot-identifier <스냅샷 이름>

# 3번과 5번. 서브넷 두 개만 바꿔 넣는다
aws rds modify-db-subnet-group --db-subnet-group-name "$GROUP" --subnet-ids <서브넷 1> <서브넷 2>

# 4번과 6번. 한 줄이 끝나고 상태를 확인한 뒤 다음 줄로 간다
aws rds modify-db-instance --db-instance-identifier "$DB" --multi-az --apply-immediately
aws rds reboot-db-instance --db-instance-identifier "$DB" --force-failover
aws rds modify-db-instance --db-instance-identifier "$DB" --no-multi-az --apply-immediately

# 상태 확인
aws rds describe-db-instances --db-instance-identifier "$DB" \
  --query 'DBInstances[0].[DBInstanceStatus,MultiAZ,AvailabilityZone,SecondaryAvailabilityZone,PendingModifiedValues]'
```

- 변경 명령 직후에는 상태가 아직 `available`일 수 있다. 상태만 보지 말고 `MultiAZ` 값이 바뀌었고 `PendingModifiedValues`가 비었는지 함께 본다. 다중 AZ를 끄기 전에는 `AvailabilityZone`이 옮기려는 영역인지 확인한다. 옮기기 전에 끄면 DB가 원래 자리에 남는다.
- 다중 AZ를 켠 직후에는 `SecondaryAvailabilityZone`이 한동안 비어 있을 수 있다. 장애 조치 전에 EC2의 네트워크 인터페이스 목록에서 RDS 인터페이스의 사설 주소가 옮기려는 프라이빗 서브넷의 대역에 있는지 보고 대기 인스턴스의 위치를 확인한다.
- 장애 조치를 두 번 하므로 DB 연결도 두 번 끊긴다. 엔드포인트 주소는 같지만 가리키는 IP가 바뀐다. 장애 조치 뒤마다 앱이 DB에 다시 붙었는지 확인한다.
- 4번과 6번 사이에는 DB가 서버와 다른 가용 영역에 있어 지연과 전송 요금이 는다. 다중 AZ가 켜진 동안에는 대기 인스턴스 요금이 붙는다. 중간에 멈춰 두지 않는다.
- 2번과 7번 사이에는 스택의 다른 값을 바꾸지 않는다. 실제 서브넷 그룹이 스택의 기록과 다른 기간이다.
- 1차 변경 세트에서 추가는 5개(서브넷 2개, 라우팅 표, 연결 2개)이고 `DbSubnetGroup`과 `Database`는 나오지 않아야 한다. 버킷 버전 관리(#1321)를 아직 스택에 적용하지 않았다면 `Bucket` 수정도 함께 나온다.
- 최종 변경에서는 서브넷 목록이 실제 상태와 같아 RDS에 달라지는 것이 없어야 한다. 변경 세트는 이전 템플릿과 비교하므로 `DbSubnetGroup` 수정이 표시될 수 있다. 교체가 아니어야 하고 `Database` 교체도 없어야 한다.
- **기존 스택에 기본값 `true`를 먼저 넣지 않는다.** DB가 쓰는 서브넷을 서브넷 그룹에서 빼는 요청이 되어 RDS가 거절하고 스택 변경이 되돌려질 것이다(실제로 시험하지 않았다).

CloudFormation 문서의 「Update requires」로 확인한 교체 여부(2026-12-27)는 다음과 같다.

| 속성 | 바꾸면 | 이번 변경 |
| --- | --- | --- |
| `DBSubnetGroup.SubnetIds` | 중단 없음 | 바꾼다 |
| `DBSubnetGroup.DBSubnetGroupDescription` | 중단 없음 | 그대로 |
| `DBSubnetGroup.DBSubnetGroupName` | 교체 | 템플릿에 없고 넣지 않는다 |
| `DBInstance.DBSubnetGroupName` | 교체 | 그대로 |
| `DBInstance.AvailabilityZone`, `MultiAZ` | 일부 중단 | 그대로 |
| `Subnet`의 `VpcId`, `AvailabilityZone`, `CidrBlock` | 교체 | 새 자원. 만든 뒤 바꾸지 않는다 |
| `SubnetRouteTableAssociation`의 두 속성, `RouteTable.VpcId` | 교체 | 새 자원 |

### 6.3 실제 이전 결과 (2026-12-27)

6.2절의 순서대로 끝냈고 스택은 `UPDATE_COMPLETE`다. 단계별로 걸린 시간은 6.2절 표에 있다.

- **DB 상태**: 서버와 같은 가용 영역의 프라이빗 서브넷에 있다. 단일 AZ이고 외부 공개는 꺼져 있으며 공인 IP가 없다. 삭제 방지는 켜져 있다. 서브넷 그룹은 프라이빗 서브넷 2개이고, 두 서브넷의 경로는 VPC 내부뿐이다.
- **접속 주소**: 바뀌지 않았다. 환경 값과 Bitwarden은 고치지 않았다.
- **1차 변경 세트**: 추가 5건과 `Bucket`, `AppS3User` 수정이고 교체는 없었다. 버킷 버전 관리(#1321)가 이때 스택에 적용됐다.
- **최종 변경 세트**: `DbSubnetGroup` 수정 1건이고 교체는 없었다.
- **스냅샷**: 1번에서 만든 수동 스냅샷은 남겨 두었다.

중단 시간은 DB를 읽는 공개 API 하나를 1초 간격(제한 시간 4초)으로 2,513번 호출해 재고 운영 Nginx 로그와 대조했다.

| 구간 | 실패한 호출 | 앱에서 본 중단 |
| --- | --- | --- |
| 장애 조치 1차(4번) | 3건 | 약 15초 |
| 장애 조치 2차(6번) | 4건 | 약 17초 |
| 다중 AZ를 켜고 끄는 동안, 스택 변경 동안 | 없음 | 없음 |

5xx 응답은 약 3초 뒤에 나온 503이었다. 커넥션 풀이 연결을 기다리는 시간이 3초다. 앱은 재시작 없이 DB에 다시 붙었다.

확인하지 못한 것은 다음과 같다.

- 스택 드리프트 검사. 조회 전용 계정에 권한이 없다.
- 부하가 걸린 상태나 WebSocket 연결이 있을 때 장애 조치가 주는 영향.
- 다중 AZ로 옮기는 방식을 다룬 AWS 지식 센터 문서. 페이지가 열리지 않아 읽지 못했다.

## 7. 지우는 절차와 남는 것

스택을 지우기 전에 `AppS3User`의 액세스 키를 콘솔에서 지운다. 템플릿이 만들지 않은 키가 있으면 사용자 삭제가 실패한다.

| 스택을 지워도 남는 것 | 이유 | 요금 |
| --- | --- | --- |
| RDS와 자동 백업 | 자료 보존 | 계속 나온다 |
| DB의 보안 그룹, 서브넷 그룹, 파라미터 그룹 | DB가 쓰고 있어 지울 수 없다. 3306 규칙은 없어져 접속은 막힌다 | 없음 |
| DB 프라이빗 서브넷 2개, 라우팅 표, 연결 2개 | DB가 서브넷을 쓰고 있다. 연결이 없어지면 서브넷이 인터넷 경로가 있는 VPC 기본 라우팅 표를 쓰게 되므로 함께 남긴다 | 없음 |
| S3 버킷과 객체 | 자료 보존 | 계속 나온다 |
| 서버의 50GB 디스크 | Redis, 판정 서버 자료(`stage0_data`), 인증서, 로그가 들어 있다 | 계속 나온다 |

서버와 고정 IP는 없어진다. 고정 IP는 다시 받을 수 없으므로 DNS를 바꿔야 한다. 남은 자원까지 지우려면 자료를 옮긴 뒤 RDS 삭제 방지를 끄고 콘솔에서 하나씩 지운다. 같은 템플릿으로 다시 만들면 빈 DB와 새 버킷이 생기며 남은 자원에 자동으로 연결되지 않는다. 같은 VPC에 다시 만들 때는 남은 서브넷과 대역이 겹치지 않게 `DbPrivateSubnetCidrA`, `DbPrivateSubnetCidrB`에 다른 값을 넣는다.

스택 생성이 실패해 되돌릴 때도 `Retain` 자원은 남을 수 있다. 실패한 뒤에는 RDS와 S3 목록을 확인한다.

## 8. 예상 월 비용 (730시간, 부가세 10% 별도)

| 항목 | 단가 | 월 |
| --- | --- | --- |
| EC2 `t4g.medium` | 0.0416달러/시간 | 30.4달러 |
| RDS `db.t4g.small` | 0.051달러/시간 | 37.2달러 |
| 서버 디스크 gp3 50GB | 0.0912달러/GB | 4.6달러 |
| 공인 IPv4 1개 | 0.005달러/시간 | 3.7달러 |
| RDS 저장 공간 20GB | 약 0.13달러/GB(**미확인, 가정**) | 약 2.6달러 |
| **고정 합계** | | **약 79달러** |

단가는 2026-12-23~24에 조회한 서울 리전 값이고 이번에 다시 조회하지 않았다. S3 요청과 보관, 인터넷 전송, DB 증가분은 사용량에 따라 더해진다. t4g는 평균 CPU가 기준선을 넘으면 추가 요금(vCPU 시간당 0.04달러)이 붙는다. IAM, 보안 그룹, 서브넷, 라우팅 표, 접두사 목록, 메일만 보내는 예산은 고정 요금이 없다.

## 9. 실패와 운영 시 주의

- **RDS 보안 패치는 자동으로 적용되지 않는다.** RDS 콘솔의 대기 중인 유지 관리 작업을 확인해 적용한다. 버전을 올리면 템플릿의 `EngineVersion`도 같이 고친다. 8.4.13의 RDS 표준 지원 종료일은 2027-11-17이다.
- DB 저장 공간은 늘어나면 줄일 수 없다. 자동 확장 뒤 템플릿의 `AllocatedStorage`(20)를 고치지 않는다.
- 버킷 버전 관리를 켠다(#1321, 처음 만든 스택에는 없었고 2026-12-27에 적용했다). 앱이 지우거나 덮어쓴 객체는 옛 버전으로 남아 되찾을 수 있다. 실증 기간에는 자료를 지우지 않으므로 옛 버전 만료 규칙은 넣지 않는다. 그 대신 탈퇴 회원의 자료도 삭제 뒤에 옛 버전으로 남고, 보관 요금은 모든 버전에 붙는다. 앱의 삭제는 삭제 표시만 남기므로, 보존 기간 삭제(`RetentionPurgeService`)를 dry-run에서 실제 삭제로 바꾸기 전에 옛 버전까지 지우도록 고쳐야 한다. 지금 코드는 원문이 남은 채 목록 행을 지운다. 연구 철회 때 원문을 지우는 방법은 [철회 절차](../operations/study-withdrawal-procedure.md) 4절에 있다.
- 스택을 갱신할 때는 변경 세트에서 `Server`, `Database`, `Bucket`의 교체(Replacement)가 `True`가 아닌지 먼저 본다.

## 10. 인수조건 (Acceptance Criteria)

- [x] 1. `cfn-lint` 1.64.0이 서울 리전 기준으로 오류와 경고 없이 끝난다. `NoEcho` 대신 동적 참조를 권하는 W1011은 4절의 선택이라 DB 자원에서만 껐다.
- [x] 2. DB와 버킷, DB가 쓰는 그룹 3개의 `DeletionPolicy`와 `UpdateReplacePolicy`가 `Retain`이다. 버킷에 `Expiration`이 없다. 액세스 키 자원이 없고 출력에 비밀번호가 없다.
- [x] 3. 첫 부팅 스크립트를 `amazonlinux:2023` arm64 컨테이너에서 실행하면 Docker 25.0.18과 Compose v5.8.1이 설치되고, `ec2-user`가 `docker compose up --wait`를 실행할 수 있고, 배포 경로의 소유자가 `ec2-user`다. `systemctl`, `swapon`, `cfn-signal`은 대역으로 바꿨다.
- [x] 4. Compose 체크섬이 다르면 스크립트가 멈추고 실패 신호(`-e 1`)를 보낸다.
- [x] 5. `scripts/docker`의 배포 스크립트 테스트 25건이 Compose v5.8.1에서 통과한다.
- [x] 6. 실제 스택이 만들어진다. 2026-12-26에 자원 15개가 생성됐고 첫 부팅 스크립트가 성공 신호를 보냈다(6.1절).
- [ ] 7. 서버에서 스왑 2GB와 Docker, Session Manager 접속, DB의 TLS 접속, 앱 사용자의 S3 접근을 확인한다. **미확인.** 성공 신호는 스크립트가 끝까지 돌았다는 뜻이고, 서버 안에서 직접 본 것은 아니다.
- [ ] 8. `EnableDeploySsh=true`에서 GitHub Actions가 22번을 열고 닫는다. **미실행. 워크플로 구현이 필요하다.**
- [x] 9. `DbUsePrivateSubnets=false`이면 `DbSubnetGroup.SubnetIds`가 이전과 같은 `DbSubnetIds`이고, `true`이면 새 프라이빗 서브넷 2개다. 기본값은 `true`다. `Database` 정의는 #1348 이전과 글자 단위로 같다. YAML을 읽어 조건을 계산하는 방식으로 확인했다.
- [x] 10. 새 자원 5개의 `DeletionPolicy`와 `UpdateReplacePolicy`가 `Retain`이고, 템플릿에 라우팅 표의 경로(`AWS::EC2::Route`)가 없다.
- [x] 11. #1348로 고친 템플릿이 1번의 `cfn-lint` 검사를 통과한다. 2026-12-27에 1.64.0으로 확인했다.
- [x] 12. 6.2절의 이전을 마치면 DB가 2a의 프라이빗 서브넷에 있고 엔드포인트가 그대로이며, 앱이 DB에 접속한다. 두 번의 변경 세트에 `Server`, `Database`, `Bucket`의 교체가 없다. 2026-12-27에 `widyu-prod`에서 확인했다(6.3절).

1번과 11번은 다음으로 확인한다.

```bash
python3 -m venv /tmp/cfn && /tmp/cfn/bin/pip install cfn-lint==1.64.0
/tmp/cfn/bin/cfn-lint -r ap-northeast-2 -t infra/aws/production.yml
```

## 11. 미결정 사항 (Open Questions)

- [x] 1. **앨범과 프로필 사진을 운영에서 어떻게 보여 줄지.** 결정(사용자, 2026-12-26): 서버가 서명 주소로 내려준다. 버킷은 전부 비공개로 둔다. 구현은 #1312, 설계는 LLD-0232다. 두 앱은 `profile/`, `albums/`를 서명 없는 공개 주소로 열어 왔으므로([LLD-0194](LLD-0194-s3-private-prefixes-signed-read-url.md)), #1312가 운영에 배포되기 전에는 두 경로의 사진과 영상이 403이다. 버린 대안: 개발 서버처럼 두 경로만 공개 읽기로 연다.
- [ ] 2. **배포 접속 방식.** 제안: 5절의 방식. 확정하면 `EnableDeploySsh`를 켜고 워크플로를 고친다.
- [ ] 3. **`albums/staging/` 정리.** 운영 배포 문서와 LLD-0021은 이 경로의 7일 만료를 요구한다. 실증 기간에 자료를 지우지 않는다는 방침에 따라 넣지 않았다. 완료하지 않은 업로드의 임시 파일이 쌓인다. 제안: 실증이 끝난 뒤 넣는다.
- [ ] 4. **DB 자동 확장 상한 500GB와 월 예산 150달러.** 둘 다 입력값이다. 상한은 실증 기간과 워치 수에 맞춰 정한다. 예산은 고정 79달러에 워치 10명의 S3 요청 최대 추정 62달러를 더해 올림한 값이다.
- [ ] 5. **옛 버전 삭제 시점.** 실증이 끝난 뒤 탈퇴 회원의 자료를 포함한 옛 버전을 언제 지울지 정한다.

## 12. 참고

- [RDS for MySQL 버전](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/MySQL.Concepts.VersionMgmt.html), [TLS 강제](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/mysql-ssl-connections.require-ssl.html), [저장 공간 자동 확장](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PIOPS.Autoscaling.html)
- [AWS::EC2::Instance](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html), [AWS::RDS::DBInstance](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-dbinstance.html), [AWS::IAM::OIDCProvider](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-oidcprovider.html), [DeletionPolicy](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-attribute-deletionpolicy.html), [스택 실패 옵션](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html)
- [AWS::RDS::DBSubnetGroup](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-dbsubnetgroup.html), [AWS::EC2::Subnet](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-subnet.html), [ModifyDBSubnetGroup](https://docs.aws.amazon.com/AmazonRDS/latest/APIReference/API_ModifyDBSubnetGroup.html), [VPC 안의 DB 인스턴스](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_VPC.WorkingWithRDSInstanceinaVPC.html)
- [Amazon Linux 2023 AMI](https://docs.aws.amazon.com/linux/al2023/ug/ec2.html), [표준 AMI의 패키지](https://docs.aws.amazon.com/linux/al2023/ug/amzn2-al2023-ami.html)
- [관리형 접두사 목록](https://docs.aws.amazon.com/vpc/latest/userguide/managed-prefix-lists.html), [EC2 권한과 조건 키](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html), [GitHub OIDC](https://docs.github.com/en/actions/reference/security/oidc)
- [Secrets Manager 요금](https://aws.amazon.com/secrets-manager/pricing/), [Budgets 요금](https://aws.amazon.com/aws-cost-management/aws-budgets/pricing/), [EC2 요금](https://aws.amazon.com/ec2/pricing/on-demand/)
