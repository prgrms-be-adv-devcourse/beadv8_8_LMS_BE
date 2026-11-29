# 3. k3s on EC2 + Kustomize·Helm — 실제 서버의 Kubernetes 배포

상위 문서: [최종 프로젝트 인프라 설계](../final-project-infrastructure.md). 결정 기록은 #369다.

## k3s와 k3d의 역할

k3d는 k3s와 다른 배포판이 아니다. 같은 k3s를 Docker container 안에서 실행하는 wrapper다([k3d 공식 문서](https://k3d.io/)). 두 도구는 실행 위치에 따라 나눈다.

| 위치 | 도구 | 이유 |
| --- | --- | --- |
| EC2 large + medium | **k3s** server 1 + agent 1 | Ubuntu host에 직접 설치하고 systemd로 기동한다. node 역할은 [AWS 2노드 k3s 배치](../../deploy/aws-k3s.md)를 따른다 |
| 개발 PC (macOS) | k3d | k3s는 Linux용이다([k3s requirements](https://docs.k3s.io/installation/requirements)). k3d는 Docker만 있으면 같은 manifest를 띄운다. server 1(`core-data`) + agent 1(`app-observe`)에 EC2 node의 메모리 제한을 걸어 node별 예산까지 확인한다([k8s manifest](../../deploy/k8s.md)) |
| CI | 렌더링·schema 검사 | 지금은 `kubectl kustomize`와 kubeconform만 돈다(#373). PR마다 k3d에 적용하는 smoke/E2E는 아직 없다. 전제였던 앱 단독 기동(#280)은 2026-11-02에 끝났다 |
| node 장애 실험 | EC2 2노드 + 로컬 k3d multi-node | EC2에서는 medium 중지와 large 중지의 서로 다른 영향을 기록하고, 3개 이상 server가 필요한 control-plane HA는 로컬 실험으로 구분한다 |

EC2 cluster는 server 1대와 agent 1대라 **HA가 아니다**. embedded-etcd HA에는 server node 3대 이상이 필요하다([k3s quick start](https://docs.k3s.io/quick-start), [HA 문서](https://docs.k3s.io/datastore/ha-embedded)). medium이 내려가면 large의 모듈 앱과 stateful workload는 남지만 medium의 모듈 앱과 관측성이 멈춘다. large가 내려가면 control plane, 진입점(Envoy proxy), PostgreSQL과 Elasticsearch가 함께 사라져 서비스가 중단된다. 이 차이를 숨기지 않고 pod 장애와 node 장애 시연 결과를 분리한다.

## EC2 2노드 자원 예산

아래 예산은 aux-app(2026-11-06 기동, #745)까지 띄운 구성의 cgroup limit 기준 시작값이며 실제 배포 뒤 `kubectl top`, container RSS, JVM GC와 CPU credit으로 갱신한다. EC2에는 prod 한 벌만 둔다. 모듈 앱은 search·ai·notification을 합친 aux-app까지 7개이고 앱마다 replica 1개다. 앱은 large에 네 개(aux-app 포함), medium에 세 개를 둔다(#532, #684). stateful workload는 large에 고정한다. Envoy·cert-manager·ECK operator 값은 차트 기본값을 낮춘 추정값이라 설치 뒤 다시 잰다.

| t3.large `core-data` | 예산 |
| --- | ---: |
| OS | 350 MiB |
| k3s server + containerd + system pod (Traefik 끔) | 1,650 MiB |
| PostgreSQL (#726에서 768 → 512) | 512 MiB |
| Kafka (#941에서 700 → 768) | 768 MiB |
| Redis | 64 MiB |
| Elasticsearch | 1,536 MiB |
| 모듈 앱 4개: member 640 MiB(#480·#631·#726) + appearance 576 MiB(#504·#528·#631, #774 `-Xmx144m`) + billing 576 MiB(#608·#631) + aux 832 MiB(#684 추정 704, #996 실측으로 올림) | 2,624 MiB |
| Envoy proxy 128 + shutdown-manager 32 (#372, #532 운영 최대 24·21 MiB) | 160 MiB |
| cert-manager (controller 96·webhook 50·cainjector 96, #372, #774). #532에서 medium에서 옮겼다 | 242 MiB |
| Sealed Secrets controller (#373). #532에서 medium에서 옮겼다 | 64 MiB |
| Envoy Gateway controller (#774에서 medium에서 옮겼다) | 128 MiB |
| ECK operator (#774에서 medium에서 옮겼다) | 128 MiB |
| Kafka UI(Redpanda Console, request 64·limit 128, #774에서 medium에서 옮겼다) | 128 MiB |
| **합계** | **8,354 MiB** |

**#726 적용 (aux-app을 띄우기 전 large 후보)**: PostgreSQL을 512 MiB(`effective_cache_size` 256MB)로 낮추고, member·appearance·billing의 heap 상한을 `-Xmx160m`·`-Xmx176m`·`-Xmx160m`으로 고정하고 `MALLOC_ARENA_MAX=2`를 더했다. 2026-11-06 운영 실측(pod별 최대)은 member working set 515(576의 89%)·heap 사용 104·heap 외 JVM 영역 247·heap 밖 native 148, appearance 510(640의 80%)·110·213·132, billing 469(576의 81%)·108·214·131 MiB였다. heap이 상한까지 차면 member는 160 + 247 + 148 ≈ 555 MiB로 576 MiB의 96%라 limit을 640 MiB로 올렸다(87%). appearance는 521 MiB(81%), billing은 505 MiB(88%)라 limit을 둔다. heap committed가 지금도 상한 근처(152·173·142 MiB)라 working set은 크게 줄지 않는다(chat-app과 같다, #694). 그래서 limit 합계는 −192 MiB(256 − 64)이고, 요청 합계는 2026-11-06 5,530 MiB에서 약 5,338 MiB(할당 가능 7,818 MiB의 68%), aux-app을 더하면 약 6,042 MiB(77%), surge pod(704 MiB)까지 약 6,746 MiB(86%)다. 같은 날 node working set은 5,289 MiB(68%)라 aux-app 약 600 MiB(같은 구성인 chat-app의 실측 최대 592 MiB)를 더해도 약 75%로 아래 기준(80%) 안이다. 적용 뒤 실측은 #726에 적는다.

**#774 적용 (medium 자리를 만들어 Tempo를 올림)**: medium 요청 합계가 95%라 OOMKilled가 반복되던 Tempo(아래)를 올릴 자리가 없었다. 그래서 medium의 Envoy Gateway controller·ECK operator·Kafka UI(요청 128·128·64, 운영 7일 최대 93·81·86 MiB)를 large로 옮겼다. 셋 다 저장소가 없고, controller는 proxy와, operator는 Elasticsearch와, Kafka UI는 Kafka와 같은 node가 된다. Envoy controller가 medium에 있으면 medium 장애 중 proxy pod가 다시 뜰 때 설정을 받지 못하는데, 같은 node에 두면 이 경우가 없어진다. large에서는 appearance를 `-Xmx144m`·576 MiB(운영 4일 최대 working set 500·heap 사용 116·full GC 뒤 live 58·heap committed 136~161 MiB, heap이 상한까지 차면 144 + 215 + 123 ≈ 482 MiB, 84%), cert-manager controller·cainjector를 96·96 MiB(7일 최대 39·42 MiB)로 낮췄다. 요청 합계는 large 6,042 → 6,234 MiB(80%, surge pod까지 6,938 MiB, 89%), medium 3,648 → 3,424 MiB(89%)다. large node working set은 2026-11-09 최대 5,648 MiB(72%)에서 옮긴 세 pod 약 +260 MiB로 약 75%를 예상한다. #715(챗봇 ES 색인) 뒤에는 약 79%, Elasticsearch·aux-app이 limit까지 차면 약 84%다. aux-app은 #715 전이라 704 MiB·`-Xmx256m`을 둔다.

**#941 적용 (Kafka limit 700 → 768 MiB)**: 2026-11-14 14:11 KST부터 Kafka 컨테이너 메모리 alert(working set ÷ limit > 95%, 10분)가 울렸다. Kafka의 일별 최대 RSS는 11-08 493 MiB에서 11-14 656 MiB까지 오른 뒤 하루 넘게 그대로였다(working set은 11-15 15:54 KST까지 3시간 최대 678 MiB, limit의 97%). heap을 `-Xms512m -Xmx512m`으로 고정해 두어, GC가 heap을 넓게 쓰면서 RSS가 heap 512에 heap 밖 약 144 MiB를 더한 값까지 찼다가 멈춘 것으로 본다. Kafka에는 JVM 영역별 지표가 없어 추정이다. heap은 그대로 두고 limit만 올렸다. 768 MiB에서는 RSS 고점이 85%, working set 고점이 88%다. 요청 합계는 6,234 → 6,302 MiB(81%, surge pod까지 7,006 MiB, 90%)다. 같은 때 large node working set은 6,174 MiB(79%, 2026-11-15 `kubectl top node`)였다. 아래 "자리가 있는지 보는 기준"(#684)은 `kubectl top node` 시점값으로 보므로 기준 안이다. 다만 하루 최대 6,278 MiB는 80.3%로 기준에 걸쳐 있다. limit만 올린 것이라 node 사용량은 바로 늘지 않는다. Kafka working set이 768 MiB까지 차도 지금보다 약 90 MiB(node의 약 1%p) 더 쓰는 정도다. 재시작 뒤 RSS가 656 MiB를 넘어 계속 오르거나 working set이 691 MiB(768의 90%)를 넘으면, heap 밖이 늘어나는 원인을 따로 본다(#941). 그때 limit을 더 올릴지 heap을 낮출지(예: `-Xmx448m`)를 정한다. large node가 이미 기준 근처라 limit을 더 올릴 자리는 적다.

**#996 적용 (aux-app limit 704 → 832 MiB)**: 2026-11-17 17:07 KST부터 aux-app 컨테이너 메모리가 limit의 95%를 넘어 alert가 울렸다. 기동 8.3시간 pod(`-Xmx256m`)의 working set은 기동 직후 463 MiB에서 약 3시간 동안 올라 686 MiB가 된 뒤, 5시간 동안 686~689 MiB(98%)에 머물렀다. page cache는 14 MiB라 회수할 것이 거의 없다. 오른 시점은 기능이 처음 불린 때와 겹친다. 챗봇 대화 스트림 첫 요청 때 로드된 클래스가 약 1,500개, 검색어 제안 첫 요청 때 약 270개 늘었다. 그 뒤 클래스 수(약 40,400개)와 Metaspace(201~202 MiB)가 멈춰 누수가 아니라 기능이 늘어난 몫으로 본다. 구성은 heap committed 246(상한 256)·heap 외 JVM 영역 304(Metaspace 203·class space 28·code cache 73)·heap 밖 native 약 130 MiB(스레드 138개)다. 7일 동안 11시간 넘게 돈 이전 pod 7개는 539~625 MiB였고, 가장 오래된 코드로 돈 1개(539 MiB, 클래스 약 34,000개)를 빼면 593~625 MiB(클래스 36,500~37,700개, Metaspace 181~188 MiB)였다. heap은 이미 상한이라 더 늘지 않지만 heap 밖에는 상한이 없다. lecture-app k6 부하(#730) 때 늘어난 양(heap 외 JVM 영역 +9, native +52 MiB)을 더하면 약 750 MiB로 704 MiB를 넘는다. 그래서 `-Xmx256m`은 두고 limit을 832 MiB로 올렸다(지금 83%, 부하 추정 90%). `-Xmx224m`으로 낮추는 안은 Tenured 상한(약 149 MiB)이 7일 Tenured 사용 최대 132 MiB의 1.13배라(lecture-app #727 기준 1.5배) 고르지 않았다. 요청 합계는 6,302 → 6,430 MiB(82%, surge pod까지 7,262 MiB, 93%)다. 같은 때 large node working set은 6,485 MiB(83%, `kubectl top node`)로 이미 아래 기준(80%)을 넘었다. 11-13~11-17 KST 하루별 값은 Prometheus의 node root cgroup working set(`container_memory_working_set_bytes{id="/"}`, 1분 간격)으로 쟀다. 최대 6,359~6,774 MiB, 99번째 백분위 6,287~6,654 MiB, 중앙값 6,143~6,325 MiB였고, 최대는 짧은 순간 값이다. 위 #941 단락의 하루 최대 6,278 MiB와는 집계 방법이 다르다. 같은 구간(11-15 00:00~15:54 KST)을 이 방법으로 재면 6,534 MiB다. limit만 올린 것이라 node 사용량은 바로 늘지 않는다. aux-app이 부하로 750 MiB까지 써도 지금보다 약 60 MiB(node의 약 1%p) 더 쓰는 정도다. 아래 기준을 넘은 채 올린 예외이고, 기준은 바꾸지 않는다. 704 MiB에 두면 부하 한 번에 aux-app이 OOMKilled되어 처리 중인 요청과 STOMP 연결이 모두 끊긴다. 반면 aux-app이 832 MiB를 다 채워도 node working set은 지금 값에 약 143 MiB를 더해 85%이고, 11-14 하루 최대(6,774 MiB)에 더해도 88%로 할당 가능 안이다. 그래서 더 가까운 위험인 OOMKilled를 먼저 막았다. large에는 limit을 더 올릴 자리가 없다. 다음에 large에서 무언가를 늘려야 하면 줄일 대상(예: PostgreSQL 512 MiB, 7일 최대 238 MiB)부터 정한다.

사용 가능 메모리를 약 7.6 GiB로 보면 limit 기준으로 약 572 MiB가 넘친다(#996에서 aux-app +128 MiB 전 444 MiB, #941에서 Kafka +68 MiB 전 376 MiB, #774에서 appearance·cert-manager −128, medium에서 옮긴 세 pod +384 MiB 전 120 MiB, #726에서 PostgreSQL −256·member +64 MiB 전 312 MiB, #684에서 search-app 448 MiB를 aux-app 704 MiB로 바꾸기 전 56 MiB, #631 trace로 앱 3개를 64 MiB씩 올리기 전 136 MiB 남음, #608 billing-app 512 MiB 전 200 MiB, #528 전 264 MiB, #532 전 506 MiB). 처음 계획(#684)은 세 앱 limit을 약 −64 MiB씩 줄여 약 136 MiB를 남기는 것이었지만, #694 실측(heap committed 138~150 MiB)으로 `-Xmx` 뒤에도 working set이 줄지 않아 위 #726처럼 member limit을 올렸다. limit 합계가 넘치는 부분은 기록만 하고 자리는 요청 합계로 본다(#684 기준). limit 기준으로는 rolling surge pod 1개(최대 832 MiB, aux-app)를 받을 여유가 없지만, 스케줄러가 보는 요청 합계는 surge pod까지 93%(위 #996)라 surge pod는 뜬다. aux-app은 2026-11-06에 띄웠다(#745). 2026-11-09까지 pod 5개(가장 오래 돈 pod 37.5시간) 중 최대 working set은 320 MiB(704의 45%)이고, heap 사용 64·heap 외 JVM 영역 145·heap 밖 native 87 MiB였다. 챗봇이 ES·OpenAI를 쓰기 전(#715) 값이라 limit은 두고 #715 뒤에 다시 잰다. 다시 잰 값으로 #996에서 832 MiB로 올렸다(위). 2026-11-02 운영 3일 최대 working set은 Elasticsearch 1,273·Kafka 488·appearance 452·member 443·PostgreSQL 144 MiB다. 그래서 large의 앱은 한 번에 하나씩 배포한다(Deploy workflow는 앱마다 rollout을 기다린 뒤 다음 앱을 배포한다). large의 앱은 `maxSurge: 1`, `maxUnavailable: 0`으로 무중단 배포한다. Elasticsearch는 heap만이 아니라 mmap·direct memory를 사용하므로 1.5 GiB limit에서 색인과 hybrid RAG 부하를 다시 측정한다. aux-app은 검색이 쓰는 ES와 같은 node에 둔다.

| t3.medium `app-observe` | 예산 |
| --- | ---: |
| OS | 350 MiB |
| k3s agent + containerd | 400 MiB |
| 모듈 앱 3개: lecture 704 MiB(#461·#480 실측, #579 trace, #727 `-Xmx224m`), customer-support 256 MiB(#609 Native Image, #672 운영 실측), chat 704 MiB(#545 운영 실측, #590 관리 포트, #631 trace, #684 `-Xmx256m`, #1032 `-Xmx192m`) | 1,664 MiB |
| React 정적 서버 | 64 MiB |
| Prometheus 480(server 448·reload 32)·Loki 256·Tempo 256·Grafana 512·Alloy 192(alloy 160·reloader 32) (#372 override·#480·#532·#608·#684·#774 포함) | 1,696 MiB |
| **합계** | **4,174 MiB** |

Envoy Gateway controller·ECK operator·Kafka UI(각 limit 128 MiB)는 #774에서 large로 옮겼다. 위 large 표에 있다.

**#1032 적용 (chat-app `-Xmx256m` → `-Xmx192m`)**: 2026-11-22 13:38 KST부터 chat-app 컨테이너 메모리가 limit 704 MiB의 95%를 넘어 alert가 울렸다. 기동 90시간 pod의 working set은 670 MiB(95.2%)였고, heap committed 247.5(상한)·heap 외 JVM 영역 265(Metaspace 168·code cache 74·class space 23)·heap 밖 native 약 149 MiB(스레드 122개)였다. page cache는 4.5 MiB라 회수할 것이 거의 없다. 누수는 아니다. 앱은 Serial GC로 돌고(limit 704 MiB에서 JVM이 고른 기본값), Tenured에 쓰레기가 시간당 약 2.5 MiB씩 쌓인다. Tenured는 차면 full GC 대신 넓어지다가 상한(170.7 MiB)에 닿은 뒤에야 full GC로 비우고, 비운 뒤에도 넓힌 heap을 돌려주지 않는다. 그래서 working set은 기동 직후 436 MiB에서 heap committed를 따라 올라 기동 약 66시간에 670 MiB가 됐고, 그 뒤 24시간 동안 native·스레드·클래스 수(약 31,550개)와 함께 멈췄다. 14일 동안의 이전 pod 5개는 이틀 안에 다시 배포돼 heap committed 148~195 MiB, working set 515~617 MiB에서 끝났다. 이번 pod가 처음으로 heap이 상한까지 찬 경우다. #684는 상한까지 차도 256 + 238 + 130 ≈ 624 MiB로 보았지만, 기능이 늘어 heap 외 JVM 영역과 native가 커져 실제로는 671 MiB다. 여기에 lecture-app k6 부하(#730) 때 늘어난 양(heap 외 JVM 영역 +9, native +52 MiB)을 더하면 약 731 MiB로 limit을 넘는다. full GC 뒤 live는 14일 pod 6개 모두 61~70 MiB라 `-Xmx256m`은 live의 3.7배다. Serial GC에서 Tenured 사용 최대는 쓰레기가 차오른 높이라 Tenured 상한과 같아진다(이 pod 170.6 MiB). 그래서 lecture-app(#727)·aux-app(#996)의 "Tenured 사용 최대의 1.5배" 대신 appearance(#774)의 live 기준(live가 Tenured 상한의 약 60%)을 쓴다. `-Xmx192m`이면 Tenured 상한이 약 128 MiB이고 live는 그 55%다. 기동 때도 이 안에 든다. 14일 동안 기동부터 잰 pod 5개는 기동 1시간 Tenured 사용 최대가 74~83 MiB였고, 기동 20~30분 안에 돈 full GC(code cache 정리) 뒤 live가 61~62 MiB였다. heap이 상한까지 차도 working set은 약 606~608 MiB(86%)다(heap committed는 `-Xmx` 기준 64, JVM 지표 기준 61.9 MiB 준다). 부하 증가분을 더하면 약 667~669 MiB로 limit 안이지만 alert 기준(668.8 MiB, 95%)에 걸쳐, 그런 부하가 10분 넘게 이어지면 alert가 다시 울릴 수 있다. 부하 때 chat-app의 live는 잰 적이 없다. 배포 뒤 live(`jvm_gc_live_data_size_bytes`)가 Tenured 상한의 70%(약 90 MiB)를 넘거나 OutOfMemoryError로 다시 시작하면(종료 코드 3, "컨테이너 재시작" alert) `-Xmx224m`(heap이 상한까지 차면 약 640 MiB, 91%)으로 올린다. full GC는 평소 승격 속도로 약 45시간에서 약 23시간에 한 번으로 늘고, 한 번에 약 0.3초 걸렸다. limit을 768 MiB로 올리는 안(지금 값으로 87%, 요청 합계 91%)은 medium의 limit 합계가 이미 사용 가능 메모리를 넘어 고르지 않았다. 요청 합계는 3,424 MiB(89%) 그대로다. 최근 7일 node working set 하루 최대는 2,722~2,921 MiB(71~76%)였다. 2026-11-29 운영 결과(#1037, 11-23 12:27 ~ 11-29 20:12 KST, `-Xmx192m` pod 1개, 기동 151.7시간): 재시작 0회이고, heap committed가 상한(185.6 MiB)까지 찬 뒤 working set 최대는 609 MiB(86.5%)로 예상(606~608 MiB)과 같았다. 하루 최대는 기동 4일째부터 596~609 MiB에서 멈췄다. heap 외 JVM 영역 258(Metaspace 165·code cache 71·class space 22)·heap 밖 native 151 MiB(스레드 119개)·클래스 약 30,900개로 이전 pod(265·149~154 MiB)와 비슷하다. full GC는 기동 0.4시간의 code cache 정리 1회와 Tenured가 상한(128 MiB)에 닿아 돈 5회였다. 첫 회는 기동 21.4시간, 그 뒤 간격은 25~44시간이고 한 번에 최대 0.32초였다. full GC 뒤 live는 58.5~65.7 MiB(최대가 Tenured 상한의 약 51%)라 `-Xmx224m`으로 올릴 기준(약 90 MiB)에 닿지 않아 `-Xmx192m`을 그대로 둔다. 같은 6일 동안 medium node working set 하루 최대는 2,678~2,876 MiB(70~75%)였다. 부하 때 live는 여전히 재지 않았다.

사용 가능 메모리를 약 3.7 GiB로 보면 limit 기준으로 **약 0.38 GiB가 넘친다**(#774에서 세 pod −384·Tempo +96 MiB 전 0.66 GiB, #684 chat-app 704·Prometheus server 448 MiB 반영 전 0.53 GiB, #672 customer-support-app native 256 MiB 반영 전 0.72 GiB, #631 chat-app 640 MiB 반영 전 0.66 GiB, #579 lecture-app 704 MiB 반영 전 0.59 GiB, #608 Grafana 512 MiB 반영 전 0.53 GiB, #590 chat-app 576 MiB 반영 전 0.47 GiB). #532에서 운영 3일 최대 working set으로 다시 맞췄다. ECK operator(최대 48 MiB)를 256→128 MiB로 줄이고, limit에 붙은 Grafana(최대 374 MiB, 97%)와 Tempo(최대 115 MiB, 90%)를 448·160 MiB로 올리고, cert-manager와 Sealed Secrets를 large로 옮겨 약 1.1 GiB에서 줄었다. 넘치는 만큼은 모든 pod가 동시에 limit까지 쓸 때만 문제가 된다. 2026-11-02 운영 실측으로는 OS·k3s agent가 약 610 MiB, pod 최대 working set 합계가 chat-app(기동 25분 뒤 실측 430 MiB)을 더해 약 2.67 GiB라 약 0.53 GiB가 남는다. chat-app을 띄운 뒤 node working set(`kubectl top node`)은 2,757 MiB(71%)였다. 스케줄러가 보는 요청 합계는 chat-app 576 MiB(#590)로 할당 가능 3,832 MiB의 약 92%(3,520 MiB)였고, #608에서 Grafana를 512 MiB로 올려 약 94%(3,584 MiB), #579에서 lecture-app을 704 MiB로 올려 약 95%(3,648 MiB), #631에서 chat-app을 640 MiB로 올려 약 97%(3,712 MiB), #672에서 customer-support-app을 native 256 MiB로 낮춰 약 92%(3,520 MiB), #684에서 chat-app을 704 MiB로, Prometheus server를 448 MiB로 올려 약 95%(3,648 MiB), #774에서 Envoy Gateway controller·ECK operator·Kafka UI 요청 320 MiB를 large로 옮기고 Tempo를 256 MiB로 올려 약 89%(3,424 MiB)다(chat-app 512 MiB일 때 3,456 MiB, 90%). 2026-11-04 #684 적용 전 node working set은 2,661 MiB(69%)였다. chat-app은 640 MiB에서 7일 최대 working set 598 MiB(93%)였고, heap 사용 최대 176 MiB에 heap 상한(limit의 60%)이 371 MiB, heap 외 JVM 영역 238 MiB(Metaspace 158), native 약 130 MiB(스레드 118개)라 heap이 상한까지 차면 limit을 넘는 구성이었다. 그래서 limit만 올리지 않고 heap 상한을 `-Xmx256m`으로 고정하고 `MALLOC_ARENA_MAX=2`를 더했다(#610의 첫 적용). Prometheus server는 #443 뒤 앱이 늘며 head series가 1.3만 → 4.3만, 하루 최대 working set이 291 → 320 MiB로 올라 GOMEMLIMIT(limit의 90%, 346 MiB)에 붙어 있었다. 2026-11-06 운영 결과(#694, 2026-11-04 17:49 ~ 11-06 10:06 KST, 704 MiB pod 4개, 가장 오래 돈 pod 18시간): chat-app은 재시작 0회, 최대 working set 592 MiB(84%), heap committed 최대 210 MiB, heap 사용 최대 172 MiB(기동 직후, 평소 약 128 MiB), heap 외 JVM 영역 최대 242 MiB, heap 밖 native 최대 138 MiB였다. 적용 전 598 MiB는 7일 최대(그 pod는 2.7시간 돌았다)라 조건이 같지 않지만, heap committed가 적용 전(213 MiB)과 비슷해 working set도 크게 줄지 않았다. 대신 heap이 상한까지 차도 256 + 242 + 138 ≈ 636 MiB로 limit 안에 든다. 가장 오래 돈 pod는 기동 1시간 565 → 18시간 592 MiB로 올랐고 마지막 10시간은 4 MiB만 늘었다. 2026-11-09에 다시 보니(#730, 11-06 11:34 ~ 11-09 17:00 KST, pod 10개) 가장 오래 돈 pod(43.6시간)는 기동 1시간 503 → 24시간 555 → 43.6시간 566 MiB(80%)였고, 10개 중 최대는 112분 돈 pod의 617 MiB(88%)였다. Prometheus server는 448 MiB에서 25시간 최대 working set 310 MiB(69%, GOMEMLIMIT 403 MiB 아래), head series 최대 2.5만이었다. 같은 구간 node working set은 최대 2,871 MiB(75%)였다. lecture-app은 704 MiB에서 기동 20시간 working set 646 MiB(92%)였고, heap 사용 최대 164 MiB(운영 7일 pod 21개)에 heap 상한(limit의 60%)이 410 MiB, heap 외 JVM 영역 246 MiB(Metaspace 164), native 148 MiB라 chat-app과 같이 heap이 상한까지 차면 limit을 넘는 구성이었다. 그래서 limit은 두고 heap 상한을 `-Xmx224m`으로 고정하고 `MALLOC_ARENA_MAX=2`를 더했다(#727, #610의 두 번째 적용). chat-app처럼 heap 사용 최대의 약 1.5배(256m)로 두면 heap committed(약 244 MiB)가 줄지 않아 working set이 90%를 넘은 채 남는다. 224m은 1.37배이고 Tenured 상한 약 149 MiB가 Tenured 사용 최대 98 MiB(운영 7일 pod 21개)의 약 1.5배다. heap이 상한까지 차도 224 + 246 + 148 ≈ 618 MiB(88%)로 보았다. 주된 효과는 이 상한이고, working set은 heap committed가 224 MiB 이하로 묶이는 만큼(약 20 MiB) 줄어 약 626 MiB(89%)로 예상했다. 634 MiB(90%)를 넘으면 limit 상향과 `-Xmx` 하향 중에서 다시 정하기로 했다. 2026-11-09 운영 결과(#730, 11-06 12:13 ~ 11-09 17:00 KST, `-Xmx224m` pod 11개, 가장 오래 돈 pod 43.6시간): 재시작 0회이고, 부하가 없을 때 최대 working set은 580 MiB(82%), 43.6시간 pod는 564 MiB로 예상(626 MiB)보다 낮았다. heap committed(244 → 208 MiB), native(148 → 126 MiB), heap 외 JVM 영역(246 → 226 MiB)이 모두 줄었다. #690 k6(조회 100 RPS, JFR 기록 포함) 때는 639 MiB(91%), 같은 부하에 PostgreSQL 재생성(#731)이 겹쳐 스레드가 268개로 늘었을 때는 672 MiB(95%)로 90%를 넘었다. 부하 때 heap 사용이 205 MiB(상한 216.6 MiB의 95%)까지 올라 `-Xmx`는 내리지 않는다. 부하 때는 heap 외 JVM 영역(255 MiB)과 native(200 MiB)가 예상(246·148 MiB)보다 커서, heap이 상한까지 찬 실측 최대 216.6 + 255 + 200 ≈ 672 MiB가 예상 618 MiB를 넘었다. 그래도 limit 안이라 limit은 704 MiB로 둔다(사용자 결정). 이 672 MiB는 기동 100분 된 pod의 값이고, 오래 돈 pod에 같은 부하·DB 재시작이 겹친 경우는 재지 않았다. 같은 구간 node working set은 부하가 없는 날 최대 2,741 MiB(72%)였고, k6 부하 때 3,110 MiB(81%)까지 올랐다. customer-support-app native는 2026-11-04 운영 5시간 최대 working set 174 MiB(page cache 포함), RSS 111 MiB, heap 84 MiB였다(`-Xmx128m`, [Native Image](native-image.md)). 2026-11-03 #631 적용 전 node working set은 2,897 MiB(75%), chat-app working set은 541 MiB(576 MiB의 94%)였다. 2026-11-03 #579 적용 전 lecture-app working set은 588 MiB(640 MiB의 92%), node working set은 2,793 MiB(72%)였다. Grafana는 448 MiB에서 운영 7일 최대 418 MiB(93%)로 GOMEMLIMIT(403 MiB)을 넘었다(2026-11-03). 2026-11-03 #590 전 chat-app working set은 433 MiB(512 MiB의 85%), node working set은 2,767 MiB(72%)였다. 이전 값: chat-app 512 MiB 반영 전 약 0.35 GiB, customer-support-app 448 MiB 반영 전 약 1 GiB, lecture-app 640 MiB 반영 전 약 0.6 GiB, #480 관측성 limit 상향 전 약 0.85 GiB. 2026-11-02 운영 customer-support-app은 384Mi limit에서 기동 5분 뒤 RSS 353Mi(92%)였다(#527).

관측성은 처음 600 MiB로 잡았지만 로컬 k3d idle 실측(#373)에서 Grafana 13(258 MiB)과 차트 기본 scrape의 Prometheus(292 MiB)가 그 limit에서 OOMKilled되어 실측에 여유를 더한 값으로 올렸다. #372 로컬 검증에서 Grafana는 384Mi·GOMAXPROCS=2, trace 수신·조회 중 OOMKilled된 Tempo는 128Mi·GOMEMLIMIT=112MiB로 조정했다. 2026-10-30 로컬 cert-manager의 controller 반복 종료와 cainjector OOMKilled를 확인해 각각 50Mi에서 128Mi로 올렸다. Envoy 종료 sidecar 32Mi도 large 예산에 포함한다. 현재 앱 3개는 replicas 0이고 notification-app은 없어 로컬 기동 결과를 목표 8개 앱 전체 예산 충족으로 해석하지 않는다. EC2 전환과 나머지 앱 활성화 전에 Prometheus scrape 범위와 보존 한도 등을 줄여 다시 맞춘다(#343). surge pod를 받을 여유가 없으므로 medium의 앱은 `maxSurge: 0`, `maxUnavailable: 1`로 배포하고 **배포하는 동안 그 앱이 잠깐 멈추는 것을 허용**한다. 알림은 search·ai와 함께 aux-app으로 합쳐 large에 둔다(아래). 관측성에는 별도 backend를 추가하지 않는다.

**aux-app (#684)**: search·ai(고객센터 hybrid RAG)·notification을 JVM 앱 하나로 합친다. JVM 앱은 heap과 상관없이 280~355 MiB를 고정으로 쓰므로([Native Image](native-image.md)) 세 앱을 따로 띄울 자리가 없다. large에 둔다. 검색이 같은 node의 Elasticsearch를 쓰고, 알림 실시간 전달은 Redis Pub/Sub이라 chat-app과 node가 달라도 된다. 예산 704 MiB는 `-Xmx256m` + heap 밖 약 370 MiB(chat-app 실측) + 여유로 잡은 추정값이라 띄운 뒤 실측으로 고친다. 운영 실측(heap 밖 약 434 MiB)으로 #996에서 832 MiB로 고쳤다(위). medium에 넣으면 요청 합계가 4,352 MiB로 할당 가능 3,832 MiB를 넘고, 아래 medium 후보를 모두 적용해도(약 −416 MiB. #727에서 lecture-app limit을 704로 두어 처음 잡은 −480에서 줄었다) 들어가지 않는다. 앱 개수와 [알림](notification.md)·[검색](search.md) 문서는 aux-app을 만드는 작업에서 고친다.

**자리가 있는지 보는 기준 (#684)**: 요청 합계가 할당 가능 안이고 node working set(`kubectl top node`)이 80% 이하면 자리가 있다고 본다. 위 표의 limit + OS 합계가 사용 가능 메모리를 넘는 부분은 기록만 한다.

**줄일 수 있는 후보 (2026-11-04 운영 7일 최대 working set, #684)**: large 후보는 aux-app을 띄우기 전에 적용했다(#726, 위). medium 후보는 자리가 더 필요할 때 고른다.

| node | 대상 | 지금 (MiB) | 7일 최대 (MiB, 2026-11-04 기준) | 후보 |
| --- | --- | ---: | ---: | --- |
| large | PostgreSQL | 512 (#726, 전 768) | 251 | #726에서 512, `effective_cache_size` 384 → 256MB로 적용했다(pod가 다시 떠 앱 DB 연결이 잠깐 끊긴다) |
| large | member·appearance·billing | 640·576·576 (#726·#774, 전 576·640·576) | 489·510·458 | #774에서 appearance를 `-Xmx144m`·576으로 낮췄다(위). #726에서 `-Xmx160m`·`-Xmx176m`·`-Xmx160m`과 `MALLOC_ARENA_MAX=2`를 적용했다. 처음에는 앱마다 약 −64로 잡았지만, 기동 18시간 working set이 511·500·468이고 heap committed가 138·150·140이라 `-Xmx`로 줄어드는 양이 작다(chat-app도 `-Xmx` 뒤 working set이 크게 줄지 않았다, #694). member는 heap 상한까지 차면 576의 96%라 640으로 올렸다 |
| medium → large | Kafka UI | request 64·limit 128 | 86 | #774에서 large로 옮겼다 |
| medium → large | ECK operator | 128 | 55 | #774에서 large로 옮겼다. 2026-11-09 기준 7일 최대가 81(128의 63%)이라 128은 둔다 |
| medium → large | Envoy Gateway controller | 128 | 71 | #774에서 large로 옮겼다. 2026-11-09 기준 7일 최대가 93(128의 73%)이라 128은 둔다 |
| large | cert-manager controller·cainjector | 96·96 (#774, 전 128·128) | 39·42 (2026-11-09 기준) | #774에서 낮췄다 |
| medium | React 정적 서버 | 64 | 28 | 32 |
| medium | lecture-app | 704 | 596 | #727에서 `-Xmx224m`을 적용하고 limit은 704로 둔다. 기동 18시간 645(92%)라 640으로는 낮추지 못한다. 기동 18시간 pod는 heap committed 244·사용 144·상한 410이었다. 7일 최대 heap 사용은 2026-11-04 기준 161, 2026-11-06 기준 164다. 적용 뒤(#730) 부하 없을 때 최대 580(82%), k6 100 RPS 639(91%, JFR 포함), DB 재시작이 겹친 부하 672(95%)라 낮추지 못하고, 실측 최대 672가 704 안이라 올리지도 않는다(오래 돈 pod에 같은 부하·DB 재시작이 겹친 경우는 재지 않았다) |
| medium | customer-support-app | 256 | 174 | 192. 256 MiB·`-Xmx128m` 약 17시간 최대 working set 123·RSS 80·heap 52(2026-11-05) |

2026-11-05에는 오래 돈 pod가 위 7일 최대를 넘었다(#699). 둘 다 로그를 JSON으로 바꾸기(#582) 전 pod다. lecture-app은 기동 약 16시간 뒤 610 MiB(704의 87%, 09:42), billing-app은 약 17시간 뒤 463 MiB(576의 80%, 10:14)로, 같은 pod의 기동 90분 값(580·435 MiB)보다 약 30 MiB 높았다. JSON으로 바꾼 pod는 같은 날 가장 오래 돈 것이 약 5시간이라 아직 비교하지 못했다. #610에서 `-Xmx`와 limit 후보를 정할 때는 기동 직후가 아니라 오래 돈 pod의 값으로 본다. 2026-11-06에는 JSON으로 바꾼 pod가 기동 약 18시간 뒤 lecture-app 645 MiB(704의 92%), member-app 511 MiB(576의 89%), billing-app 468 MiB(576의 81%), appearance-app 500 MiB(640의 78%)였다(#694). lecture-app은 heap 사용 최대 144 MiB에 상한 410 MiB라 #684 전 chat-app과 같은 구성이므로 #610의 다음 적용 앱으로 정했다(#727). large의 세 앱은 그다음, aux-app을 띄우기 전에 적용했다(#726).

limit에 붙은 쪽도 있다. Tempo는 160 MiB 중 24시간 최대 150 MiB(94%)라 #680(업무 요청 trace 100%) 적용 뒤 다시 잰다. 2026-11-07 오전부터는 기동 약 16초 뒤 OOMKilled가 반복됐다(2026-11-09까지 479회). 2026-11-06 lecture-app k6 부하(trace 100%) 때 생긴 블록(18.6 MB·trace 2.2만 개, 8.7 MB·1만 개)을 compaction하다 죽었다. Tempo 3.1.1은 compaction할 블록을 `max_block_bytes`(기본 100 GB)·`max_compaction_objects`(기본 600만)로만 거르므로 이 규모에서는 compaction 메모리에 상한이 없다. #774에서 256 MiB·`GOMEMLIMIT=218MiB`로 올렸다. 그래도 같은 블록에서 죽으면 compaction 크기 상한(`backend_scheduler.provider.compaction.compaction.max_block_bytes`)을 정한다. 2026-11-18 부하 시험 블록(36 MB 두 개)에서 256 MiB로도 다시 반복되어 상한을 32 MiB로 두었다(#1017, [관측성](observability.md)). Tempo·Alloy 자체 지표는 수집하지 않아 이 OOM을 이틀 동안 알지 못했다(#343).

#480에서 member·lecture 지표와 pod log 수집을 붙이며 로컬 k3d에서 다음 limit을 정했다. 부하 없이 잰 값이다.

| 구성 요소 | 이전 → 지금 | 근거 |
| --- | --- | --- |
| lecture-app | 640 MiB(#461과 같음) | k3d에서도 384·448 MiB에서 기동 중 OOMKilled(Prometheus export를 꺼도 같음). heap 상한 268 MiB에서 heap 231·non-heap 177·JVM 밖 native 약 185 = RSS 593 MiB |
| member-app | 448 → 512 MiB | k3d에서 Prometheus registry를 더한 뒤 OOMKilled. RSS 441 MiB(heap 93·non-heap 173·native 약 175)로 448 MiB에 붙어 있었다. EC2(#461)에서는 registry 없이 448 MiB에서 328 MiB였다 |
| Loki | 128 → 256 MiB | pod log 수집을 시작하자 GOMEMLIMIT(limit의 85%)에 걸려 GC가 CPU 15 core를 쓰고 ring이 unhealthy가 됐다. 올린 뒤 183 MiB |
| Alloy / config-reloader | 104 / 16 → 160 / 32 MiB | reloader가 16 MiB에서 OOMKilled 반복. log pipeline을 더한 뒤 96 / 30 MiB |

Prometheus server 컨테이너는 두 앱을 수집한 뒤 291 → 332 MiB(limit 384 MiB, reload sidecar 제외)다. 앱 series는 member 179·lecture 380개다. k3d의 JVM은 CPU를 18개로 보지만 `-XX:ActiveProcessorCount=2`로 EC2와 맞춰도 lecture-app은 448 MiB에서 기동하지 못했다.

앱 limit은 448 MiB로 시작한다. JVM heap은 limit의 60%(`MaxRAMPercentage=60`)로 둔다. 이후 #610에서 chat(#684)·lecture(#727)·member·appearance·billing(#726)은 heap 상한을 `-Xmx` 고정값으로 바꿨다(위 예산 설명). Native Image 앱(customer-support-app)은 `JAVA_TOOL_OPTIONS`를 읽지 않으므로 heap 상한을 실행 인자 `-Xmx`로 준다([Native Image](native-image.md)). 모든 앱에 `-XX:+ExitOnOutOfMemoryError`를 함께 주어 JVM이 heap·metaspace 등을 할당하지 못해 `OutOfMemoryError`를 던지면 종료 코드 3으로 끝나고 다시 시작한다. Java 코드가 직접 던지는 것(direct buffer 한도 초과 등)은 종료하지 않는다(#854, [관측성](observability.md) "메모리 부족을 받는 경로"). 75%에서는 chat-app이 384 MiB limit에서 OOMKilled됐다(#373 로컬 k3d). 앱별 RSS와 GC를 k6 부하에서 재 보고, 버티는 앱은 384 MiB까지 낮춘다. 그래도 부족하면 notification-app과 search-app은 시연할 때만 띄운다.

2026-10-30 EC2 실측(#461): lecture-app은 384 MiB(Flyway 시작 시점)와 448 MiB(JPA 초기화 시점)에서 기동 중 OOMKilled됐고, 640 MiB에서 떠 약 12분 뒤 536 MiB에서 멈췄다. member-app은 448 MiB에서 328 MiB로 안정됐다. lecture-app manifest와 위 예산 표를 640 MiB로 올렸다.

2026-11-02 EC2 실측(#504): appearance-app은 448 MiB에서 떴지만(Prometheus registry 포함, 노출은 꺼짐) 기동 직후 326 MiB, 3분 뒤 RSS 425 MiB로 한도에 붙었다. member-app과 같은 512 MiB로 올리고 위 예산 표를 고쳤다. 512 MiB에서는 기동 4분 뒤 RSS 414 MiB(81%)였다. heap 상한도 limit의 60%라 268 → 307 MiB로 함께 늘어나므로 부하 뒤 RSS를 다시 잰다. 같은 시각 member-app(512 MiB, registry·노출 포함)은 RSS 364~366 MiB였다. 기동 최대치를 재서 낮출 수 있는지는 #343에서 본다. EC2 instance 상향은 AGENTS.md 8장 범위 밖이라 팀과 운영진에게 먼저 묻는다.

2026-11-02 EC2 실측(#545): chat-app은 384 MiB에서 기동(약 30초)을 마치고 Kafka consumer 두 개가 partition을 받은 직후 OOMKilled됐다(5회 재시작). member·appearance와 같은 512 MiB로 올리고 위 예산 표를 고쳤다. 512 MiB에서는 기동 5분 뒤 working set 404 MiB(79%), 25분 뒤 430 MiB(84%)였다. 아직 부하 없이 잰 값이라 채팅 사용 뒤 다시 잰다. #590에서 지표 노출과 관리 포트(Tomcat 하나 더, 약 +10MB)를 더하며 576 MiB로 올렸다(appearance #528과 같은 기준).

2026-11-02 #528: member·appearance·customer-support의 지표를 관리 포트(8082)로 열며 appearance-app만 576 MiB로 올렸다. 변경 전 운영 working set은 appearance 461/512 MiB(90%), customer-support 374~383/448 MiB(85%), member 398~443/512 MiB(87%)였고, 관리 포트는 Tomcat을 하나 더 띄워 약 +10 MB다(lecture #521 로컬 1회 측정). k3d(`-XX:ActiveProcessorCount=2`)에서는 appearance가 512 MiB에서 기동 직후 OOMKilled됐고 768 MiB에서 10분 working set 570 MiB, customer-support는 448 MiB에서 420 MiB(10분 최대 436 MiB), member는 512 MiB에서 460 MiB였다. 576 MiB로 올린 appearance는 k3d에서 기동 4분 뒤 564 MiB로 떴다. k3d는 JVM 밖 native 메모리가 운영보다 크다(member RSS 중 heap·non-heap committed 밖 부분이 k3d 약 170 MiB, 운영 약 100 MiB). glibc malloc arena가 CPU 수(k3d 18개)를 따르기 때문으로 보지만 확인하지 않았다. 그래서 limit은 운영 실측으로 정했고, member·customer-support는 배포 뒤 working set을 다시 잰다.

### 과거 단일-node 측정 기록

다음 측정값은 t3.large 단일 node 시절의 원자료다. 구성 요소별 request/limit 근거로만 사용하고, 아래 시나리오 합계와 권고를 현재 배치 결정으로 사용하지 않는다.

t3.large는 8 GiB지만 kernel이 일부를 예약하므로 당시 계산은 **사용 가능 약 7.6 GiB**로 두었다.

### 측정값

2026-10-22에 로컬 Docker에서 쟀다.
- 앱: 현재 `dev` 브랜치의 `app.jar`, local profile, 빈 DB.
- 부하: k6 20 VU로 강의 목록 조회·health·OpenAPI 요청을 60~90초. 요청 실패는 0건이었다.
- 앱 JVM 옵션은 dev compose와 같다(`-XX:MaxRAMPercentage=75`).

| 구성 요소 | 대기 | 부하 후 | 비고 |
| --- | --- | --- | --- |
| Spring 앱, 제한 1 GiB | 670 MiB | 904 MiB | cgroup peak 984 MiB. 제한 가까이까지 늘어난다 |
| Spring 앱, 제한 768 MiB | - | 760 MiB | OOM 없음 |
| Spring 앱, 제한 512 MiB | - | 506 MiB | OOM 없음. 시작 7.7초 |
| PostgreSQL 18 | 63 MiB | 65 MiB | 데이터가 거의 없을 때 값 |
| Kafka 4.1 KRaft (heap 512 MiB) | 309 MiB | 315 MiB | Kafka에는 부하 없음 |
| Redis 8.2 | 12 MiB | 11 MiB | |
| Alloy 1.10 | 108 MiB | - | metrics 측정 때 값 |
| Prometheus 3.5 | 42 MiB | - | 3,613 series |
| Loki 3.5 / Tempo 2.8 / Grafana 12.2 | 55 / 33 / 112 MiB | 66 / 34 / 110 MiB | 수집 데이터 없음 |
| Traefik 3.5 | 14 MiB | 16 MiB | route 없음 |

측정에서 얻은 결론은 둘이다.
- **JVM pod는 limit 근처까지 메모리를 쓴다.** 부하가 가벼워도 heap 상한까지 늘어나므로, 예산은 사용량이 아니라 limit으로 잡는다.
- **현재 앱은 512 MiB로도 돈다.** 다만 빈 DB에 가벼운 조회만 한 결과다. Kafka client, Redis client, Spring AI가 들어가면 metaspace와 heap이 늘어나므로 최종 구성에서 다시 잰다.

k3s 자체는 측정하지 않고 공식 resource profiling 값을 쓴다. single-node server(SQLite)와 가벼운 workload에서 k3s와 containerd가 p95 **1,596 MiB**를 썼다. 이 값에는 OS와 pod가 들어가지 않는다([k3s resource profiling](https://docs.k3s.io/reference/resource-profiling)).

참고로 지금 prod compose의 `app`에는 `mem_limit`가 없다. 그래서 JVM 기본값(전체 메모리의 25%, 약 1.9 GiB)까지 heap이 커질 수 있다. 세미 프로젝트 서버에서도 prod 앱이 얼마나 쓰는지 `docker stats`로 확인할 필요가 있다.

### 과거 단일-node 예산

예산은 측정값에 여유를 더한 값이다. JVM은 limit으로 잡는다.

| 구성 요소 | 예산 | 근거 |
| --- | --- | --- |
| OS (Ubuntu, systemd, sshd, SSM agent 등) | 350 MiB | 추정. 서버에서 확인 |
| k3s + containerd | 1,500 MiB | 공식 profiling 1,428~1,596 MiB |
| kube-system pod (CoreDNS, metrics-server, local-path, Traefik) | 100 MiB | Traefik 측정 16 MiB + 추정 |
| edge nginx (+ Docker daemon) | 100 MiB | edge nginx는 2026-10-30에 지웠다(#440). Docker daemon은 서버에 남아 있으며, 지우면 이 행을 뺀다 |
| Kafka (heap 512 MiB) | 700 MiB | heap + non-heap. 측정 315 MiB는 부하 없는 값 |
| Redis | 50 MiB | 측정 11 MiB |
| Alloy / Prometheus / Loki / Tempo / Grafana | 200 / 300 / 150 / 150 / 150 MiB | Prometheus는 수만 series를 가정해 측정값의 약 7배 |
| **공용 platform 소계** | **3,750 MiB (3.7 GiB)** | prod·dev가 함께 쓴다 |
| 환경별 PostgreSQL | 512 MiB (prod) / 256 MiB (dev) | 현재 dev compose limit 512m |
| 환경별 React web (nginx) | 20 MiB | |
| Spring 앱 pod 1개 | limit 768 MiB 또는 512 MiB | |

### 과거 시나리오 A — prod만 단일 EC2에 올린다

prod는 앱 pod 3개, pod limit은 768 MiB다.

| 상태 | 합계 | 7.6 GiB 대비 여유 |
| --- | --- | --- |
| 평상시 | 3,750 + 532 + 768×3 = **6,586 MiB (6.4 GiB)** | 약 1.2 GiB |
| rolling update (surge pod 1개) | 6,586 + 768 = **7,354 MiB (7.2 GiB)** | 약 0.4 GiB |

**들어간다.** 남는 0.4 GiB는 page cache와 kubelet eviction 기준(기본 `memory.available<100Mi`)에 쓰인다. pod limit을 512 MiB로 낮추면 평상시 5.7 GiB, rolling 때 6.2 GiB로 여유가 1.4 GiB 이상이 된다. 앱 기능이 다 들어간 뒤 512 MiB로 버티는지 재 보고 정한다.

### 과거 시나리오 B — prod와 dev를 단일 EC2에 함께 올린다

dev는 앱 pod 1개와 작은 PostgreSQL로 둔다. Kafka·Redis·관측 stack은 prod와 함께 쓴다(topic·key prefix, namespace label로 구분).

| 구성 | 평상시 | rolling update | 판단 |
| --- | --- | --- | --- |
| prod pod 768 × 3, dev pod 768 × 1, dev DB 512 | **7,886 MiB (7.7 GiB)** | 8,654 MiB | **들어가지 않는다** |
| prod pod 768 × 3, dev pod 512 × 1, dev DB 256 | **7,374 MiB (7.2 GiB)** | 8,142 MiB | 평상시만 겨우 들어가고 배포할 수 없다 |
| 모든 pod 512 (prod 3 + dev 1), dev DB 256 | **6,606 MiB (6.5 GiB)** | 7,118 MiB | 들어간다. 단 512 MiB가 최종 기능에서 버티는지가 전제 |
| 위 + Kafka heap 256 MiB | 약 **6.2 GiB** | 약 6.7 GiB | rolling 때도 여유 약 0.9 GiB. PostgreSQL instance는 환경마다 1개를 유지한다([10장](database.md)) |

**pod limit을 512 MiB로 줄이지 않으면 두 환경은 함께 들어가지 않는다.** 함께 올리려면 다음을 모두 받아들여야 한다.
- 모든 Spring pod를 512 MiB로 줄인다. 최종 기능에서 OOM이나 GC 지연이 생기면 바로 넘친다.
- dev에는 replica 1개뿐이라, rolling update 시연은 prod에서만 한다.
- k6 부하 test는 공용 Kafka·DB·관측 stack을 같이 흔든다. prod에 영향이 없는 시간에만 한다.

### 과거 단일-node Elasticsearch 측정 (#234, 9장)

ES 9.1.5를 단일 노드로 띄워 대기 상태만 쟀다. 요청은 보내지 않았다.

| 조건 | 결과 |
| --- | --- |
| heap 512 MiB, 컨테이너 제한 1 GiB | 대기 918 MiB. nori 설치 후 939 MiB(cgroup peak 939 MiB) |
| heap 384 MiB, 컨테이너 제한 768 MiB | cluster green, OOM 없음, 766 MiB(제한까지 채움) |

ES도 JVM처럼 제한까지 메모리를 채운다. heap 밖에 Lucene의 mmap과 direct memory를 쓰기 때문이다. 그래서 예산은 제한값으로 잡는다. 권장은 1 GiB(heap 512 MiB)이고, 최소는 768 MiB(heap 384 MiB)다. 768 MiB는 대기 상태만 확인한 값이라 색인·검색 부하에서 다시 잰다. ES 공식 문서도 heap을 컨테이너 메모리의 50% 이하로 두라고 한다([JVM settings](https://www.elastic.co/docs/reference/elasticsearch/jvm-settings)).

| 시나리오 | ES | 평상시 | rolling update | 판단 |
| --- | --- | --- | --- | --- |
| A, pod 768 MiB | 1,024 | 7,610 MiB (7.4 GiB) | 8,378 MiB | **들어가지 않는다** |
| A, pod 512 MiB | 1,024 | 6,842 MiB (6.7 GiB) | 7,354 MiB (7.2 GiB) | 들어간다. rolling 때 여유 약 0.4 GiB |
| A, pod 512 MiB | 768 | 6,586 MiB (6.4 GiB) | 7,098 MiB (6.9 GiB) | 들어간다. 여유 약 0.7 GiB |
| B 최소 구성(위 마지막 행) | 1,024 | 7,380 MiB (7.2 GiB) | 7,892 MiB | **들어가지 않는다** |
| B 최소 구성 | 768 | 7,124 MiB (7.0 GiB) | 7,636 MiB (7.5 GiB) | 여유 약 0.1 GiB. 사실상 불가 |

이 결과는 Elasticsearch가 단일 t3.large의 다른 workload와 경쟁했을 때의 기준선이다. 현재 2노드에서는 Elasticsearch를 large에 두고 application·관측성 일부를 medium으로 분리하므로 위 합계를 그대로 적용하지 않는다.

Elasticsearch는 검색과 RAG만 담당한다. logs·metrics·traces를 Elasticsearch에 넣지 않아 검색 index와 telemetry ingest가 heap·CPU·disk를 경쟁하지 않게 한다.

### 현재 권고

**EC2 k3s에는 prod 한 벌만 두고 dev 브랜치를 배포한다(#559). dev 서버는 없애고, 개발 확인은 로컬과 PR k3d에서 한다.** 모듈 앱 7개와 React 정적 서버(`web`)는 위 예산 표대로 두 node에 나눈다.

dev 서버는 2026-10-30에 지웠다(#440). 프론트가 dev 서버로 API를 확인하던 경로(#332)도 없어졌으므로 로컬 확인 방법을 프론트와 합의한다. 로컬에서는 BE 앱을 compose나 k3d로 띄우고, 역할별 테스트 계정 로그인은 local profile에서만 켠다. 서버에 올리기 전에 `free -m`, `kubectl top`과 선택한 관측성 UI의 node memory로 이 표를 실측값으로 바꾼다.

CPU는 2 vCPU의 standard credit이다. JVM pod 여러 개가 동시에 시작하면 credit을 소모하고 시작이 느려진다. node 재시작 때는 앱 4개가 한꺼번에 뜨므로 startupProbe 여유를 넉넉히 둔다.

large의 50 GB에는 container image, PostgreSQL, Kafka log와 Elasticsearch 검색/RAG index가 들어간다. medium의 50 GB에는 application image와 Prometheus·Loki·Tempo data가 들어간다. 각 저장소에 크기·기간 retention을 둔다. Compose는 지웠지만 Docker에 남은 image가 containerd와 별도로 디스크를 쓰므로 node별 디스크 여유를 먼저 확인한다.

## EC2 운영 방식

- **진입점**: nginx는 쓰지 않는다. Envoy Gateway가 유일한 진입점이다. Envoy proxy Service는 `LoadBalancer`이고, k3s 내장 ServiceLB가 node의 80·443을 Envoy로 연결한다. ServiceLB는 large에만 `svccontroller.k3s.cattle.io/enablelb=true` label을 붙여 large에서만 켠다. 이 label이 붙은 node가 하나도 없으면 모든 node가 후보가 된다([k3s networking 문서](https://docs.k3s.io/networking/networking-services)). Envoy proxy Service는 `externalTrafficPolicy: Local`로 두어 Envoy가 실제 client IP를 보게 한다. DNS와 80·443 security group이 large EIP만 가리키기 때문이다. medium의 앱에는 Envoy가 cluster 내부 Service로 보낸다.
  - 첫 설치(2026-10-28) 때는 Compose의 edge nginx가 80·443을 써서 servicelb를 끄고 k3s 기본 Traefik을 켜 두었다. svclb의 hostPort DNAT가 edge nginx보다 먼저 80·443을 가로챘기 때문이다([k3s 설치](../../deploy/aws-k3s.md#k3s-설치)). 2026-10-30 edge nginx를 멈춘 뒤 servicelb를 켜고 Traefik을 껐고(#372), 같은 날 edge nginx를 지웠다(#440, [전환 순서](../../deploy/aws-k3s.md#전환-순서)).
- **TLS**: cert-manager(공식 Helm 차트)가 Let's Encrypt에서 prod 도메인 인증서를 Gateway API HTTP-01 solver로 발급·갱신한다. 기존 edge nginx 옆의 certbot을 대신했다(2026-10-30).
- **cluster API**: 6443은 같은 node security group에서 medium → large를 허용하고, 사람은 kubectl을 쓰는 사람의 IP만 `/32`로 허용해 EIP로 직접 접근한다([로컬 kubectl 접근](../../deploy/aws-k3s.md#로컬-kubectl-접근)). 배포는 GitHub Actions → OIDC로 받은 IAM role → SSM Run Command → large에서 `kubectl apply -k`와 `rollout status`, 실패 시 `rollout undo`로 한다([운영 앱 배포](../../deploy/k8s.md#운영-앱-배포)).
- **namespace**: `hapbang-prod`(모듈 앱·React), `hapbang-platform`(PostgreSQL·Kafka·Redis·Elasticsearch·관측성)과 Envoy Gateway·cert-manager·ECK operator의 system namespace를 둔다. dev namespace는 두지 않는다.
- **S3 권한**: 모듈 앱이 어느 node에 배치돼도 S3를 호출할 수 있도록 두 EC2에 같은 instance role과 IMDSv2 hop limit 2를 적용한다. pod별 IAM 권한 분리(EKS IRSA·Pod Identity)는 EKS 기능이라 쓸 수 없으므로 **node의 pod가 같은 S3 권한을 공유한다**는 한계를 문서에 남기고, NetworkPolicy로 앱 pod 외에는 metadata endpoint(169.254.169.254)로 나가지 못하게 막는다.
- **이미지**: GHCR private image를 `imagePullSecret`으로 받는다. 태그는 지금처럼 `sha-<커밋>`을 고정해 쓴다.
- **자동 중지**: 매일 18:00 instance 중지는 node shutdown이다. kubelet graceful node shutdown(`shutdownGracePeriod`, `shutdownGracePeriodCriticalPods`)은 kubelet CLI 플래그가 없으므로 k3s의 kubelet drop-in 설정 파일로 두고, Ubuntu logind의 `InhibitDelayMaxSec`도 함께 올린다(설정은 [AWS 2노드 k3s 배치](../../deploy/aws-k3s.md#k3s-설치)). 이 설정이 없으면 pod는 [4장](graceful-shutdown.md#종료-계약과-순서)의 종료 순서를 밟지 못하고 끝날 수 있다([Kubernetes node shutdown](https://kubernetes.io/docs/concepts/cluster-administration/node-shutdown/)). instance 중지 때 OS가 실제로 기다려 주는 시간 안에 drain이 끝나는지 실측한다.

## workload 구성

- 모듈 앱 7개(`member-app`, `billing-app`, `appearance-app`, `lecture-app`, `chat-app`, `customer-support-app`, `auxiliary-app`): 검색·챗봇·알림은 `auxiliary-app` 하나에 모듈로 둔다(#684, #714). 앱마다 Deployment 1개, replica 1개. node 배치는 위 자원 예산 표를 따른다.
- React 정적 서버: FE 레포의 이미지를 그대로 pod로 띄운다. 이미지 안의 정적 서버도 nginx에서 static-web-server로 바꾼다(prgrms-be-adv-devcourse/beadv8_8_LMS_FE#126).
- PostgreSQL, Kafka, Redis, Elasticsearch: StatefulSet과 large의 local-path volume. `core-data` required node affinity를 사용하며 medium으로 volume이 이동한다고 가정하지 않는다.
- Envoy Gateway: proxy와 controller 모두 large. ECK operator·Kafka UI도 large(#774), cert-manager와 Sealed Secrets controller도 large(#532). 모두 medium 메모리 예산 때문에 옮겼다.
- observability stack: `hapbang-platform` namespace에서 prod를 관측한다. 로컬·PR k3d 결과는 테스트 artifact로 남긴다.

replica가 1개라서 large의 앱은 새 pod가 ready가 된 뒤 기존 pod를 내리는 `maxSurge: 1`, `maxUnavailable: 0`으로 배포한다. medium의 앱은 surge 여유가 없어 `maxSurge: 0`, `maxUnavailable: 1`로 배포하고 잠깐 멈추는 것을 허용한다. `maxSurge`를 생략하면 기본값 25%가 1로 올림되어 surge pod가 생기므로 반드시 0으로 적는다. node가 멈추면 그 node의 앱은 node가 다시 뜰 때까지 멈춘다. 앱별 replica를 늘리는 것은 시연할 때만 하고, 그 전에 node 여유를 확인한다.

## manifest 관리 — Kustomize와 Helm

우리가 만든 앱과 직접 쓰는 workload는 평문 YAML로 두고 Kustomize로 환경별 차이만 덮어쓴다(`kubectl apply -k`). 잘 관리되는 공식·준공식 차트가 있는 component만 Helm으로 설치한다. Helm CLI는 쓰지 않고, k3s 내장 helm-controller의 `HelmChart` resource(`valuesContent`)를 manifest로 커밋한다.

앱 manifest는 앱마다 `apps/<앱>/k8s/`에 Dockerfile과 함께 둔다(#373). 모노레포지만 모듈을 그대로 서비스로 떼어낼 수 있어야 하므로(AGENTS.md 3장) 앱 디렉터리만으로 빌드·배포할 수 있게 하고, 루트 `k8s/`를 참조하지 않는다. 루트 `k8s/`에는 앱들이 함께 쓰는 인프라만 둔다.

```text
apps/<앱>/
  Dockerfile
  k8s/           hapbang-prod: Deployment, Service, ConfigMap(<앱>-config)
    base/
    overlays/    local(k3d), prod(이미지 태그, SealedSecret <앱>-secrets)
k8s/
  cluster/       namespace, Retain StorageClass, HelmChart(ECK operator·Sealed Secrets)
  gateway/       단계별 HelmChart(Envoy·cert-manager), Gateway·인증서·공용 정책, local/prod overlay
  components/    Kustomize Component: platform의 core-data required affinity
  platform/      hapbang-platform: PostgreSQL(HelmChart), Kafka·Redis(직접 manifest), Elasticsearch(ECK CR·nori init container), 관측성(HelmChart)
    base/
    overlays/    local(k3d), prod
```

공용 Gateway·TLS·IMDS 차단 정책은 `k8s/gateway/`, 앱별 HTTPRoute·SecurityPolicy·NetworkPolicy는 `apps/<앱>/k8s/base/`에 둔다(#372). React 정적 서버는 `web:80` Service로 #374에서 배포한다.

CI 자동 배포는 앱마다 `apps/<앱>/k8s/overlays/prod`만 적용한다. `cluster/`와 `platform/`은 자주 바뀌지 않고 잘못 건드리면 데이터가 위험하므로 수동으로만 적용한다. 그래서 앱 배포·롤백이 PostgreSQL 같은 stateful workload를 건드리지 않는다.

| 대상 | 설치 방식 | 이유 |
| --- | --- | --- |
| Envoy Gateway | 공식 Helm 차트 | Envoy 프로젝트가 직접 관리한다 |
| cert-manager | 공식 Helm 차트 | CNCF Graduated |
| Elasticsearch | ECK operator(Elastic 공식 Helm 차트) + Elasticsearch CR | ES 9.x를 지원하면서 관리가 이어지는 유일한 경로다. 예전 `elastic/helm-charts`는 2023년에 보관(archived)됐고 9.x 차트가 없다. nori는 커스텀 이미지를 `spec.image`로 지정한다. ECK의 ES 기본 메모리 2Gi는 1.5Gi로, operator limit 1Gi는 256Mi로 낮춘다. ECK 자체는 Elastic License 2.0이며 자체 운영에는 제한이 없다 |
| PostgreSQL | CloudPirates `postgres` 차트 | 공식 `postgres` 이미지를 쓰는 일반 차트다. CloudNativePG(CNCF)는 instance가 1개라 failover를 쓸 수 없고 S3 백업도 범위 밖이라 operator 비용만 남는다 |
| 관측성 | prometheus-community `prometheus`, grafana-community `loki`·`tempo`·`grafana`, grafana `alloy` 차트 | 설정이 복잡해 차트의 이득이 크다. Loki·Tempo·Grafana의 OSS 차트는 2026년에 grafana 저장소에서 grafana-community로 옮겨졌다(각 차트 README). Prometheus는 부속 component가 예산에 없어 kube-prometheus-stack이 아니라 단독 차트를 쓴다 |
| Sealed Secrets | bitnami `sealed-secrets` 차트 (#373) | prod Secret을 암호화해 레포에 커밋한다. 서버에서 `kubectl create secret`으로 손으로 만들면 manifest와 서버 상태가 갈라진다. Bitnami 카탈로그 변경(`bitnamilegacy`) 대상이 아니다([공지](https://github.com/bitnami/containers/issues/83267)) |
| Kafka | StatefulSet 직접 작성(`apache/kafka`, single-node KRaft) | Apache 공식 차트가 없다. Strimzi operator는 기본 384Mi를 상시로 쓴다 |
| Redis | StatefulSet 직접 작성(`redis:8`, AOF + PVC) | Redis Ltd의 OSS용 공식 차트가 없다. OT redis-operator는 기본 500Mi로 Redis 예산(64 MiB)보다 크다 |

Bitnami 차트는 쓰지 않는다. 2025년 8월부터 버전별 무료 이미지가 `bitnamilegacy`로 옮겨져 보안 패치가 나오지 않는다. 모든 차트는 버전을 고정하고 resource·node affinity·retention을 values에 적는다.

앱 base(`apps/<앱>/k8s/base`)에 둘 것:
- Deployment, Service, `HTTPRoute`(모듈 경로별), `SecurityPolicy`
- startup/readiness/liveness probe, resource request/limit
- ConfigMap. Secret(JWT 개인 키, DB 계정, 내부 API key)은 앱마다 하나(`<앱>-secrets`)이고 평문으로 커밋하지 않는다. prod는 SealedSecret으로 암호화해 prod overlay에 커밋하고, local overlay는 가짜 값을 쓴다(#373)
- graceful shutdown([4장](graceful-shutdown.md))
- NetworkPolicy: 앱의 외부 API 포트는 Envoy만, 내부 API는 앱끼리만, metadata endpoint는 S3를 쓰는 앱만. 앱이 `X-User-*` 헤더를 믿으므로 이것이 헤더 위조를 막는 마지막 방어선이다. k3s 내장 network policy controller가 실제로 막는지 아래 완료 증거로 확인한다
- migration Job 또는 단일 migration 실행 전략
- 앱별 Kafka·Redis·PostgreSQL·ES endpoint와 member-app JWKS 주소 주입

overlay에서 바꿀 것: image tag(`kustomize edit set image`), resource limit, 환경별 ConfigMap 값. local overlay도 node affinity를 그대로 쓴다. 로컬 k3d를 EC2와 같은 2노드로 띄워 node별 예산을 확인하기 때문이다(#373).

배포와 롤백은 kubectl로 한다.
1. `kubectl apply -k apps/<앱>/k8s/overlays/prod`
2. `kubectl rollout status --timeout`으로 새 pod가 준비되기를 기다린다.
3. 실패하면 `kubectl rollout undo`로 Deployment를 직전 revision으로 되돌리고 배포를 실패로 표시한다.

Kustomize로 관리하는 앱에는 release 단위 롤백이 없다. 그래서 ConfigMap 변경은 이름에 hash가 붙는 `configMapGenerator`로 만든다. 그러면 `rollout undo`가 이전 ConfigMap까지 함께 되돌린다.

## CI 검증

- 지금(#488 이후): PR에서 바뀐 앱만 앱마다 러너 하나(matrix)에서 `check bootJar`와 이미지 빌드(push 안 함)를 실행하고, 구조 검사·common 테스트와 manifest 검사(`manifests`)는 따로 돈다. 필수 체크 `verify`는 이 결과를 모은다(`manifests`는 #792부터). 앱이 8개가 된 뒤 판단하기로 했던 matrix 전환(#374)을, 문서만 바꾼 PR도 9분 넘게 걸려 6개에서 앞당겼다([조사](../pr-ci-changed-apps-research.md)).
- 배포(#374, #559): dev push 때 이미지가 없는 앱을 발행하고(`publish.yml`), 이어서 `deploy.yml`이 바뀐 앱만 prod에 배포한다. main에는 서버가 없다. 절차는 [운영 앱 배포](../../deploy/k8s.md#운영-앱-배포).
- manifest(#373): `manifests` job이 `kubectl kustomize`로 overlay별 rendering → kubeconform `-strict`로 Kubernetes·CRD schema 검사. 필수 체크 `verify`가 결과를 모으므로 실패하면 병합할 수 없다(#792)
- PR(앱이 모두 단독 기동한 뒤): k3d cluster 생성 → 앱마다 `kubectl apply -k apps/<앱>/k8s/overlays/local` → migration → smoke/E2E → cluster 삭제
- PR: 앱 사이 JWT 헤더 인증·WebSocket·Kafka·Redis 흐름 검증
- prod k3s: dev push마다 바뀐 앱의 dev image를 앱마다 `kubectl apply -k` → `rollout status` → 실패 시 `rollout undo`
- EC2: rolling update 중 HTTP 요청과 WebSocket 재연결 결과 기록
- EC2: 자원 사용량(`kubectl top`)이 예산 안인지 배포 후 기록
