package com.na.project.domain.payment.entity;

/**
 * 결제 상태 머신
 * - IN_PROGRESS    → PAID           : 결제 성공
 * - IN_PROGRESS    → FAILED         : 결제 미완료 (PG 실패, 금액 불일치, 주문 취소 후 도착한 결제 등)
 * - PAID           → REFUND_PENDING : 환불 요청 접수 (PG 취소 호출 전에 먼저 기록)
 * - REFUND_PENDING → REFUNDED       : PG 취소 성공
 * - REFUND_PENDING → PAID           : PG가 취소를 확실히 거절 (보상: 원래 상태로 되돌림)
 *
 * REFUND_PENDING(취소대기)은 "PG 취소 결과를 아직 모르는 상태"다.
 * 결제 확정의 IN_PROGRESS와 같은 역할로, 타임아웃이면 이 상태로 남겨 두고 재요청으로 마무리한다.
 */
public enum PaymentStatus {
    IN_PROGRESS {
        @Override
        public boolean canTransitTo(PaymentStatus target) {
            return target == PAID || target == FAILED;
        }
    },
    PAID {
        @Override
        public boolean canTransitTo(PaymentStatus target) {
            return target == REFUND_PENDING;
        }
    },
    REFUND_PENDING {
        @Override
        public boolean canTransitTo(PaymentStatus target) {
            return target == REFUNDED || target == PAID;
        }
    },
    FAILED {
        @Override
        public boolean canTransitTo(PaymentStatus target) {
            return false;
        }
    },
    REFUNDED {
        @Override
        public boolean canTransitTo(PaymentStatus target) {
            return false;
        }
    };

    public abstract boolean canTransitTo(PaymentStatus target);
}
