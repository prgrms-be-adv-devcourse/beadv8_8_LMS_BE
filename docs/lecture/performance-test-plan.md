# 강의(Lecture) 성능 테스트 계획

| 항목 | 내용 |
| --- | --- |
| 상태 | draft |
| 작성일 | 2026-11-29 |
| 대상 앱 | `apps/lecture-app` (`lectures` 스키마) |
| 관련 문서 | [모듈 설계](module.md), [모듈 연동·운영](integration.md), [강의 조회 API 기준선](../load-test/lecture-baseline.md), [부하 테스트 가이드](../load-test/README.md) |

---

## 1. 배경과 목표

기존 [강의 조회 API 기준선](../load-test/lecture-baseline.md)은 공개 강의 **7건** 상태에서 100 RPS 조회(앱 p95 22.4 ms, DB 연결 active 최대 2)를 측정했다. 데이터가 7건뿐이라 DB는 거의 캐시에서 응답했고, 평점순 정렬(`sort=RATING`)과 쓰기(주문·구매 취소·동시성) 경로는 측정하지 못했다.

이 문서는 강의 모듈의 성능을 **두 트랙**으로 나눠 검증하고 개선하는 계획을 정리한다.

| 트랙 | 초점 | 목적 |
| --- | --- | --- |
| **트랙 A: 조회·검색·평점순 정렬** | 읽기 쿼리 · 인덱스 · 집계 구조 | 현실적 데이터 규모에서 쿼리 병목을 재현하고, `EXPLAIN ANALYZE`와 부하 테스트로 개선 전후(p95·RPS·DB CPU)를 비교한다 |
| **트랙 B: 주문·구매 취소 동시성 및 트랜잭션 경계** | 락 경합 · 커넥션 풀 · 지갑 지연 내성 | 동시 경합과 외부(지갑) HTTP 지연 상황에서 락·트랜잭션 분리 설계의 처리량, HikariCP 점유, 정합성(위반 0건)을 실측한다 |

---

## 2. 데이터 규모 설계 원칙

**강의를 수백만 건 시딩하지 않는다.** 합방의 도메인 구조와 인프라 스펙에 맞춰 설명 가능한 규모와 분포로 설계한다.

1. **도메인 현실성**: 강의는 인증된 인플루언서가 등록하고 관리자 검수 승인을 거쳐야 공개된다. 수십만 건 이상 커지는 테이블은 `lecture`가 아니라 **`order_item`(주문 항목), `lecture_review`(리뷰), `lecture_hp_task`(HP 작업)**다.
2. **인프라 제약**: 운영 환경은 단일 `core-data` 노드(`t3.large`)의 공용 PostgreSQL(limit 512 MiB)과 `lecture-app`(limit 704 MiB, `-Xmx224m`, HikariCP 최대 10)이다. 비현실적 데이터량은 쿼리·앱 병목보다 시딩 시간과 DB 메모리 한계에 먼저 막힌다.
3. **편향 분포와 상태 혼합**: 균일 분포보다 인기 강의에 리뷰·주문이 몰리는 편향 분포(파레토/Zipf)와, `ON_SALE` 외 상태(`PENDING_INSPECTION`, `REJECTED`, Soft Delete) 및 `RETURN_PENDING`·`RETURNED` 주문 항목을 섞어 실제 필터링·정렬 비용을 재현한다.

---

## 3. 트랙 A: 조회·검색·평점순 정렬 성능 테스트

### 3.1 현재 코드의 병목 후보

현재 코드와 스키마(`apps/lecture-app`) 기준으로 확인된 병목 후보는 다음과 같다.

| 영역 | 위치 | 현재 동작과 예상 병목 |
| --- | --- | --- |
| `lectures.lecture` 인덱스 부재 | `V202610121104__create_lecture_tables.sql` | PK(`id`) 외 보조 인덱스가 없다. `status`, `deleted_at`, `created_at`, `price_hp`, `seller_user_id` 조건이 모두 Seq Scan + Sort로 풀린다 |
| 평점순 정렬 상관 서브쿼리 | `LectureRepository.findOnSaleOrderByRating`<br>`LectureReviewRepository.VISIBLE_REVIEWS` | 판매 중인 강의 행마다 `lecture_review`와 `order_item`을 JOIN해 `avg(r.rating)`, `count(r)` 상관 서브쿼리를 **2번씩** 실행한 뒤 전체 정렬한다. 기존 `baseline.js`에는 이 경로가 빠져 있었다 |
| 제목 키워드 검색 | `LectureRepository.ON_SALE_WITH_KEYWORD`<br>`findByStatusAndDeletedAtIsNullAndTitleContainingIgnoreCase` | `lower(l.title) like '%keyword%'` 앞뒤 와일드카드 패턴이라 일반 B-Tree 인덱스를 쓸 수 없다 |
| 페이지 전체 건수 집계 | `Page<Lecture>` 반환 (`countQuery`) | 목록·검색 요청마다 전체 일치 건수 `count(*)` 쿼리가 함께 실행된다 |
| 썸네일 S3 Presigned URL 서명 | `LectureSupport.getLectures` → `LectureThumbnailSupport` | 기준선 JFR에서 요청 CPU의 **24.8%**를 차지했다. 목록 1페이지(20건)마다 매번 서명한다 |
| 목록 조회 부가 예외 | `LectureSupport`, `LectureRatingSupport` | 기준선 JFR에서 `sort=LATEST`와 `Pageable` 파라미터 충돌(`IllegalArgumentException`), `summarize` IN 절 변환(`CoercionException`)이 반복 관측됐다 |

### 3.2 시드 데이터 설계 (트랙 A)

1차 측정은 **강의 1만 건 + 리뷰 20만 건**으로 시작해 병목을 확인하고, 개선 뒤 확장 검증에서 **강의 5만 건 + 리뷰 50만 건**까지 올려 스케일 특성을 본다.

| 테이블 | 1차 기준 | 확장 검증 | 분포 및 조건 |
| --- | ---: | ---: | --- |
| `lectures.lecture_user` | 20,000 | 50,000 | 인증된 인플루언서 1,000명(판매자), 나머지 구매자 |
| `lectures.lecture` | **10,000** | **50,000** | `ON_SALE` 70%, `PENDING_INSPECTION` 10%, `REJECTED` 10%, `deleted_at IS NOT NULL` 10%. 제목에 실제 검색 키워드(AI, 유튜브, 편집 등)와 일반 단어를 혼합 |
| `lectures.file_resource` | 40,000 | 200,000 | 강의당 썸네일 1 + 콘텐츠 3 (`UPLOADED`) |
| `lectures.lecture_content` | 30,000 | 150,000 | 강의당 3건 |
| `lectures.lecture_order` / `order_item` | 250,000 | 600,000 | `PAID_OUT`·`CONFIRMED`·`PURCHASED` 약 92%, `CANCELED` 3%, `RETURNED`·`RETURN_PENDING` 5% (`VISIBLE_REVIEWS` JOIN 필터 검증용) |
| `lectures.lecture_review` | **200,000** | **500,000** | 상위 5% 인기 강의에 리뷰의 ~50% 집중, 하위 20% 강의는 리뷰 0건(정렬 `NULLS LAST` 확인), Soft Delete 약 5% |

- 시딩 직후 `ANALYZE lectures.lecture; ANALYZE lectures.lecture_review; ANALYZE lectures.order_item;`을 실행해 PostgreSQL 통계를 최신화한다.

### 3.3 측정 시나리오 (트랙 A)

#### A1. 단건 쿼리 실행 계획 프로파일링 (`EXPLAIN (ANALYZE, BUFFERS)`)

부하를 주기 전에 아래 쿼리 각각의 실행 계획, 실행 시간, `shared hit / read` 블록 수를 기록한다.

1. 최신순 목록: `GET /api/v1/lectures?sort=LATEST&page=0&size=20` 및 깊은 페이지(`page=100`)
2. 가격순 목록: `GET /api/v1/lectures?sort=PRICE_ASC&page=0&size=20`
3. 평점순 목록: `GET /api/v1/lectures?sort=RATING&page=0&size=20`
4. 키워드 검색 (최신순 / 평점순): `keyword=유튜브` (매칭 다수), `keyword=희귀키워드` (매칭 소수), `keyword=없는검색어` (0건)
5. 판매자 내 강의 조회: `GET /api/v1/lectures/my` (판매자당 강의 50~100건 보유 케이스)

#### A2. 혼합 조회 부하 테스트 (k6)

기존 `loadtest/k6/lecture/baseline.js`를 확장해 `sort=RATING`을 포함한 혼합 조회 부하를 준다.

| 요청 | 비율 | 비고 |
| --- | ---: | --- |
| 강의 목록 최신순 (`sort=LATEST`) | 30% | 비회원 |
| 강의 목록 평점순 (`sort=RATING`) | 20% | 비회원, 핵심 병목 구간 |
| 키워드 검색 (`keyword=…`, 최신순·평점순 혼합) | 20% | 비회원 |
| 강의 상세 (`GET /api/v1/lectures/{id}`) | 20% | 일반 회원 JWT, 인기 강의 편향 선택 |
| 리뷰 목록 (`GET /api/v1/lectures/{id}/reviews`) | 10% | 일반 회원 JWT |

- 부하 단계: 워밍업 30 RPS (2분) → 본 측정 100 RPS (5~10분) → 한계점 탐색(100 → 150 → 200 RPS 단계 상승, p95 > 500 ms 또는 5xx > 1% 도달 시점 기록).

### 3.4 개선 후보와 트레이드오프

**한 번에 하나씩 적용하고 매 단계 전후 수치를 분리 측정**해 어느 변경이 얼마만큼 기여했는지 남긴다.

| 단계 | 개선 후보 | 기대 효과 | 트레이드오프 / 주의 사항 |
| --- | --- | --- | --- |
| 1 | **`lectures.lecture` 부분 복합 인덱스**<br>`(created_at DESC, id DESC) WHERE status = 'ON_SALE' AND deleted_at IS NULL`<br>`(price_hp, created_at DESC, id DESC) WHERE status = 'ON_SALE' AND deleted_at IS NULL`<br>`(seller_user_id, created_at DESC, id DESC)` | 최신순·가격순·내 강의 조회의 Seq Scan + Sort 제거 | 쓰기(등록·수정·검수) 시 인덱스 유지 비용 소폭 증가 |
| 2 | **평점·리뷰 수 집계 구조 개선**<br>- 안 1: 상관 서브쿼리를 파생 테이블 `LEFT JOIN` 집계로 재작성<br>- 안 2: `lecture` 또는 별도 집계 테이블에 `rating_sum`, `review_count`, `avg_rating` 반정규화 + 부분 인덱스 | `findOnSaleOrderByRating`의 매 행 JOIN·집계 제거, 정렬 인덱스 활용 가능 | 안 1은 전체 리뷰 집계 비용이 남음. 안 2는 리뷰 작성·수정·삭제뿐 아니라 **이의 제기 인정(`RETURN_PENDING`) 시에도 갱신**해야 하며, 동시 리뷰 쓰기 시 집계 행 락 경합과 정합성 검증이 필요함 |
| 3 | **제목 검색 `pg_trgm` GIN 인덱스** (`lower(title) gin_trgm_ops`, `ON_SALE` 부분 인덱스) | `%keyword%` 검색의 Seq Scan 제거 | 인덱스 크기 증가, 1~2글자 검색어에는 효과가 제한적, PostgreSQL `pg_trgm` 확장 필요 |
| 4 | **앱 레벨 오버헤드 분리 개선**<br>- 썸네일 Presigned URL 단기 캐시 (TTL < URL 만료 시간)<br>- `sort` 파라미터 충돌 제거 (`Pageable` 분리) | 기준선 JFR CPU 24.8% 구간 절감, 불필요한 예외 생성 제거 | DB 튜닝과 별도 단계로 측정해 DB 개선 효과와 섞이지 않게 함 |

---

## 4. 트랙 B: 주문·구매 취소 동시성 및 트랜잭션 경계 부하 검증

### 4.1 검증 목적

기존 PostgreSQL 컨테이너 통합 테스트는 소수 스레드에서 동시성 정합성(write skew 차단, 중복 구매 차단, 보상 반환)을 검증했다. 트랙 B는 **동시 요청 부하와 지갑 내부 HTTP 지연이 겹칠 때** 현재 설계가 아래 두 가지를 실제로 지키는지 정량 검증한다.

1. **락 경합 비용**: `OrderCancelUseCase`의 주문 행 `PESSIMISTIC_WRITE`와 항목 `@Version` 낙관적 락, `uk_order_item_buyer_lecture_owned` 부분 유니크 인덱스가 부하 하에서 어느 정도 지연·대기를 만드는지.
2. **트랜잭션 경계 격리**: `OrderCreateUseCase`가 `place`(짧은 DB 트랜잭션) → `tryHolds`(트랜잭션 밖 `BillingApiClient` 호출) → `result`로 분리한 덕분에, **지갑 응답이 느려져도 DB 커넥션 풀(HikariCP 10개)이 고갈되지 않는지**.

### 4.2 시드 데이터 설계 (트랙 B)

데이터 총량보다 **경합 조건과 핫스팟**이 중요하다.

- 판매 중 강의: **1,000건** (이 중 핫스팟 강의 10건 지정)
- 구매자(`lecture_user` + 지갑 잔액): **5,000명** (충분한 HP 잔액 보유, 일부는 잔액 부족 케이스용)
- 사전 생성 주문(시나리오 B1용): 항목 2~5개를 포함한 `PAID` 주문 **2,000건**
- 배치 대상(시나리오 B4용): 자동 구매 확정(`PURCHASED`, `auto_confirm_at <= now`) 또는 지급 대상(`CONFIRMED`, `payout_scheduled_at <= now`, `objection_status = NONE`) **10,000건**

### 4.3 측정 시나리오 (트랙 B)

#### B1. 다중 항목 주문 동시 구매 취소 (`PESSIMISTIC_WRITE` 경합)

- **충돌 경로**: 항목 2~4개가 담긴 동일 주문에 대해 마지막 항목들의 구매 취소(`POST /api/v1/lectures/orders/{orderId}/items/{itemId}/cancel`)를 동시에 요청 (200~500개 주문 동시 실행).
- **정상 경로**: 서로 다른 주문 1,000건에 대해 초당 20~50건 속도로 구매 취소 요청.
- **관측 항목**: 락 대기 시간(`pg_locks`), p95 응답 시간, 실패/충돌 비율, **write skew 0건**(모든 항목이 취소된 주문이 `PAID`로 남지 않음).

#### B2. 동일 강의 동시 중복 주문 (부분 유니크 인덱스 경합)

- **부하**: 100명의 구매자가 각자 같은 강의를 동시에 10개 VU로 주문 요청(총 1,000요청, 단건 바로 구매 + 순서가 다른 장바구니 동시 주문 혼합).
- **관측 항목**: 구매자·강의당 정확히 **1건만 성공**, 나머지 9건은 보유 중복(409) 응답, 데드락(`40P01`) 0건, `lecture_hp_task(ORDER_HOLD)` 중복 등록 0건.

#### B3. 지갑 내부 HTTP 지연 주입 (트랜잭션 경계 분리 검증)

`OrderCreateUseCase`의 `place` → `tryHolds`(트랜잭션 밖) → `result` 구조와 `holdRequestBudget`의 동작을 지갑 응답 지연 상황에서 검증한다.

- **지연 단계** (격리 환경에서 지갑 stub 또는 네트워크 지연 주입):
  - 단계 0: 정상 (지갑 응답 ~20 ms)
  - 단계 1: 중간 지연 (지갑 응답 300 ms, 30~50 RPS 주문 부하)
  - 단계 2: 고지연 / 일부 타임아웃 (지갑 응답 1,500 ms 또는 read-timeout 5s, 30~50 RPS 주문 부하)
- **핵심 관측 항목**:
  - **HikariCP `active` / `pending` / `acquire` 시간**: 지갑이 1.5초씩 지연되어도 DB 커넥션이 지갑 대기 시간 동안 묶이지 않아 Hikari `pending`이 0에 가깝게 유지되는지 확인
  - **Tomcat 활성 스레드 수 & 메모리**: 스레드는 지갑 응답을 기다리며 증가하지만, 같은 시점에 실행 중인 조회 API(`GET /api/v1/lectures`)가 DB 커넥션 고갈로 연쇄 장애를 겪지 않는지(혼합 부하로 동시 검증)
  - **`holdRequestBudget` 초과 및 배치 회복**: 시간 예산을 넘겨 `HOLD_PENDING`으로 응답된 주문이 1분 주기 HP 작업 재시도 배치로 모두 최종 `PAID` 또는 `HOLD_FAILED`로 수렴하는지 확인

> 참고: 비교 근거가 필요하면, 트랜잭션 안에서 지갑을 동기 호출했을 때의 이론적 한계(Hikari 최대 10 ÷ 1.5초 = 초당 약 6.6건에서 풀 고갈, 조회 API까지 `connectionTimeout` 30초 대기)와 실측값을 대조해 정리한다.

#### B4. 자동 구매 확정·지급 배치 몰림 (10,000건 처리량과 자원)

- `OrderAutoConfirmBatch` / `OrderPayoutBatch` / HP 작업 재시도 배치 대상 **10,000건**을 한 시점에 만료 상태로 두고 실행.
- **관측 항목**: 전체 소화 시간, 회차당 소요 시간, `lecture-app` working set 메모리(704 MiB 한도, `-Xmx224m` 내 GC 정지), Hikari `active`, 중복 지급/누락 0건.

### 4.4 트랙 B 사후 정합성 검증 SQL (필수 통과 조건)

모든 트랙 B 실행 직후 아래 불변식을 DB에서 직접 검증한다. **한 건이라도 나오면 성능 수치와 무관하게 불합격이다.**

1. **주문 상태 write skew 0건**: 모든 주문 항목이 `CANCELED` 또는 `RETURNED`인데 `lecture_order.status`가 `PAID`로 남은 주문 = 0건
2. **보유 중복 0건**: 보유 상태(`HOLD_PENDING`, `HOLD_COMPENSATING`, `PURCHASED`, `CONFIRMED`, `CANCEL_PENDING`, `RETURN_PENDING`, `PAYOUT_PENDING`, `PAID_OUT`)에서 `(buyer_user_id, lecture_id)` 중복 = 0건
3. **HP 작업·주문 상태 일치**: 재시도 배치 완료 후 `ORDER_HOLD`가 성공했는데 항목이 `HOLD_PENDING`에 머물거나, 보류가 거절됐는데 성공 보류가 반환되지 않은(`HOLD_COMPENSATING` 잔류) 건 = 0건

---

## 5. 실행 환경과 수집 지표

### 5.1 환경 원칙

- **기본 실행 환경은 격리 k3d(`k3d-hapbang` 계열)**다. 운영 EC2(`hapbang-k3s`) 공용 DB에 수십만 건 더미 데이터나 지갑 지연 주입을 직접 넣지 않는다.
- 컨테이너 자원 한도는 운영과 같은 비율로 맞춘다(`lecture-app` 704 MiB / `-Xmx224m`, PostgreSQL 512 MiB).
- 기존 [강의 조회 API 기준선](../load-test/lecture-baseline.md)에서 확인된 개발 PC 네트워크 꼬리 지연을 피하기 위해, k6는 가능하면 클러스터 내부 pod에서 실행하거나 앱·Envoy 지표(`http_server_requests`)를 기준으로 판정한다.

### 5.2 공통 수집 지표

| 계층 | 수집 지표 | 도구 |
| --- | --- | --- |
| 부하 생성기 | 요청별 p50/p95/p99, RPS, 5xx 비율, `dropped_iterations`, check 성공률 | k6 요약 JSON |
| 애플리케이션 | `http_server_requests` URI별 p95/p99, Hikari `active`·`pending`·`acquire`, JVM heap·GC 정지, 컨테이너 working set, Tomcat 활성 스레드 | Prometheus / Grafana / JFR(`loadtest/jfr.sh`) |
| 데이터베이스 | `EXPLAIN (ANALYZE, BUFFERS)`, `pg_stat_statements` 상위 쿼리, `pg_locks` 대기, DB CPU·메모리 | PostgreSQL / Prometheus |

---

## 6. 합격 기준(초안) 및 권장 실행 순서

### 6.1 합격 기준(초안)

| 시나리오 | 핵심 기준 |
| --- | --- |
| **A2 (혼합 조회 100 RPS, 강의 1만·리뷰 20만)** | 앱 p95 ≤ 100 ms (전체·URI별, 특히 `sort=RATING` 포함), 5xx < 0.1%, `dropped_iterations` < 0.1%, working set < limit(704 MiB) |
| **B1 · B2 (동시 취소·중복 주문)** | 사후 정합성 위반 **0건**, 데드락 **0건**, 5xx **0건** |
| **B3 (지갑 1.5초 지연 + 조회 혼합)** | Hikari `pending` = 0 유지, 동시 실행 조회 API p95 저하 없음(기존 대비 2배 이내), 배치 수렴 후 정합성 위반 **0건** |
| **B4 (배치 1만 건 몰림)** | OOMKilled 0회, 중복·누락 **0건**, 배치 실행 중 조회 API 정상 응답 |

### 6.2 권장 실행 순서

1. **격리 환경 시딩 스크립트 작성** (트랙 A: SQL `generate_series` 기반 재현 가능 seed, 실행 뒤 `ANALYZE` 포함)
2. **트랙 A 기준선 측정** (`A1` `EXPLAIN ANALYZE` + `A2` k6 혼합 조회 — 개선 전 병목 수치 확보)
3. **트랙 A 단계별 개선 및 재측정** (부분 복합 인덱스 → 평점 집계 구조 → `pg_trgm` 검색 → 썸네일 서명 캐시, 단계마다 전후 비교 기록)
4. **트랙 B 실행** (`B1` 동시 취소 → `B2` 중복 주문 → `B3` 지갑 지연 주입 + 조회 혼합 → `B4` 배치, 매 회차 사후 정합성 SQL 검증)
5. **결과 문서화**: 측정 회차·조건·전후 수치·트레이드오프를 `docs/load-test/`에 기록한다.
