# 06. 목록 조회 N+1 — 수정 후 측정 (After)

> 이슈 #51. 측정 조건은 `05-read-before.md` 와 동일하다 (Testcontainers MySQL 8.4 / Redis 7, Hikari 풀 10, 게시글 3,000건·사용자 300명·인기 글 댓글 50개, 서비스 메서드 직접 호출, 동시 부하 40 스레드 8초).
> 실행: `BENCH_LABEL=after ./gradlew benchmark --rerun --tests '*ReadNPlusOneBenchmarkTest'`
> 최종 After 는 **`LEFT JOIN FETCH`** 기준이다. 3회 측정의 중앙값을 적었다.

## 변경

| # | 파일 | 내용 |
|---|---|---|
| 1 | `PostRepository.findAllActive` | `LEFT JOIN FETCH p.user` 추가 (작성자 lazy 조회 제거) |
| 2 | `PostService.getPosts` | 작성자 ID 를 distinct 로 모아 `getImageUrlsByUserIds` 한 번에 조회, `Map.get` 으로 응답 구성 |
| 3 | `CommentRepository.findAllByPostId` | `LEFT JOIN FETCH c.user` 추가 |
| 4 | `CommentService.getComments` | 2)와 같은 프로필 이미지 IN 배치 |

## Before / After

단일 스레드 (쿼리 수 / p50 ms / p95 ms):

| 시나리오 | Before | After (LEFT JOIN FETCH) |
|---|---|---|
| 게시글 목록 size=10 | 22 / 3.83 / 5.17 | **3 / 2.10 / 2.69** |
| 게시글 목록 size=10 (deep) | 22 / 3.56 / 4.04 | **3 / 1.79 / 2.20** |
| 게시글 목록 size=50 | 95 / 14.20 / 15.75 | **3 / 5.32 / 6.15** |
| 댓글 목록 50건 | 101 / 10.43 / 11.66 | **2 / 0.88 / 1.12** |

동시 부하 (40 스레드, 풀 10, 게시글 50건·댓글 50건 번갈아):

| | 처리량 (req/s) | p50 (ms) | p95 (ms) | Hikari active 최댓값 | 대기 스레드 최댓값 | 오류 |
|---|---|---|---|---|---|---|
| Before | 329.58 | 121.88 | 220.57 | 10 | 30 | 0 |
| After | **1688.73** | **19.19** | **61.83** | 10 | 31 | 0 |

- 쿼리 수는 글·댓글 수와 무관한 상수(3, 2)가 됐고, 부하 처리량은 약 5.1배, 부하 p95 는 약 3.6배 개선됐다.
- **커넥션 대기 최댓값(30→31)은 줄지 않았다.** 스레드 40개가 풀 10개를 계속 두고 경쟁하는 조건이라 순간 최대치는 어느 쪽이든 가득 찬다. 요청당 점유 시간이 짧아져 대기 시간(p95)이 줄어든 것이다. 대기 스레드의 평균·지속 시간은 측정하지 않았다.
- 로컬 컨테이너라 쿼리당 지연이 거의 없어 절대 시간은 운영보다 작다. 쿼리 수와 상대 비교를 근거로 삼는다.

## inner join fetch 로 인한 실행 계획 변화

처음에는 `JOIN FETCH p.user` (inner join)로 적용했다. 쿼리 수는 같이 줄었지만 size=10 이 오히려 느려져 `EXPLAIN FORMAT=TREE` 로 원인을 확인했다.

### 게시글 목록 (cursor 페이징, `ORDER BY post_id DESC LIMIT 11`)

| | 드라이빙 테이블 | LIMIT 조기 종료 |
|---|---|---|
| Before (user 조인 없음) | `post` — PK 역방향 range scan | **됨.** 조건에 맞는 11건만 읽고 종료 |
| inner join fetch | **`user`** — 전체 인덱스 스캔 후 `post` 를 `user_id` FK 인덱스로 조회 | **안 됨.** 조건에 맞는 글을 전부 모아 `Sort ... limit 11` 후 종료. 비용이 페이지 크기가 아니라 (cursor 이전) 게시글 수에 비례 |
| LEFT JOIN fetch | `post` — PK 역방향 range scan, `user`·`post_stats` 는 PK 단건 조회 | **됨.** Before 와 같은 계획 |

cursor 가 최신(top)이든 중간(deep)이든 inner join 은 같은 형태(user 구동 + Sort)였다. 옵티마이저는 inner join 이면 조인 순서를 바꿀 수 있고, LEFT JOIN 은 왼쪽 테이블(`post`)이 구동 테이블로 고정된다.

### 댓글 목록 (`WHERE post_id = ? AND id > ? ORDER BY id ASC LIMIT 11`)

댓글 30,050건으로 `ANALYZE` 한 뒤 비교했다. 세 방식 모두 **`comment` 의 `post_id` FK 인덱스 range scan 이 드라이빙**이고 `user` 는 PK 단건 조회라, 게시글 목록처럼 구동 테이블이 뒤집히지는 않았다. 차이는 정렬 방식뿐이다.

| | 드라이빙 | 정렬 |
|---|---|---|
| Before | `comment` (FK 인덱스) | `Sort ... limit input to 11 row(s) per chunk` (상위 N 정렬) |
| inner join fetch | `comment` (FK 인덱스) | `Sort: c.comment_id` — 상위 N 최적화 표시 없음 |
| LEFT JOIN fetch | `comment` (FK 인덱스) | `Sort ... limit input to 11 row(s) per chunk` (Before 와 같음) |

정렬 대상이 해당 게시글의 댓글 행뿐이라 영향은 작지만, Before 와 같은 계획을 유지하고 게시글 쿼리와 일관되도록 댓글도 LEFT JOIN FETCH 로 맞췄다. (댓글이 50건뿐인 시드에서는 세 방식 모두 PK 스캔 + 필터를 고르기도 했는데, 소규모 통계 때문이며 inner/LEFT 간 차이는 아니었다.)

### size=10 p50 변화

| | p50 (ms) | p95 (ms) | 쿼리 수 |
|---|---|---|---|
| Before | 3.83 | 5.17 | 22 |
| inner join fetch | 5.21 | 6.30 | 3 |
| **LEFT JOIN fetch** | **2.10** | **2.69** | 3 |

inner join 은 쿼리가 22→3 으로 줄었는데도 Before 보다 느렸다(5.21 vs 3.83). 쿼리 수는 줄었지만 쿼리 한 건이 3,000건 규모에서 약 4ms 의 고정 비용을 갖게 됐기 때문이다. LEFT JOIN 은 이 비용 없이 쿼리 수 감소의 이득을 그대로 얻었다. inner join 상태의 다른 시나리오는 list10_deep 3.62 ms, list50 8.18 ms, 댓글 0.94 ms, 부하 1673.68 req/s 였다.

### 결론

- `Post.user`·`Comment.user` 가 `nullable=false` 인 필수 ToOne 이라도, **커서 페이징 + `ORDER BY ... LIMIT` 쿼리에서 `JOIN FETCH` 를 inner join 으로 두면 옵티마이저가 조인 순서를 바꿔 LIMIT 조기 종료를 잃을 수 있다.** 결과 행은 같으므로 `LEFT JOIN FETCH` 로 써서 페이징 대상 테이블이 구동 테이블로 유지되게 한다.
- 이 선택은 비용이 데이터 규모에 비례하는지를 `EXPLAIN` 으로 확인해야 드러난다. 3,000건 규모의 시간 차이(약 1.4ms)만 보면 놓치기 쉽다.

## 검증

- `ListReadEquivalenceTest` (수정 전·후 코드 모두 통과): SQL 로 만든 기대값과 목록·댓글의 개수, 순서, 닉네임, 프로필 이미지 URL 비교. 이미지 없는 사용자와 소프트 삭제된 이미지는 `null`, 마지막 페이지 `hasNext=false` 포함.
- 전체 테스트: 40건 중 실패 0 (skip 8건은 기존 `@Disabled` 비교 측정용 테스트).
