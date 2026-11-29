package com.hapbang.lecture.out;

import com.hapbang.lecture.domain.LectureOrder;
import com.hapbang.lecture.domain.OrderItem;
import com.hapbang.lecture.domain.OrderItemStatus;
import com.hapbang.shared.lecture.domain.LectureEarningStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

public interface LectureOrderRepository extends JpaRepository<LectureOrder, Long> {

    /**
     * 보유 중인 항목 상태 (D5, D69 (4)). 같은 강의를 다시 살 수 없다. 부분 유일 인덱스 {@code uk_order_item_buyer_lecture_owned}의
     * 조건과 같다
     */
    Set<OrderItemStatus> HELD_STATUSES = Arrays.stream(OrderItemStatus.values())
            .filter(OrderItemStatus::isHeld)
            .collect(Collectors.toUnmodifiableSet());

    /** 시청 가능한 항목 상태 (D69 (4)). 보유와 달리 결제가 끝나지 않은 항목은 빠진다 */
    Set<OrderItemStatus> VIEWABLE_STATUSES = Arrays.stream(OrderItemStatus.values())
            .filter(OrderItemStatus::isViewable)
            .collect(Collectors.toUnmodifiableSet());

    /** 팔린 항목(결제가 끝난 항목). 판매 내역·판매 수익은 결제가 끝나지 않은 항목을 뺀다 (D58 (8), D69 (3)) */
    String SOLD = "i.status not in (com.hapbang.lecture.domain.OrderItemStatus.HOLD_PENDING, "
            + "com.hapbang.lecture.domain.OrderItemStatus.HOLD_COMPENSATING, "
            + "com.hapbang.lecture.domain.OrderItemStatus.HOLD_FAILED)";

    // 판매 수익 분류 조건 (#300). 상태와 상태 변경 시각이 같은 조건을 같은 순서로 쓴다
    String EARNING_ON_HOLD = "i.objectionStatus = com.hapbang.lecture.domain.ObjectionStatus.FILED";
    String EARNING_PURCHASED = "i.status = com.hapbang.lecture.domain.OrderItemStatus.PURCHASED";
    String EARNING_FAILED = "i.status = com.hapbang.lecture.domain.OrderItemStatus.PAYOUT_PENDING "
            + "and exists (select 1 from LectureHpTask t where t.orderItemId = i.id "
            + "and t.purpose = com.hapbang.lecture.domain.LectureHpTaskPurpose.PAYOUT "
            + "and t.status = com.hapbang.lecture.domain.LectureHpTaskStatus.DEAD)";
    String EARNING_DUE = "(i.status = com.hapbang.lecture.domain.OrderItemStatus.PAYOUT_PENDING "
            + "or i.status = com.hapbang.lecture.domain.OrderItemStatus.CONFIRMED and i.payoutScheduledAt <= :now)";
    String EARNING_CONFIRMED = "i.status = com.hapbang.lecture.domain.OrderItemStatus.CONFIRMED";
    String EARNING_PAID_OUT = "i.status = com.hapbang.lecture.domain.OrderItemStatus.PAID_OUT";

    /**
     * 판매 수익 상태 (#300). 요약·목록·필터가 모두 이 식 하나로 분류한다. 위에서부터 먼저 맞는 조건을 쓴다.
     * 이의 제기 접수 중이면 구매 확정 전후와 관계없이 지급 중단(구매 취소도 막힌다, D44), 지급 작업이 {@code DEAD}면 실패다.
     * 처리 중은 지급 처리 중이거나, 01:00 배치가 아직 선점하지 않은 지급 대상({@link #findPayoutDueItemIds})이다.
     * 재시도 중인 작업은 자동으로 다시 시도하므로 처리 중이다 (D70 (3)).
     * 구매 취소·반환은 처리 중을 포함해 모두 {@code CANCELED}다(반환은 거절될 수 없다). Hibernate가 매핑하지 않은 enum은 식의 결과로 쓸 수 없어
     * {@link LectureEarningStatus} 상수 이름 문자열을 낸다
     */
    String EARNING_STATUS = "case "
            + "when " + EARNING_ON_HOLD + " then 'ON_HOLD' "
            + "when " + EARNING_PURCHASED
            + " then 'CONFIRMATION_PENDING' "
            + "when " + EARNING_FAILED + " then 'FAILED' "
            + "when " + EARNING_DUE + " then 'PROCESSING' "
            + "when " + EARNING_CONFIRMED + " then 'SCHEDULED' "
            + "when " + EARNING_PAID_OUT + " then 'COMPLETED' "
            + "else 'CANCELED' end";

    /**
     * 판매 수익 상태가 바뀐 시각 (#300). {@link #EARNING_STATUS}와 같은 순서다. 이의 제기가 기각되면 그 시각부터 원래 상태다.
     * 이의 제기 철회와 지급 작업의 관리자 재시도는 시각이 남지 않아 이전 시각 그대로다. 실패는 지급 작업의 마지막 실패 시각,
     * 반환 처리 중은 그 반환 작업의 등록 시각이다 (D70 (3))
     */
    String EARNING_STATUS_UPDATED_AT = "case "
            + "when " + EARNING_ON_HOLD + " then i.objectionFiledAt "
            + "when " + EARNING_PURCHASED + " then greatest(i.purchasedAt, coalesce(i.objectionResolvedAt, i.purchasedAt)) "
            + "when " + EARNING_FAILED + " then (select max(t.lastFailedAt) from LectureHpTask t "
            + "where t.orderItemId = i.id and t.purpose = com.hapbang.lecture.domain.LectureHpTaskPurpose.PAYOUT) "
            + "when " + EARNING_DUE
            + " then greatest(i.payoutScheduledAt, coalesce(i.objectionResolvedAt, i.payoutScheduledAt)) "
            + "when " + EARNING_CONFIRMED + " then greatest(i.confirmedAt, coalesce(i.objectionResolvedAt, i.confirmedAt)) "
            + "when " + EARNING_PAID_OUT + " then i.paidOutAt "
            + "else coalesce(i.canceledAt, i.returnedAt, (select max(t.createdAt) from LectureHpTask t "
            + "where t.orderItemId = i.id and t.purpose in (com.hapbang.lecture.domain.LectureHpTaskPurpose.CANCEL, "
            + "com.hapbang.lecture.domain.LectureHpTaskPurpose.RETURN))) end";

    /** 아직 지급하지 않은 판매 수익 상태. 요약은 이 상태만 합한다 */
    Set<LectureEarningStatus> UNPAID_EARNING_STATUSES = Arrays.stream(LectureEarningStatus.values())
            .filter(LectureEarningStatus::isUnpaid)
            .collect(Collectors.toUnmodifiableSet());

    /** 구매자 본인의 주문. 남의 주문은 없는 주문과 같게 본다 (D32) */
    Optional<LectureOrder> findByIdAndBuyerUserId(Long id, Long buyerUserId);

    Page<LectureOrder> findByBuyerUserId(Long buyerUserId, Pageable pageable);

    /**
     * 구매자 본인의 주문을 행 잠금으로 읽는다. 주문을 닫을 수 있는 변경(구매 취소)이 같은 주문의 다른 변경을 기다리게 해,
     * 앞 변경이 커밋한 항목 상태를 보고 마지막 항목인지 판정한다. 항목은 잠근 뒤에 읽어야 하므로 함께 읽지 않는다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select o from LectureOrder o
            where o.id = :id
              and o.buyerUserId = :buyerUserId
            """)
    Optional<LectureOrder> findForUpdate(
            @Param("id") Long id,
            @Param("buyerUserId") Long buyerUserId
    );

    /**
     * 주문을 행 잠금으로 읽는다. 구매자를 모르는 변경(이의 제기 인정)이 주문을 닫을 수 있을 때 쓴다 (D46).
     * 항목은 잠근 뒤에 읽어야 하므로 함께 읽지 않는다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from LectureOrder o where o.id = :id")
    Optional<LectureOrder> findForUpdateById(@Param("id") Long id);

    /**
     * 구매 동기화 내부 API(#712): {@code afterId}보다 큰 주문 항목을 ID 오름차순으로 {@code limit}개. 모든 상태를 싣는다.
     * 주문 시각을 실으므로 주문을 함께 읽는다(항목마다 따로 읽지 않음)
     */
    @Query("select i from OrderItem i join fetch i.order where i.id > :afterId order by i.id")
    List<OrderItem> findSyncPurchases(@Param("afterId") long afterId, Limit limit);

    /** 구매자 본인의 주문 항목인지. 항목을 영속성 컨텍스트에 올리지 않는다 */
    @Query("select count(i) > 0 from OrderItem i where i.id = :orderItemId and i.buyerUserId = :buyerUserId")
    boolean existsItemOfBuyer(@Param("orderItemId") Long orderItemId, @Param("buyerUserId") Long buyerUserId);

    /** 주문 항목의 지금 상태. 리뷰의 평점 반영 여부를 정할 때 쓴다 (#712) */
    @Query("select i.status from OrderItem i where i.id = :id")
    Optional<OrderItemStatus> findStatusById(@Param("id") Long id);

    /** 주문 항목들과 그 주문 ID. 서비스 간 HP 대사가 읽는다 (D74). 없는 ID는 빠진다 */
    @Query("select new com.hapbang.lecture.out.OrderItemWithOrderId(i, i.order.id) from OrderItem i "
            + "where i.id in :itemIds")
    List<OrderItemWithOrderId> findItemsWithOrderId(@Param("itemIds") Collection<Long> itemIds);

    /** 이 주문 항목이 속한 주문의 ID. 주문을 잠그기 전에 항목 엔티티를 읽지 않도록 ID만 읽는다 */
    @Query("select i.order.id from OrderItem i where i.id = :itemId")
    Optional<Long> findOrderIdByItemId(@Param("itemId") Long itemId);

    /** 구매자가 이 강의를 시청할 수 있는 항목. 부분 유일 인덱스로 많아야 하나다 */
    default Optional<OrderItem> findViewableItem(Long buyerUserId, Long lectureId) {
        return findItem(buyerUserId, lectureId, VIEWABLE_STATUSES);
    }

    /** 구매자가 시청할 수 있는 항목. 최근 구매순으로 고정한다 */
    default Page<OrderItem> findViewableItems(Long buyerUserId, Pageable pageable) {
        return findItems(buyerUserId, VIEWABLE_STATUSES, pageable);
    }

    /** 주어진 강의 중 구매자가 보유한 강의 ID (주문 생성 검사용) */
    default Set<Long> findHeldLectureIds(Long buyerUserId, Collection<Long> lectureIds) {
        return findLectureIds(buyerUserId, lectureIds, HELD_STATUSES);
    }

    @Query("select i.lectureId from OrderItem i "
            + "where i.buyerUserId = :buyerUserId and i.lectureId in :lectureIds and i.status in :statuses")
    Set<Long> findLectureIds(@Param("buyerUserId") Long buyerUserId, @Param("lectureIds") Collection<Long> lectureIds,
                             @Param("statuses") Set<OrderItemStatus> statuses);

    /** 이 주문 항목이 속한 주문 */
    @Query("select i.order from OrderItem i where i.id = :itemId")
    Optional<LectureOrder> findByItemId(@Param("itemId") Long itemId);

    /** 자동 구매 확정 대상(구매 상태이고 기한이 지난) 항목 ID. 기한이 빠른 순, 같으면 ID 순이다 (D41) */
    @Query("select i.id from OrderItem i "
            + "where i.status = com.hapbang.lecture.domain.OrderItemStatus.PURCHASED and i.autoConfirmAt <= :now "
            + "order by i.autoConfirmAt, i.id")
    List<Long> findAutoConfirmDueItemIds(@Param("now") LocalDateTime now);

    /**
     * 지급 대상(구매 확정 상태이고 지급 예정 시각이 지났으며 이의 제기가 없거나 기각된) 항목 ID.
     * 지급 예정 시각이 빠른 순, 같으면 ID 순이다 (D50). 조건은 {@code OrderItem.isPayable}과 같다
     */
    @Query("select i.id from OrderItem i "
            + "where i.status = com.hapbang.lecture.domain.OrderItemStatus.CONFIRMED and i.payoutScheduledAt <= :now "
            + "and i.objectionStatus in (com.hapbang.lecture.domain.ObjectionStatus.NONE, "
            + "com.hapbang.lecture.domain.ObjectionStatus.REJECTED) "
            + "order by i.payoutScheduledAt, i.id")
    List<Long> findPayoutDueItemIds(@Param("now") LocalDateTime now);

    /** 판매자의 판매 내역(결제가 끝난 모든 상태의 주문 항목). 최근 구매순으로 고정한다 (D51, D58 (8)) */
    @Query("select i from OrderItem i where i.sellerUserId = :sellerUserId and " + SOLD
            + " order by i.purchasedAt desc, i.id desc")
    Page<OrderItem> findSales(@Param("sellerUserId") Long sellerUserId, Pageable pageable);

    /** 판매자의 아직 지급하지 않은 판매 수익을 상태별로 합한다. 수익이 없는 상태는 빠진다 (#300) */
    default List<EarningStatusTotal> summarizeEarnings(Long sellerUserId, LocalDateTime now) {
        return summarizeEarningsByName(sellerUserId, names(UNPAID_EARNING_STATUSES), now);
    }

    // 분류 식을 group by에 다시 쓰면 :now가 다른 바인드 변수가 되어 PostgreSQL이 같은 식으로 보지 않는다. 파생 테이블로 한 번만 쓴다
    // 판매 수익 금액은 판매자 지급액(가격 − 판매자 부담 할인)이다. 플랫폼 부담 할인은 판매자 몫을 줄이지 않는다
    @Query("select new com.hapbang.lecture.out.EarningStatusTotal(e.status, count(*), sum(e.payoutHp)) "
            + "from (select " + EARNING_STATUS + " as status, i.priceHp - i.sellerDiscountHp as payoutHp from OrderItem i "
            + "where i.sellerUserId = :sellerUserId and " + SOLD + ") e "
            + "where e.status in :statuses group by e.status")
    List<EarningStatusTotal> summarizeEarningsByName(
            @Param("sellerUserId") Long sellerUserId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    /** 판매자의 판매 수익 중 주어진 상태의 항목. 상태 변경 최신순, 같으면 항목 ID 역순으로 고정한다 (#300) */
    default Page<EarningRow> findEarnings(Long sellerUserId, Collection<LectureEarningStatus> statuses,
                                          LocalDateTime now, Pageable pageable) {
        return findEarningsByName(sellerUserId, names(statuses), now, pageable);
    }

    @Query(value = "select new com.hapbang.lecture.out.EarningRow(i, " + EARNING_STATUS + ", "
            + EARNING_STATUS_UPDATED_AT + ") from OrderItem i "
            + "where i.sellerUserId = :sellerUserId and " + SOLD + " and " + EARNING_STATUS + " in :statuses "
            + "order by " + EARNING_STATUS_UPDATED_AT + " desc, i.id desc",
            countQuery = "select count(i) from OrderItem i "
                    + "where i.sellerUserId = :sellerUserId and " + SOLD + " and " + EARNING_STATUS + " in :statuses")
    Page<EarningRow> findEarningsByName(
            @Param("sellerUserId") Long sellerUserId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now,
            Pageable pageable
    );

    /**
     * 구매자 쪽 탈퇴 막힌 이유 (#625, D75). 위에서부터 먼저 맞는 조건을 써서 주문 항목 하나는 이유 하나로만 센다.
     * 이의 제기 접수 중 → 결제·반환 처리 중 → 구매 HP 보류 중(지급 예정일까지) 순이다. 결제 실패와 끝난 주문은 {@code null}이라 빠진다.
     * 상수 이름은 {@link com.hapbang.lecture.domain.LectureWithdrawalBlockCode}다
     */
    String BUYER_WITHDRAWAL_BLOCK = "case "
            + "when i.objectionStatus = com.hapbang.lecture.domain.ObjectionStatus.FILED "
            + "then 'LECTURE_OBJECTION_FILED' "
            + "when i.status in (com.hapbang.lecture.domain.OrderItemStatus.HOLD_PENDING, "
            + "com.hapbang.lecture.domain.OrderItemStatus.HOLD_COMPENSATING, "
            + "com.hapbang.lecture.domain.OrderItemStatus.CANCEL_PENDING, "
            + "com.hapbang.lecture.domain.OrderItemStatus.RETURN_PENDING) then 'LECTURE_ORDER_PROCESSING' "
            + "when i.status in (com.hapbang.lecture.domain.OrderItemStatus.PURCHASED, "
            + "com.hapbang.lecture.domain.OrderItemStatus.CONFIRMED, "
            + "com.hapbang.lecture.domain.OrderItemStatus.PAYOUT_PENDING) then 'LECTURE_ORDER_HOLDING' "
            + "end";

    /**
     * 판매 수익 상태 중 지급 예정 시각을 정할 수 없는 상태(지급 중단·지급 실패). 수익 API가 지급 예정 시각을 {@code null}로 주는 상태와 같다
     */
    Set<LectureEarningStatus> UNDATABLE_EARNING_STATUSES = Arrays.stream(LectureEarningStatus.values())
            .filter(status -> status.isUnpaid() && !status.hasPayoutSchedule())
            .collect(Collectors.toUnmodifiableSet());

    /** 구매자의 탈퇴 막힌 이유별 주문 항목 집계 (#625). 이유가 없는 집계는 빠진다 */
    default List<WithdrawalBlockTotal> summarizeBuyerWithdrawalBlocks(Long buyerUserId, LocalDateTime now) {
        return summarizeBuyerWithdrawalBlocksByName(buyerUserId, names(UNDATABLE_EARNING_STATUSES), now);
    }

    // 분류 식에 :now가 있어 파생 테이블로 한 번만 쓴다 (summarizeEarningsByName과 같은 이유)
    @Query("select new com.hapbang.lecture.out.WithdrawalBlockTotal(b.code, count(*), max(b.payoutScheduledAt), "
            + "count(case when b.earningStatus in :undatableStatuses then 1 end)) "
            + "from (select " + BUYER_WITHDRAWAL_BLOCK + " as code, i.payoutScheduledAt as payoutScheduledAt, "
            + EARNING_STATUS + " as earningStatus from OrderItem i where i.buyerUserId = :buyerUserId) b "
            + "where b.code is not null group by b.code")
    List<WithdrawalBlockTotal> summarizeBuyerWithdrawalBlocksByName(
            @Param("buyerUserId") Long buyerUserId, @Param("undatableStatuses") Collection<String> undatableStatuses,
            @Param("now") LocalDateTime now);

    /**
     * 판매자의 아직 지급하지 않은 판매 수익 집계 (#625). 판매 수익 요약과 같은 분류식·상태라 건수가 요약의 합계와 같다.
     * 판매 기록이 없어도 건수 0인 한 행이다
     */
    default WithdrawalBlockTotal summarizeSellerWithdrawalBlocks(Long sellerUserId, LocalDateTime now) {
        return summarizeSellerWithdrawalBlocksByName(sellerUserId, names(UNPAID_EARNING_STATUSES),
                names(UNDATABLE_EARNING_STATUSES), now);
    }

    @Query("select new com.hapbang.lecture.out.WithdrawalBlockTotal('LECTURE_SALE_PAYOUT_PENDING', count(*), "
            + "max(e.payoutScheduledAt), count(case when e.status in :undatableStatuses then 1 end)) "
            + "from (select " + EARNING_STATUS + " as status, i.payoutScheduledAt as payoutScheduledAt from OrderItem i "
            + "where i.sellerUserId = :sellerUserId and " + SOLD + ") e "
            + "where e.status in :statuses")
    WithdrawalBlockTotal summarizeSellerWithdrawalBlocksByName(
            @Param("sellerUserId") Long sellerUserId, @Param("statuses") Collection<String> statuses,
            @Param("undatableStatuses") Collection<String> undatableStatuses, @Param("now") LocalDateTime now);

    private static Set<String> names(Collection<LectureEarningStatus> statuses) {
        return statuses.stream().map(Enum::name).collect(Collectors.toUnmodifiableSet());
    }

    /** 구매자 본인의 주문 항목. 남의 항목은 없는 항목과 같게 본다 (D32) */
    @Query("""
            select i
            from OrderItem i
            where i.id = :orderItemId
              and i.buyerUserId = :buyerUserId
            """)
    Optional<OrderItem> findItemOfBuyer(
            @Param("orderItemId") Long orderItemId,
            @Param("buyerUserId") Long buyerUserId
    );

    @Query("""
            select i from OrderItem i
            where i.buyerUserId = :buyerUserId
              and i.lectureId = :lectureId
              and i.status in :statuses
            """)
    Optional<OrderItem> findItem(
            @Param("buyerUserId") Long buyerUserId,
            @Param("lectureId") Long lectureId,
            @Param("statuses") Set<OrderItemStatus> statuses
    );

    @Query("""
            select i
            from OrderItem i
            where i.buyerUserId = :buyerUserId
              and i.status in :statuses
            order by i.purchasedAt desc, i.id desc
            """)
    Page<OrderItem> findItems(
            @Param("buyerUserId") Long buyerUserId,
            @Param("statuses") Set<OrderItemStatus> statuses,
            Pageable pageable
    );
}
