# 05. 목록 조회 N+1 — 수정 전 측정 (Before)

> 이슈 #51. 수정 전 코드(`origin/main` 504bc5d 기준, `src/main` 무변경)에서 측정했다. 수정 후는 `06-read-after.md`.

## 측정 조건 (Before/After 동일)

| 항목 | 값 |
|---|---|
| 환경 | Testcontainers MySQL 8.4 / Redis 7, 로컬 Docker (네트워크 지연 거의 0), Hikari 풀 기본 10 |
| 데이터 | 사용자 300명(10%는 프로필 이미지 없음), 게시글 3,000건, 인기 글 1건에 댓글 50개(서로 다른 사용자) |
| 호출 방식 | 서비스 메서드 직접 호출 (HTTP·JSON 직렬화 제외) |
| 쿼리 수 | Hibernate `Statistics.getPrepareStatementCount()` — 요청 1건 기준. Redis 호출은 포함하지 않음 |
| 단일 스레드 | 워밍업 50회 후 300회 × 3라운드, p50/p95 는 라운드 중앙값 |
| 동시 부하 | 스레드 40개가 8초간 `GET /posts`(50건)와 `GET /comments`(50건)를 번갈아 호출. Hikari active/대기는 5ms 간격 샘플링 최댓값 |
| 코드 | `ReadNPlusOneBenchmarkTest` (`BENCH_LABEL=before ./gradlew benchmark --tests '*ReadNPlusOneBenchmarkTest'`) |

## 결과

> `list10_deep`(중간 지점 cursor, size=10)을 추가하면서 Before 를 같은 코드·조건으로 한 번 더 측정했다. 아래는 그 재측정 값이고, 최초 측정(list10 3.97/5.46 ms, list50 14.52/15.77 ms, 댓글 10.60/11.27 ms, 부하 335.62 req/s)과 오차 범위 안에서 같다.

| 시나리오 | 요청당 쿼리 수 | p50 (ms) | p95 (ms) |
|---|---|---|---|
| 게시글 목록 size=10 | 22 | 3.83 | 5.17 |
| 게시글 목록 size=10 (deep, 중간 cursor) | 22 | 3.56 | 4.04 |
| 게시글 목록 size=50 | 95 | 14.20 | 15.75 |
| 댓글 목록 50건 | 101 | 10.43 | 11.66 |

동시 부하 (40 스레드, 풀 10):

| 처리량 (req/s) | p50 (ms) | p95 (ms) | Hikari active 최댓값 | 커넥션 대기 스레드 최댓값 | 오류 |
|---|---|---|---|---|---|
| 329.58 | 121.88 | 220.57 | 10 (풀 한도) | 30 | 0 |

## 해석

- 쿼리 수는 글·댓글 수에 비례해 늘어난다. 목록 50건은 `profile_image` 단건 조회 50회와 작성자 `user` lazy 조회가 합쳐져 95회, 댓글 50건은 101회였다.
- 동시 부하에서는 풀 10개가 모두 사용되고 최대 30개 스레드가 커넥션을 기다렸다.
- 로컬 컨테이너라 쿼리당 지연이 거의 없어 절대 시간은 운영보다 작다. 쿼리 수와 Before/After 상대 비교를 근거로 삼는다.
