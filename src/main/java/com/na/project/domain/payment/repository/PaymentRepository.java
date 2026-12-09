package com.na.project.domain.payment.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.na.project.domain.payment.entity.Payment;
import com.na.project.domain.payment.entity.PaymentStatus;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

	// 주문 단건 조회
	@Query("SELECT p.portonePaymentId FROM Payment p WHERE p.orderId = :orderId")
	Optional<String> findIdByOrderId(@Param("orderId") Long orderId);

	// 주문 목록 조회
	@Query("SELECT p.orderId, p.id FROM Payment p WHERE p.orderId IN :orderIds")
	List<Object[]> findIdsByOrderIds(@Param("orderIds") List<Long> orderIds);
	// 웹훅과 Confirm 모두 이걸로 결제를 찾음
    Optional<Payment> findByPortonePaymentId(String portonePaymentId);

	List<Payment> findAllByOrderIdIn(@Param("orderIds") List<Long> orderIds);
    /**
     * 조건부 업데이트: 현재 상태가 IN_PROGRESS인 경우에만 PAID로 변경.
     * Confirm과 웹훅이 동시에 와도 먼저 실행된 쪽만 1을 반환하고, 늦은 쪽은 0을 반환한다.
     * 벌크 업데이트는 @LastModifiedDate가 동작하지 않아 updatedAt도 직접 갱신한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
		update Payment p
		   set p.status = :paid, p.paidAt = :now, p.updatedAt = :now
		 where p.id = :id and p.status = :inProgress
		""")
    int markAsPaidIfInProgress(
            @Param("id") Long id,
            @Param("inProgress") PaymentStatus inProgress,
            @Param("paid") PaymentStatus paid,
            @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
		update Payment p
		   set p.status = :failed, p.updatedAt = :now
		 where p.id = :id and p.status = :inProgress
		""")
    int markAsFailedIfInProgress(
            @Param("id") Long id,
            @Param("inProgress") PaymentStatus inProgress,
            @Param("failed") PaymentStatus failed,
            @Param("now") LocalDateTime now);

    /**
     * 환불용 조건부 상태 변경: 현재 상태가 from일 때만 to로 바꾼다.
     * PAID → REFUND_PENDING (환불 시작), REFUND_PENDING → REFUNDED (완료), REFUND_PENDING → PAID (되돌림)
     * 환불 요청이 동시에 두 번 와도 먼저 실행된 쪽만 1을 반환한다.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
		update Payment p
		   set p.status = :to, p.updatedAt = :now
		 where p.id = :id and p.status = :from
		""")
    int changeStatusIf(
            @Param("id") Long id,
            @Param("from") PaymentStatus from,
            @Param("to") PaymentStatus to,
            @Param("now") LocalDateTime now);
}
