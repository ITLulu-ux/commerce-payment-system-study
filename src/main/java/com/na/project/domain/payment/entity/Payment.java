package com.na.project.domain.payment.entity;

import java.time.LocalDateTime;
import java.util.UUID;

import com.na.project.global.entity.BaseEntity;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "payments")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // 주문 1건당 결제 1건 (재결제 시 새 주문 생성 정책)
    // 주문은 ID로만 참조. 결제는 OrderPaymentPort로만 주문과 통신한다 (Order 엔티티에 직접 의존하지 않음)
    @Column(name = "order_id", nullable = false, unique = true)
    private Long orderId;

    // 서버가 "pay_" + UUID(36자) = 40자로 발급. 여유를 두어 70
    @Column(name = "portone_payment_id", nullable = false, unique = true, length = 70)
    private String portonePaymentId;

    @Column(name = "total_amount", nullable = false)
    private int totalAmount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, columnDefinition = "varchar(20)")
    private PaymentStatus status;

    @Column(name = "paid_at")
    private LocalDateTime paidAt;

    private Payment(Long orderId, int totalAmount) {
        this.orderId = orderId;
        this.totalAmount = totalAmount;
        this.portonePaymentId = "pay_" + UUID.randomUUID();
        this.status = PaymentStatus.IN_PROGRESS;
    }

    public static Payment create(Long orderId, int totalAmount) {
        if (totalAmount <= 0) {
            throw new CustomException(ErrorCode.AMOUNT_MISMATCH);
        }
        return new Payment(orderId, totalAmount);
    }

    // 환불 상태 변경(PAID → REFUND_PENDING → REFUNDED)은
    // 동시 요청을 막기 위해 PaymentRepository.changeStatusIf 조건부 UPDATE로 한다
}
