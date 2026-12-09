package com.na.project.domain.payment.service;

import java.time.LocalDateTime;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.na.project.domain.payment.entity.PaymentStatus;
import com.na.project.domain.payment.port.OrderPaymentPort;
import com.na.project.domain.payment.repository.PaymentRepository;
import com.na.project.global.exception.CustomException;
import com.na.project.global.exception.ErrorCode;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class PaymentCommandService {

    private static final String ORDER_STATUS_CANCELLED = "CANCELLED";

    private final PaymentRepository paymentRepository;
    private final OrderPaymentPort orderPaymentPort;

    // 결제 성공: 결제 PAID + 주문 결제 완료 (한 트랜잭션)
    @Transactional
    public void approve(Long paymentId, Long orderId) {
        int updated = paymentRepository.markAsPaidIfInProgress(
                paymentId, PaymentStatus.IN_PROGRESS, PaymentStatus.PAID, LocalDateTime.now());

        if (updated == 0) {
            // 이미 다른 요청(Confirm 또는 웹훅)이 처리함
            throw new CustomException(ErrorCode.INVALID_PAYMENT_STATUS);
        }

        orderPaymentPort.markPaid(orderId);
    }

    // 결제 실패: 결제 FAILED + 주문 취소 + 재고 복구 (한 트랜잭션)
    @Transactional
    public void fail(Long paymentId, Long orderId) {
        int updated = paymentRepository.markAsFailedIfInProgress(
                paymentId, PaymentStatus.IN_PROGRESS, PaymentStatus.FAILED, LocalDateTime.now());

        if (updated == 0) {
            return; // 이미 처리된 결제면 아무것도 안 함
        }

        // 사용자가 먼저 주문을 취소한 경우: 주문 취소·재고 복구가 이미 끝났으므로 다시 하지 않는다
        // (다시 하면 CANCELLED → CANCELLED 전이 실패로 예외가 나거나, 재고가 두 번 복구된다)
        if (ORDER_STATUS_CANCELLED.equals(orderPaymentPort.getPaymentInfo(orderId).status())) {
            return;
        }

        orderPaymentPort.cancelByPaymentFailure(orderId);
    }
}