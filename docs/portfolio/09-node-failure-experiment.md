# 09. 워커 노드 장애 시 서비스 중단 — 실험과 개선

> 이슈 #55. 노드 이름: **master**, **worker-1**, **worker-2** (kubeadm 클러스터, master 1 + worker 2).
> 순서: 실험(개선 전) → 개선(앱, Helm, ingress-nginx) → 실험(개선 후). 개선 후 결과는 **7절**.
> "추정"이라고 쓴 것은 확인하지 못한 원인 후보다.

## 1. 개선 전 실험

### 1.1 조건

| 항목 | 값 |
|---|---|
| 배치 | 백엔드 Pod 2개: worker-1·master / ingress-nginx 컨트롤러 1개: worker-2 / Redis 1개: worker-2 |
| 부하 | master 에서 단일 클라이언트가 NodePort(32080)로 목록·상세 조회를 순차 반복, 각각 초당 약 2건(합계 약 4 RPS), 3s 타임아웃 |
| 장애 | 16:13:25 worker-2 EC2 중지 |

### 1.2 타임라인 (중지 명령 기준)

| 경과 | 사건 |
|---|---|
| +0s | worker-2 중지 명령 (16:13:25) |
| +8s | 전체 요청 실패 시작 |
| +61s | worker-2 `NotReady` |
| +361s | (NotReady 후 정확히 300s) ingress·Redis `Terminating`, worker-1 에 재생성 |
| +363s | Redis `Running` |
| +387s | ingress `Ready` |
| +404s | 목록 조회 복구 (중단 396s) |
| +433s | 상세 조회 복구 (중단 425s) |

### 1.3 중단 시간 분해 (목록 기준 396s)

| 구간 | 시간 | 비율 |
|---|---|---|
| 감지 (실패 시작 → NotReady) | 53s | 13% |
| 축출 대기 (기본 toleration 300s) | 300s | 76% |
| 재배치·기동 (축출 → ingress Ready) | 26s | 7% |
| 라우팅 반영 (ingress Ready → 목록 복구) | 17s | 4% |

추가로 상세 조회는 목록보다 **29s** 늦게 복구됐다. 이 구간의 실패는 전부 3s 무응답이었다.

### 1.4 조회수

성공한 상세 조회 923건, DB 반영 916건 → **7건 유실**.

추정: Redis 에 볼륨이 없어 새 Pod 는 빈 상태로 뜬다. 스케줄러(10s 주기)가 아직 DB 로 옮기지 않은 `view:buffer` 가 옛 Pod 와 함께 사라졌고, 상세 조회가 초당 약 2건이므로 10s 분(약 20건) 안에 들어온다. **이번 개선은 이 유실을 없애지 않는다.**

### 1.5 별도 관찰

worker-1 을 껐다 다시 켰을 때, 복귀 직후 약 1분간 목록·상세 요청이 약 60건씩 무응답으로 실패했다. 실험 후 현재는 ingress·Redis 가 worker-1 에 몰려 있다(각 1개).

## 2. 원인 분석

### 2.1 ingress-nginx 설치 방식

저장소에는 설치 정의가 없다. `helm/mondcomunity_chart/templates/ingress.yaml` 의 `ingressClassName: nginx` 참조뿐이고, `helm/argocd/` 에도 ingress-nginx Application 이 없다. → **수동 설치(저장소 밖)**. Helm 인지 매니페스트인지는 5.1 의 명령으로 확인한다.

### 2.2 Redis 연결 설정 (개선 전, Spring Boot 4.0.6 / Spring Data Redis 4.0.5 / Lettuce 6.8.2)

| 항목 | 조회수 버퍼 연결 (`RedisConfig`) | 캐시 연결 (`CacheConfig`) |
|---|---|---|
| 명령 타임아웃 | 60s (기본값) | 300ms |
| 연결 타임아웃 | 10s (기본값) | 300ms |
| TCP keepalive | 끔 (기본값) | 끔 |
| TCP_USER_TIMEOUT | 끔 (기본값) | 끔 |
| 끊긴 동안의 명령 | 큐에 쌓음 (기본값) | 즉시 실패 |
| 타임아웃된 명령 만료(`TimeoutOptions`) | 끔 (기본값) | 끔 |
| 재연결 백오프 | 지수, 최대 30s (기본값) | 같음 |

`application.yml` 에는 `spring.data.redis.host/port` 만 있었다.

### 2.3 Redis 예외의 전파 (개선 전)

- 캐시(`RedisCache`)는 예외를 잡고 DB 로 넘어간다.
- 조회수 버퍼는 잡지 않았다. `PostService` 의 `viewCountBuffer.get`(목록·상세·검색)과 `PostViewEventListener` → `increment`(동기 `@EventListener`)의 예외가 그대로 요청 실패가 된다.
- 실패한 요청의 응답은 500 이 아니라 **401** 이었다(장애 테스트에서 확인). `JwtAuthenticationFilter` 가 `filterChain.doFilter` 안에서 난 예외까지 잡아 "unauthorized" 로 바꾸기 때문이다. 이번에는 고치지 않았다(7절).
- 목록은 글마다 `HGET` 을 따로 호출했다(10건이면 10번).

### 2.4 "상세 29s 추가 지연" 원인 후보

| 후보 | 근거 | 판단 |
|---|---|---|
| 죽은 Redis 로의 조회수 연결을 계속 사용 | FIN/RST 가 오지 않고 keepalive·TCP_USER_TIMEOUT 이 꺼져 있어, 명령이 최대 60s 대기 → 클라이언트에는 3s 무응답. 재현 테스트에서 이 설정은 새 Redis 가 뜬 뒤 60s 안에 복귀하지 못했다(4.2) | 추정 (유력) |
| 재연결 백오프(최대 30s) | 연결이 끊긴 것으로 판정된 뒤에도 다음 시도까지 최대 30s. 29s 와 크기가 맞는다 | 추정 |
| **설명되지 않는 점** | 목록도 같은 연결로 `HGET` 을 호출하므로 코드만 보면 목록도 같이 실패해야 한다. 재현 테스트(일시정지)에서도 목록·상세가 똑같이 약 61s 걸렸다 | 비대칭은 재현하지 못함 |
| Pod 별 복구 시점 차이 + 요청이 번갈아 분배 | 한 Pod 만 연결이 복구됐고 목록·상세가 서로 다른 Pod 로 갔다면 비대칭이 가능 | 추정 (약함). 개선 후 실험에서 ingress 로그의 upstream 주소와 백엔드 로그로 확인 |

### 2.5 "복귀 직후 약 1분 실패" 원인 후보

| 후보 | 설명 | 확인 방법 |
|---|---|---|
| 재부팅 뒤 Redis Pod 의 IP 가 바뀌고 백엔드는 옛 연결을 계속 사용 | 위 2.4 와 같은 구조. 명령 타임아웃 60s 와 크기가 맞는다 (추정) | 복귀 전후 Redis Pod IP, 백엔드 로그의 Redis 타임아웃 |
| ingress 컨트롤러 재기동 지연 | 컨트롤러가 1개라 Ready 전에는 전부 실패 (추정) | `watch_cluster.py` 의 Pod Ready 시각 |
| 노드 네트워크(CNI, kube-proxy) 재구성 | 노드가 Ready 가 된 직후 Service 규칙이 아직 맞지 않을 수 있음 (추정) | 노드의 CNI·kube-proxy Pod 로그 |
| 짧은 재부팅이라 NotReady 판정 전에 복귀 | 엔드포인트가 빠지지 않아 준비 안 된 대상에도 요청이 감 (추정) | `endpointslices` 변화 시각 |

당시 worker-1 에 어떤 Pod 가 있었는지 기록이 없어 하나로 좁히지 못한다.

## 3. 개선 항목

| 개선 | 내용 | 줄이려는 구간 |
|---|---|---|
| ingress-nginx 2개 + anti-affinity | 노드 하나가 죽어도 다른 컨트롤러가 처리 | 전면 중단(396s) → 감지 구간의 부분 실패로 |
| PDB (ingress, 백엔드) | `minAvailable: 1`. drain 같은 자발적 중단에만 적용 | 노드 전원 장애 시간은 줄이지 않음 |
| tolerationSeconds 30 (ingress, 백엔드, Redis) | 300s → 30s | 축출 대기 300s → 30s |
| topologySpread (백엔드) | 두 Pod 가 한 노드에 몰리지 않게 | 한 노드 장애에 백엔드가 전부 죽는 경우 방지 |
| 조회수 Redis 예외 처리 | 조회는 성공, 실패 횟수만 기록 | Redis 가 없는 동안의 상세·목록 실패 |
| 명령 타임아웃 500ms, 목록 `HMGET` 1회 | 대기 상한 | 상세 추가 지연, 3s 무응답 |
| keepalive, TCP_USER_TIMEOUT 5s, 재연결 간격 최대 2s | 죽은 연결 감지·재연결 | 상세 추가 지연, 복귀 직후 실패 |
| (개선 없음) 감지 53s | kube-controller-manager 의 `--node-monitor-grace-period` 는 건드리지 않음 | — |
| (개선 없음) 조회수 유실 | Redis 단일 인스턴스, 볼륨 없음 | — |

**개선 후에도 남을 것으로 예상한 실패 (실험 결과는 7절):** NotReady 판정 전 약 50~60s 동안은 죽은 노드의 ingress·백엔드 Pod 가 엔드포인트에 남아, 일부 요청이 그쪽으로 가서 3s 를 넘길 수 있다. Redis 는 1개라 재배치될 때까지 캐시와 조회수 버퍼가 없다(조회 자체는 성공해야 한다).

### 3.1 앱 설정값의 근거

| 설정 (`app.redis.*`) | 값 | 근거 |
|---|---|---|
| `command-timeout` | 500ms | Redis 는 클러스터 안에 있고 조회수 명령(`HGET`·`HMGET`·`HINCRBY`)은 작다. 순간 지연(AOF 쓰기, CPU 제한 250m)에 여유를 두면서, 최악의 상세 조회가 측정 타임아웃 3s 안에 들어오게 했다. 캐시 300ms × 3 + 조회수 500ms × 2 = 1.9s |
| `connect-timeout` | 500ms | 클러스터 내부 TCP 연결 |
| `keep-alive-idle / interval / count` | 5s / 1s / 3 | 유휴 연결에서 약 8s 안에 감지 |
| `tcp-user-timeout` | 5s | 명령을 보내는 중인 연결은 keepalive 로 감지되지 않는다. 네이티브 epoll 이 필요해 `netty-transport-native-epoll`(x86_64, aarch64)을 추가했다. 이에 따라 Linux 에서는 Lettuce 가 epoll 전송을 쓴다 |
| `reconnect-max-delay` | 2s | 기본 30s. 단일 Redis 라 2s 간격 재시도의 부담은 작다 |
| `TimeoutOptions.enabled()` | — | 타임아웃된 명령이 재연결 뒤 다시 전송돼 조회수가 뒤늦게 오르는 것을 방지 |
| 끊긴 동안 즉시 실패 | — | 조회수 연결도 캐시 연결과 같게 |

"타임아웃이 나면 재연결" 옵션은 Lettuce 6.8.2 의 `ClientOptions` 에 없어 넣지 않았고, TCP_USER_TIMEOUT 으로 대신한다. TCP_USER_TIMEOUT 은 상대 커널이 ACK 를 보내지 않을 때만 동작한다. Redis 프로세스만 멈춘 경우(일시정지)는 연결을 유지한 채 명령 타임아웃으로 버틴다.

**한계**
- 타임아웃이 난 `increment` 는 서버에 반영됐을 수도 있지만 실패로 센다. 실패한 증가분은 다시 보내지 않는다.
- 타임아웃이 짧아져 스케줄러의 `drainAll` 도 500ms 를 넘기면 실패한다. 이름을 바꾼 뒤(`RENAMENX`) 읽기가 실패하면 `view:buffer:processing:*` 키가 남고 자동으로 반영되지 않는다.
- Redis 응답을 기다리는 동안 상세 조회는 DB 커넥션을 잡고 있다(읽기 트랜잭션 안에서 호출).

**시작 로그:** 애플리케이션이 뜰 때 `Redis transport: epollAvailable=… tcpUserTimeout=APPLIED(5000ms)|NOT_APPLIED|UNKNOWN …` 를 INFO 한 줄로 남긴다. 값은 설정이 아니라 Redis 소켓에서 읽은 것이다.

**메트릭:** `app.viewcount.redis.errors{operation=get|get_all|increment}` (Prometheus: `app_viewcount_redis_errors_total`).

### 3.2 Helm: 분산, PDB, toleration

- `whenUnsatisfiable: ScheduleAnyway` 를 골랐다. `DoNotSchedule` 은 죽은 노드도 분산 계산에 들어갈 수 있어(`nodeTaintsPolicy` 기본값 `Ignore`), 장애 때 대체 Pod 가 `Pending` 에 머물 수 있다. 롤링 업데이트(maxSurge 1, maxUnavailable 0)도 어느 노드에 자원이 없으면 막힌다. 대신 분산이 **보장되지는 않으므로** 배포 후 `kubectl get pod -o wide` 로 확인한다.
- `matchLabelKeys: [pod-template-hash]`: 롤아웃 중 옛 Pod 를 빼고 새 Pod 끼리 분산을 계산한다 (Kubernetes 1.27 이상에서 기본 활성).
- PDB `minAvailable: 1`: 노드 drain 때 백엔드가 모두 내려가는 것을 막는다.
- tolerationSeconds 30 (`values.yaml` 의 `nodeFailure.tolerationSeconds`): 대가로, 30s 를 넘는 일시적인 노드 통신 장애에도 Pod 가 옮겨진다. Redis 는 옮겨지면 캐시와 미반영 조회수를 잃는다(300s 일 때도 같지만 더 쉽게 발생).

### 3.3 master 에 앱 Pod 가 스케줄되는 현재 상태 (변경하지 않음)

| 장점 | 단점 |
|---|---|
| 스케줄 가능한 노드가 3대라, 워커 하나가 죽어도 2대에 분산 배치할 수 있다 | 앱의 CPU·메모리 사용이 apiserver·etcd 에 영향을 줄 수 있다. 컨트롤 플레인이 흔들리면 장애 감지와 재배치 자체가 늦어진다 |
| 추가 비용 없이 용량이 늘어난다 | master 장애 때 앱과 컨트롤 플레인을 동시에 잃는다 |
| | 외부 요청을 받는 앱이 컨트롤 플레인 노드에서 돌아 침해 시 영향 범위가 크다 |

master 는 1대이고 측정 진입점(NodePort)이기도 해서 **master 장애는 이번 범위가 아니다.**

## 4. 로컬 테스트 결과

`./gradlew faultTest` (`@Tag("fault")`, Testcontainers, 로컬 Docker 29.5.3 / macOS). 기본 `./gradlew test` 와 CI 에서는 제외했다.

### 4.1 상세·목록 조회 (HTTP, `RedisFaultTest`)

| 상황 | 요청 | 수정 전 | 수정 후 |
|---|---|---|---|
| Redis 일시정지 | 상세 1회 | 401, 60,944ms | 200, 1,937ms |
| | 상세 2회 | 401, 60,948ms | 200, 1,948ms |
| | 목록 10건 | 401, 60,640ms | 200, 1,139ms |
| Redis 중지 | 상세 | 401, 20ms | 200, 21ms |
| | 목록 10건 | 401, 13ms | 200, 11ms |

HTTP 표의 수정 전 값은 1회 측정, 수정 후 값은 첫 실행 기준이다(마지막 실행: 상세 1,954·1,948ms, 목록 1,138ms, 중지 시 20·14ms). 수정 전에는 `app.viewcount.redis.errors` 메트릭이 없었고, 수정 후 일시정지에서 5건, 중지에서 3건이 기록됐다. 기본 테스트(`./gradlew test`)는 75건 중 실패 0, 건너뜀 8.

### 4.2 Redis 가 새 주소로 바뀐 뒤 복귀 (`RedisReconnectTest`)

클라이언트를 운영 실행 이미지(`eclipse-temurin:26-jre-alpine`, aarch64) 컨테이너에서 돌리고, 옛 Redis 를 없앤 지 90s 뒤 다른 IP 의 새 Redis 를 띄웠다. 값은 새 Redis 에서 첫 응답을 받기까지의 시간이다.

| 상황 | 설정 | 1회 | 2회 | 3회 |
|---|---|---|---|---|
| FIN/RST 없이 사라짐 | 수정 전 조회수 연결 | 60s 안에 복귀 못 함 | 못 함 | 못 함 |
| | 수정 전 캐시 연결 | 60s 안에 복귀 못 함 | 못 함 | 못 함 |
| | 수정 후 | 1,525ms | 1,559ms | 1,392ms |
| 정상 중지(연결 닫힘) | 수정 전 조회수 연결 | 4,209ms | 11,420ms | 10,340ms |
| | 수정 전 캐시 연결 | 8,667ms | 8,552ms | 8,562ms |
| | 수정 후 | 730ms | 874ms | 1,099ms |

- 운영은 ClusterIP + conntrack 을 거치지만 테스트는 IP 를 바꿔 직접 연결한다. 절대값이 아니라 설정 간 비교로 본다.
- "수정 전" 설정은 수정 전 코드와 같은 `ClientOptions` 를 프로브에 재현한 것이다.
- 재연결 측정은 aarch64 에서 했다. x86_64(운영)는 bootJar 를 로컬 `linux/amd64` alpine 컨테이너(에뮬레이션)에서 띄워 시작 로그 `epollAvailable=true tcpUserTimeout=APPLIED(5000ms) channel=EpollSocketChannel` 를 확인했다.
- 정상 중지의 수정 전 값은 재연결 백오프의 어느 시점에 새 Redis 가 떴는지에 따라 크게 달라진다.

## 5. 적용 절차 (사용자가 실행)

### 5.1 ingress-nginx 설치 방식 확인 (master)

```bash
helm list -A | grep -i ingress                       # 결과가 있으면 Helm 설치
kubectl get ns ingress-nginx
kubectl -n ingress-nginx get deploy,ds,svc,pdb -o wide
kubectl -n ingress-nginx get deploy ingress-nginx-controller -o yaml > ingress-controller-backup.yaml   # 원복용 현재 매니페스트
kubectl -n ingress-nginx get deploy ingress-nginx-controller -o jsonpath='{.spec.template.spec.tolerations}{"\n"}{.spec.template.spec.affinity}{"\n"}{.spec.template.spec.containers[0].image}{"\n"}'
kubectl -n ingress-nginx exec deploy/ingress-nginx-controller -- /nginx-ingress-controller --version
kubectl -n ingress-nginx get deploy ingress-nginx-controller --show-labels
kubectl -n ingress-nginx get svc ingress-nginx-controller -o jsonpath='{.spec.type} {.spec.externalTrafficPolicy}{"\n"}'
```

아래 파일은 이름 `ingress-nginx` / `ingress-nginx-controller`, 라벨 `app.kubernetes.io/name=ingress-nginx`, `component=controller`, 종류 Deployment 를 가정한다. 다르면 파일을 맞춘 뒤 적용한다. 기존 tolerations·affinity 가 있으면 patch 가 덮어쓰므로 먼저 합친다.

### 5.2 ingress-nginx 이중화

**매니페스트 설치인 경우**

```bash
# 적용
kubectl -n ingress-nginx patch deployment ingress-nginx-controller --patch-file helm/ingress-nginx/controller-ha-patch.yaml --dry-run=server
kubectl -n ingress-nginx patch deployment ingress-nginx-controller --patch-file helm/ingress-nginx/controller-ha-patch.yaml
kubectl apply -f helm/ingress-nginx/controller-pdb.yaml
# 확인
kubectl -n ingress-nginx rollout status deployment/ingress-nginx-controller
kubectl -n ingress-nginx get pod -o wide -l app.kubernetes.io/component=controller   # 2개, 서로 다른 노드
kubectl -n ingress-nginx get pdb
# 원복
kubectl delete -f helm/ingress-nginx/controller-pdb.yaml
kubectl -n ingress-nginx rollout undo deployment/ingress-nginx-controller
kubectl -n ingress-nginx scale deployment/ingress-nginx-controller --replicas=1
```

`rollout undo` 는 Pod 템플릿만 되돌린다. replicas 는 위의 `scale` 로, strategy 는 `ingress-controller-backup.yaml` 의 값으로 `kubectl edit` 해서 되돌린다.

**Helm 설치인 경우** (`<릴리스>`, `<버전>` 은 `helm list -n ingress-nginx` 로 확인. 저장소 별칭 `ingress-nginx` 가 없으면 `helm repo add ingress-nginx https://kubernetes.github.io/ingress-nginx`)

```bash
helm -n ingress-nginx get values <릴리스> > ingress-values-backup.yaml
helm -n ingress-nginx history <릴리스>                  # 현재 REVISION 기록
helm upgrade <릴리스> ingress-nginx/ingress-nginx -n ingress-nginx --version <버전> --reuse-values -f helm/ingress-nginx/values-ha.yaml --dry-run
helm upgrade <릴리스> ingress-nginx/ingress-nginx -n ingress-nginx --version <버전> --reuse-values -f helm/ingress-nginx/values-ha.yaml
# 확인: 위와 같음.  원복:
helm -n ingress-nginx rollback <릴리스> <이전 REVISION>
```

anti-affinity 는 `required` 이다. 노드가 3대라 2개를 나눠 둘 수 있고, 하나가 죽어도 남은 두 노드 중 컨트롤러가 없는 곳에 대체 Pod 가 뜬다. 롤아웃은 `maxSurge: 0, maxUnavailable: 1` 이라 교체 중에는 1개로 처리한다.

**후속 과제(제안):** ingress-nginx 를 `helm/argocd/` 의 Argo CD Application(차트 버전 고정 + values)으로 편입해 Git 으로 관리한다. 기존 수동 설치와 리소스 소유가 겹치므로 별도 작업으로 계획한다.

### 5.3 앱·Helm 차트 적용

Argo CD 는 `main` 을 자동 동기화한다. 브랜치를 push 하고 PR 을 병합하면 CI 가 이미지를 만들고 태그를 갱신한다. **Redis Pod 도 toleration 변경으로 한 번 재시작된다**(캐시와 아직 DB 에 옮기지 않은 조회수 최대 약 10s 분이 사라진다). 병합 전에 5.4 의 ECR 토큰을 갱신한다.

```bash
# 확인
kubectl -n argocd get application mondcommunity-backend
kubectl get deploy,pdb
kubectl get pod -o wide -l app=mondcommunity
kubectl get pod -l app=mondcommunity -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.tolerations}{"\n"}{end}'
kubectl logs -l tier=backend --tail=-1 --prefix | grep 'Redis transport:'
# 기대: epollAvailable=true tcpUserTimeout=APPLIED(5000ms) channel=EpollSocketChannel redis=reachable
```

원복: 병합 커밋을 `git revert -m 1 <병합 커밋>` 으로 되돌려 push 한다 (Argo CD 의 selfHeal 때문에 `kubectl` 로 되돌리면 다시 덮어쓴다).

## 6. 개선 후 실험 절차 (사용자가 실행)

### 6.1 사전 확인

```bash
# ECR 토큰 갱신 (12시간 만료. 이미지가 없는 노드에서 대체 Pod 가 뜨려면 필요)
kubectl create secret docker-registry ecr-secret -n default \
  --docker-server=028210901650.dkr.ecr.ap-northeast-2.amazonaws.com \
  --docker-username=AWS \
  --docker-password="$(aws ecr get-login-password --region ap-northeast-2)" \
  --dry-run=client -o yaml | kubectl apply -f -

kubectl get nodes                                      # 3대 모두 Ready
kubectl get pod -A -o wide                             # 배치 기록
kubectl get pod -A -o wide | grep -E 'ingress-nginx-controller|redis|backend|coredns'
kubectl get pdb -A
```

- ingress 컨트롤러 2개와 백엔드 2개가 각각 서로 다른 노드에 있어야 한다.
- CoreDNS 가 중지할 워커에만 몰려 있으면 DNS 장애가 섞인다. 기록해 두거나 `kubectl -n kube-system rollout restart deploy coredns` 로 다시 분산시킨다.
- 중지 대상: **실험 시점에 ingress 컨트롤러가 있는 워커.** 둘 다 워커에 있으면 Redis 가 같이 있는 쪽을 고른다(개선 전과 같은 조건). 어느 워커에도 Redis 가 없으면, 다른 노드를 잠시 `cordon` 하고 Redis Pod 를 삭제해 옮긴 뒤 `uncordon` 한다.
- master 는 중지하지 않는다.

### 6.2 실험용 게시글과 측정 시작 (master)

`scripts/node-failure/` 를 master 에 복사한다(Python 3 만 필요). 실험용 계정으로 **새 게시글**을 하나 만든다. 이 글은 측정 스크립트만 조회해야 조회수 비교가 맞는다.

```bash
export EMAIL='<실험 계정>'; read -rs PASSWORD; export PASSWORD
TOKEN=$(curl -s -H 'Host: api.mondcommunity.store' -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"$PASSWORD\"}" http://127.0.0.1:32080/auth/token | python3 -c 'import sys,json;print(json.load(sys.stdin)["data"]["access_token"])')
curl -s -H 'Host: api.mondcommunity.store' -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"title":"node-failure","post_content":"experiment"}' http://127.0.0.1:32080/posts      # 응답의 게시글 ID
export POST_ID=<게시글 ID>

# 터미널 1
python3 watch_cluster.py --out run1-cluster.log
# 터미널 2 (초당 목록 1 + 상세 1, 타임아웃 3s, 밀리초 타임스탬프 CSV)
python3 measure.py --out run1.csv
```

### 6.3 장애 주입

정상 상태를 2분 이상 기록한 뒤, 중지 명령과 **동시에** master 에서 시각을 남긴다.

```bash
python3 -c 'import time;print(time.time_ns()//1000000)' | tee run1-inject.txt
aws ec2 stop-instances --instance-ids <중지할 워커의 인스턴스 ID>      # 콘솔에서 중지해도 된다
```

복구를 확인하고(목록·상세가 계속 성공) 5분 이상 지나면 원복한다. 측정은 원복 후에도 3분 이상 켜 둔다(복귀 직후 실패 관찰).

### 6.4 원복

```bash
python3 -c 'import time;print(time.time_ns()//1000000)' | tee run1-restore.txt
aws ec2 start-instances --instance-ids <인스턴스 ID>
kubectl get nodes -w                                  # Ready 확인
kubectl get pod -A -o wide                            # Terminating 잔여 Pod 가 정리됐는지 확인
# 복귀한 노드에 Pod 가 다시 가지 않으므로, 필요하면 다시 분산시킨다
kubectl rollout restart deployment -l tier=backend
kubectl -n ingress-nginx rollout restart deployment/ingress-nginx-controller
```

master 의 IP 나 워커의 사설 IP 는 EC2 중지·시작에도 유지된다. 공인 IP 로 접속하고 있었다면 바뀔 수 있다.

### 6.5 로그 수집과 요약

측정을 `Ctrl+C` 로 끝낸 뒤:

```bash
kubectl logs -n ingress-nginx -l app.kubernetes.io/component=controller --since=30m --prefix --tail=-1 > run1-ingress.log   # upstream 주소 확인
kubectl logs -l tier=backend --since=30m --prefix --timestamps --tail=-1 | grep -E 'viewcount|cache:|ConnectionWatchdog' > run1-backend.log
# 조회수: 측정 종료 후 20s 이상 지난 뒤 DB 에서
#   SELECT view_count FROM post WHERE post_id = <POST_ID>;
python3 summarize.py run1.csv --inject "$(cat run1-inject.txt)" \
  --mark notready=<epoch_ms> --mark evicted=<epoch_ms> --mark ingress_ready=<epoch_ms> \
  --mark restore="$(cat run1-restore.txt)" --db-view-count <N>
```

`--mark` 값은 `run1-cluster.log` 각 줄 맨 앞의 epoch 밀리초를 쓴다. `restore` 이후의 실패가 있으면 "복구" 시각이 그 뒤로 밀리므로, 중단 시간은 원복 구간을 뺀 CSV 로 따로 한 번 더 계산한다.

```bash
awk -F, -v end="$(cat run1-restore.txt)" 'NR==1 || $1<end' run1.csv > run1-outage.csv
python3 summarize.py run1-outage.csv --inject "$(cat run1-inject.txt)"
```

## 7. 개선 후 결과

### 7.1 조건

| 항목 | 값 |
|---|---|
| 배포 | #55 배포 후 |
| 배치 | ingress-nginx 컨트롤러 2개: master·worker-2 / 백엔드 2개: worker-1·worker-2 / Redis 1개: worker-2 |
| 부하 | 개선 전과 같은 방법: master 에서 단일 클라이언트가 NodePort(32080)로 목록·상세 조회를 순차 반복, 합계 약 4 RPS, 3s 타임아웃 |
| 장애 | 20:43:49 worker-2 EC2 중지 |

부하 클라이언트는 6절의 `measure.py`(요청을 병렬로 발사)와 방식이 다르다. 순차 클라이언트는 실패한 요청이 3s 를 기다리는 동안 다음 요청을 보내지 않으므로, 실패 수와 실패율은 요청이 일정한 속도로 들어오는 경우보다 작게 나온다.

배치도 개선 전과 완전히 같지는 않다. 두 번 모두 worker-2 를 중지했지만, 개선 후에는 worker-2 에 ingress·백엔드·Redis 가 하나씩 있었다(개선 전에는 ingress·Redis).

### 7.2 타임라인 비교 (중지 명령 기준)

| 사건 | 개선 전 | 개선 후 |
|---|---|---|
| 첫 실패 | +8s (전체 요청) | +15s (일부만) |
| worker-2 `NotReady` | +61s | +60s |
| 마지막 실패 (목록 / 상세) | +404s / +433s 에 복구 | +63s / +66s |
| Pod 이동 시작 | +361s (NotReady 후 300s) | +90s (NotReady 후 30s) |
| 새 Redis `Running` | +363s | +91s |
| 새 ingress `Ready` | +387s | +102s |
| 새 백엔드 `Ready` (master) | 기록 없음 | +187s |

- 개선 후에는 NotReady 판정 직후 실패가 멈췄다. 남은 ingress(master)와 백엔드(worker-1)가 새 Pod 를 기다리지 않고 처리했다.
- master 의 새 백엔드가 Ready 되기 전까지 worker-1 백엔드가 단독으로 처리했고, 그 때문에 난 실패는 없었다.
- 마지막 실패(+66s) 뒤, 새 Redis 가 뜨기(+91s) 전까지 Redis 가 없는 동안에도 상세 조회 실패는 없었다.

### 7.3 비교

| 항목 | 개선 전 | 개선 후 |
|---|---|---|
| 전체 중단 | 목록 396s, 상세 425s | **0s** |
| 실패 요청 수 (중지 후) | 기록 없음 | 목록 13 / 297건(4.4%), 상세 13 / 297건(4.4%). 모두 무응답(`000`) |
| 실패 구간 (첫 실패 ~ 마지막 실패·복구) | +8s ~ +404s(목록)·+433s(상세), 전부 실패 | +15s ~ +66s, 약 50s 동안 일부 실패 |
| 최장 연속 실패 (목록 / 상세) | 중단 구간 전체 | 6건 / 3건 |
| Pod 이동 시작 | +361s | +90s |
| 상세 추가 지연 (상세 − 목록) | 29s | 3s (마지막 실패 기준) |
| 조회수 누락 합계 | 7건 | 51건 |
| ├ 버퍼 유실 (사라진 Redis 의 DB 반영 전 값) | 7건 (추정) | 약 6건 (추정) |
| └ 의도적 집계 생략 (조회는 성공, 증가만 건너뜀) | 0건 (조회 자체가 실패) | 45건 (메트릭) |

"전체 중단 0s" 는 모든 요청이 계속 실패한 구간이 없었다는 뜻이다. 목록만 보면 최대 6건이 연속으로 실패했으므로(건당 3s 타임아웃), 그동안은 목록 성공이 없었다.

조회수 누락의 합계는 개선 전보다 크다. 개선 전에는 중단 중의 조회가 실패해 애초에 셀 조회가 없었고, 개선 후에는 그 시간의 조회가 성공하는 대신 일부가 집계에서 빠졌다.

### 7.4 조회수 내역

| 항목 | 값 |
|---|---|
| 실험 전 DB 조회수 | 916 |
| 실험 중 성공한 상세 조회 | 412 |
| 기대값 | 1,328 |
| 실험 후 DB 조회수 | 1,277 |
| 누락 | 51 |
| worker-1 백엔드의 `app_viewcount_redis_errors_total{operation="increment"}` | 45 |
| 나머지 (사라진 Redis 의 DB 반영 전 버퍼, 추정) | 약 6 |

45건은 Redis 장애 중에 조회는 성공시키고 증가만 건너뛴 것으로, 설계에서 허용한 손실이다. 이 값은 살아남은 worker-1 백엔드의 카운터다. 타임아웃으로 실패한 증가는 서버에 반영됐을 수도 있어(3.1 한계) 45 와 6 의 경계는 정확하지 않을 수 있다.

### 7.5 목표 대비

| 목표 | 결과 | 판정 |
|---|---|---|
| RTO: 전체 중단 0s | 0s | 달성 |
| 일부 실패 60s 이내 | 약 50s (첫 실패 +15s ~ 마지막 실패 +66s. 중지 시점부터 세면 +66s) | 달성 |
| 조회수 RPO: 버퍼 유실 10s 분 이내 | 약 6건 (상세 초당 약 2건이므로 10s 분은 약 20건) | 충족 |
| 조회수 집계 생략 | 45건. 가용성을 우선한 trade-off 이며 `app_viewcount_redis_errors_total` 로 추적 | 허용 |

## 8. 남은 과제

- **NotReady 판정 전 약 50s 의 일부 실패.** 노드 판정에 걸리는 시간의 한계다. 줄이려면 `--node-monitor-grace-period` 단축(오탐과의 trade-off)이나 ingress 의 upstream 연결 타임아웃·재시도 조정(죽은 Pod 로 간 요청을 3s 안에 다른 Pod 로 넘김)을 검토한다.
- **ECR 토큰 수동 갱신** (별도 이슈).
- **Redis 예외가 401 로 응답되는 문제** (별도 이슈). `JwtAuthenticationFilter` 가 컨트롤러 단계의 예외까지 401 로 바꾼다. 조회수 호출은 이제 예외를 던지지 않지만 필터의 동작은 그대로다.
- **ingress-nginx 의 Git 관리** (Argo CD Application 편입).
- 조회수 손실 줄이기: Redis 영속 볼륨 또는 이중화, 남은 `view:buffer:processing:*` 키 회수.
- 단일 master, NodePort 진입점 이중화.
- worker 복귀 직후의 실패(1.5)는 이번 결과에 포함되지 않아, 개선 여부를 확인해야 한다.
